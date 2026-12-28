---
name: obsidian-task-board
description: Claude / Codex / Pi Agent / hermes-agent workflow for safely listing, showing, creating, updating, deleting, and requesting Codex work for the Obsidian Task Board. Use when the user asks to operate BOXP tickets, Boards/Task Board.md, or Tickets/BOXP-*.md.
---

# Obsidian Task Board

Use this skill only through the bundled helper script. Do not manually edit `Boards/Task Board.md` or `Tickets/BOXP-*.md` unless the helper reports an unrecoverable format problem.

Default vault:

```bash
/home/boxp/Documents/obsidian-headless/BOXP
```

Helper:

```bash
if [ -x "$HOME/.claude/skills/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/.claude/skills/obsidian-task-board/bin/task-board.bb"
elif [ -x "$HOME/.codex/skills/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/.codex/skills/obsidian-task-board/bin/task-board.bb"
elif [ -x "$HOME/.pi/agent/skills/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/.pi/agent/skills/obsidian-task-board/bin/task-board.bb"
else
  TASK_BOARD_HELPER="$HOME/ghq/github.com/boxp/dotfiles/.claude/skills/obsidian-task-board/bin/task-board.bb"
fi
```

## Safety Rules

- Treat the Task Board lane as the source of truth for ticket status.
- Keep ticket frontmatter `status` and board card `status::` synchronized with the lane.
- Preserve unspecified ticket fields and existing `## Notes` content.
- Use `--dry-run` before destructive or broad changes.
- `delete` requires `--dry-run` or `--confirm`; prefer dry-run first and report the affected ticket file and board card.
- Do not move Codex requests to `In Progress`. The runner owns that transition.

## Commands

List tickets:

```bash
"$TASK_BOARD_HELPER" list --vault /home/boxp/Documents/obsidian-headless/BOXP --json
"$TASK_BOARD_HELPER" list --vault /home/boxp/Documents/obsidian-headless/BOXP --lane Ready --json
```

Show a ticket:

```bash
"$TASK_BOARD_HELPER" show BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP --json
```

Create a ticket:

```bash
"$TASK_BOARD_HELPER" create \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "Short title" \
  --summary "What should be achieved." \
  --lane Backlog \
  --priority medium \
  --assignee boxp \
  --dry-run
```

For a pstack trial ticket (BOXP-851, claude-opus only, at most 3 tickets until the Owner decides to widen it), add `--agent-plugins pstack` so the flag is in the frontmatter before the runner starts it. Do not add it to a ticket that already has runs.

### 委任済み作業の残課題を起票する（BOXP-1448）

仕様: vault `Projects/task-board-follow-up/spec.md`。委任された票の作業で見つかり、その票では終わらせない作業は、起票だけして Backlog に置かない。担当をつけて Ready に置く。

```bash
"$TASK_BOARD_HELPER" create --follow-up \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "..." --summary-file /tmp/summary.md --repo boxp/arch --json
```

- Task Board の run の中では、親票はその run の票、担当は親票と同じになる。別の担当が合うなら `--assignee` をつける。run の外では `--parent BOXP-N` が要る。
- run の中で、`--hold` のない Backlog 行き・本人担当の `create` は拒否される。
- 他の票の完了を待つ、または同時に進めてはいけないなら `--wait-for BOXP-N[,BOXP-M]` をつける。
- 本人の判断がないと最初の一歩も進められないときだけ `--hold "理由"` をつける（Backlog・`boxp`）。途中の実機操作や書込みにだけ承認が要る作業は保留にせず、どこから承認が要るかを summary に書く。
- 親票の【制約】は子票に写るが、【承認】は引き継がれない。
- 同じ親票・同じ題名（または `--follow-up-key`）なら、新しく作らず既存の票を返す（`existing: true`）。
- 同じ親票から Ready で起こせるのは、未完了のものが同時に 5 件、通算 20 件まで。未完了が 5 件で断られたら、`--hold` にする前に、どれかが完了した後の run で起票できないかを考える。
- 出力の `verified: true` を確かめる。終了コード 5 は、書いた票と盤が一致しなかったことを示す。`show` で確かめる。

### Claude の effort を票ごとに指定する（BOXP-1391）

仕様: vault `Projects/task-board-claude-effort/spec.md`。Owner が effort を指定した Claude 担当の票にだけ付ける。指定しない票は今までどおり。

```bash
# 起票時に指定
"$TASK_BOARD_HELPER" create --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "..." --summary "..." --lane Ready --priority medium \
  --assignee claude-opus --claude-effort max --json
# 既存の票に指定・変更（担当・レーン・rev は変わらず、実行中の run は止まらない。次の起動から効く）
"$TASK_BOARD_HELPER" update BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP --claude-effort max --json
# 解除
"$TASK_BOARD_HELPER" update BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP --claude-effort none --json
```

- 値は `low` `medium` `high` `xhigh` `max`。Codex 担当には使えない（`codex-sol-high` のような担当名で指定する）。
- 効いたかどうかは、run 終了後に票の Notes の `Claude effort: 要求=max / 実効=max×57 … / 判定=match` で確かめる。`match` 以外や、この行が無いうちは「適用済み」と報告しない。
- 不正な値や、モデルが対応しない値の票は起動せず Blocked になる。別の値に置き換えない。

Update only explicit fields:

```bash
"$TASK_BOARD_HELPER" update BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --priority high \
  --assignee boxp \
  --summary-file /tmp/summary.md \
  --dry-run
```

