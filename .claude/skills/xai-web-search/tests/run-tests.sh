#!/usr/bin/env bash
# xai-web-search / xai-x-search の skill 参照と search.sh の動作を確かめる。
# curl を模擬に差し替えるので、API キーもネットワークも使わない。
set -euo pipefail

SKILLS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

FAILED=0
check() { # check <説明> <期待値> <実際の値>
  if [ "$2" = "$3" ]; then
    echo "ok - $1"
  else
    echo "not ok - $1"
    printf '  expected: %s\n  actual:   %s\n' "$2" "$3"
    FAILED=1
  fi
}

# 模擬 curl: 引数を 1 行ずつ、-d の本文を別ファイルに残し、用意した応答を返す。
mkdir -p "$WORK/bin" "$WORK/home/.claude"
cat >"$WORK/bin/curl" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$@" >"$STUB_DIR/args"
while [ $# -gt 0 ]; do
  if [ "$1" = "-d" ]; then printf '%s' "$2" >"$STUB_DIR/body"; fi
  shift
done
cat "$STUB_DIR/response"
STUB
chmod +x "$WORK/bin/curl"
# 実環境と同じく ~/.claude/skills を symlink で見せる。
ln -s "$SKILLS_DIR" "$WORK/home/.claude/skills"

# run <key> <コマンド...>: STATUS / OUT / ERR に結果を入れる。
run() {
  local key=$1
  shift
  rm -f "$WORK/args" "$WORK/body"
  STATUS=0
  env HOME="$WORK/home" PATH="$WORK/bin:$PATH" STUB_DIR="$WORK" XAI_API_KEY="$key" \
    "$@" >"$WORK/out" 2>"$WORK/err" || STATUS=$?
  OUT=$(cat "$WORK/out")
  ERR=$(cat "$WORK/err")
}

for pair in xai-web-search:web_search xai-x-search:x_search; do
  skill=${pair%%:*}
  tool=${pair##*:}
  doc="$SKILLS_DIR/$skill/SKILL.md"

  # --- SKILL.md の参照 ---
  check "$skill: subagent_type は general-purpose だけ" "general-purpose" \
    "$(grep -oE 'subagent_type[:=] *[A-Za-z-]+' "$doc" | sed -E 's/.*[:=] *//' | sort -u)"
  check "$skill: ホームディレクトリを固定していない" "0" "$(grep -c '/home/' "$doc" || true)"

  # SKILL.md に書かれたコマンドをそのまま取り出して実行する。
  command_line=$(sed -nE 's/^ *(bash .*search\.sh) \$ARGUMENTS$/\1/p' "$doc")
  # shellcheck disable=SC2016 # $HOME は展開前の文字列として比べる
  check "$skill: 実行コマンドは自分の script を指す" \
    "bash \$HOME/.claude/skills/$skill/scripts/search.sh" "$command_line"

  # --- 成功 ---
  cat >"$WORK/response" <<'JSON'
{"error":null,"output":[{"type":"reasoning"},{"type":"message","content":[{"type":"output_text","text":"検索結果"}]}]}
JSON
  query='日本語 "引用符" と \ 記号'
  run dummy-key bash -c "$command_line \"\$1\"" _ "$query"
  check "$skill: 成功時の終了コード" "0" "$STATUS"
  check "$skill: 本文だけを出力する" "検索結果" "$OUT"
  check "$skill: クエリが壊れずに渡る" "$query" "$(jq -r '.input' "$WORK/body")"
  check "$skill: 検索ツールの種類" "$tool" "$(jq -r '.tools[].type' "$WORK/body")"
  check "$skill: 送信先" "1" "$(grep -cx 'https://api.x.ai/v1/responses' "$WORK/args" || true)"

  # --- API エラー ---
  echo '{"error":{"message":"quota exceeded"}}' >"$WORK/response"
  run dummy-key bash -c "$command_line query"
  check "$skill: API エラーの終了コード" "1" "$STATUS"
  check "$skill: API エラーの内容を stderr に出す" $'API Error:\nquota exceeded' "$ERR"

  # --- キー無し・引数無しでは送信しない ---
  run "" bash -c "$command_line query"
  check "$skill: キー無しの終了コード" "1" "$STATUS"
  check "$skill: キー無しでは送信しない" "no" "$([ -e "$WORK/args" ] && echo yes || echo no)"
  run dummy-key bash -c "$command_line"
  check "$skill: 引数無しの終了コード" "1" "$STATUS"
  check "$skill: 引数無しでは送信しない" "no" "$([ -e "$WORK/args" ] && echo yes || echo no)"
done

exit "$FAILED"