Append a timestamped note without deleting existing Notes:

```bash
"$TASK_BOARD_HELPER" append-note BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --source hermes-agent \
  --note "追加調査条件を確認した。"
```

Request Codex work while preserving the stop lane:

```bash
"$TASK_BOARD_HELPER" request-codex BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --lane Ready \
  --note "レビュー指摘に対応して。CI と codex-review も確認する。" \
  --dry-run
```

Delete dry-run:

```bash
"$TASK_BOARD_HELPER" delete BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --dry-run
```

## Codex Request Workflow

- Backlog: requirements grooming request. Keep the card in `Backlog`, set `assignee: codex`, and append the request to Notes.
- Ready: implementation start request. Keep the card in `Ready`, set `assignee: codex`, and append the request to Notes.
- Blocked: retry or blocker re-check request. Keep the card in `Blocked`, set `assignee: codex`, and append the new condition to Notes.

Lane contract (BOXP-395): there is no Review lane. PR code review and the runner's gates remain.

- Ready: approved and runnable, with an assignee and a next action.
- In Progress: actual work, including code review, fixes, merge, and approved deployment and verification. A run ending does not end the work.
- Blocked: cannot continue alone (new Owner decision, owner-only acceptance, missing permission, external dependency, unrecoverable failure or retry limit). Notes must give the reason, required input, who resolves it, and the next action. `PR created`, `reported`, or fixable review findings are not blockers.
- Waiting (BOXP-883, on since 2026-12-01; not an Owner-action lane, do not count it as waiting for the Owner): waiting for a machine-checkable condition (a time or another ticket) with exactly one wait record; the runner moves it back to Ready once. This helper never moves a card into Waiting (`--lane Waiting` is refused; use the runner's `wait-reserve`). Editing a Waiting ticket without `--lane` keeps the lane, `rev::` and `wait::`; `--lane` moves it out.
- Done: the original goal is demonstrated. A merge alone is not deployment or acceptance. Work closed as obsolete or moved to a successor says so with the reason and successor.

The Task Board runner specification is the operational source for lane behavior:

```text
Projects/codex-task-board-runner/spec.md
```

## Conditions（作業中ずっと有効な条件）

承認の範囲、してはいけないこと、他票との取決め、止める条件など、後の run にも守らせることは Notes に書くだけにせず、票の `## Conditions` 節に項目（`CD-NN`）として登録する（BOXP-588）。Notes は経緯の記録として今までどおり残す。

この節は `task-board.bb` ではなく `task_board_todos.bb` で操作する。codex-workspace では `/opt/codex-workspace/task-board/task_board_todos.bb`、Hermes では skill の `bin/task_board_todos.bb` にある。helper が無い環境では登録せず、Notes に書いて Hermes か runner の担当に登録を頼む。

```bash
TODOS=/opt/codex-workspace/task-board/task_board_todos.bb
bb "$TODOS" conditions list BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP
bb "$TODOS" conditions add BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --kind 制約 --text "本番の設定は変えない" --source claude
bb "$TODOS" conditions cancel BOXP-55 CD-01 --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --reason "作業が終わった" --source claude
```

- 種別は `承認`（Owner が許した範囲）、`制約`（してはいけないこと・範囲の限定）、`要確認`（今も有効か分からない。制約として扱う）、`取消`（無効。行は残る）。
- `承認` の登録と、Owner 由来の項目の取消は Owner の経路（Hermes）が行う。runner が起動した担当の process（`CODEX_TASK_BOARD_RUN_ID` がある）からは命令が拒否するので、blocked を返して Owner に渡す。
- 項目は新しい権限を与えない。他の節と食い違うときは狭い方に従う。
- 節に今書いてある内容が条件の正本（BOXP-1497、vault の `Projects/task-board-conditions/spec.md`）。本人の Obsidian での追加・変更・削除はそのまま効き、確認の命令は要らない。元に戻さない。
- 担当が内容を変えるときは、新しい項目を登録してから古い項目を取り消す。担当は節の行を手で消したり書き換えたりしない。
- 登録と取消は票の TODO の版（rev）を変える。作業中の担当には次のツール境界で届く。
- 形の違う行は書かれたまま制約として読む。手で書いた・変えた `承認` は許可に数えない（作業は止めない）。制約が消されても許可にはならず、承認の要る操作は Owner の経路で登録された `承認` が要る。
- 登録しても prompt から Notes が省かれることはない（現時点）。

詳しい規則は boxp/arch の `docker/hermes-agent/skills/obsidian-task-board/SKILL.md` と `docs/project_docs/BOXP-588/plan.md` にある。

## Failure Handling

If the helper refuses a change, report the exact command and error. Common causes are missing ticket files, malformed frontmatter delimiters, missing board lanes, or multiple board cards for one ticket. Prefer `show` and `list --json` to inspect state before retrying.


## Hermes での実行

Hermes への `kubectl exec` は root で動くため、書き込み系コマンドは `--dry-run` を含め拒否されます。root が lock や vault のファイルを作ると gateway が書き込めなくなるためです。次のように Hermes ユーザーに切り替えて実行してください。

```sh
kubectl -n hermes-agent exec deploy/hermes-agent -c hermes-agent -- /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb <command> ...
```

`--vault "$OBSIDIAN_VAULT_PATH"` を指定する場合は、変数をコンテナ内のシェルで展開します（例: `kubectl ... -- sh -c 'exec /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb list --vault "$OBSIDIAN_VAULT_PATH"'`）。
