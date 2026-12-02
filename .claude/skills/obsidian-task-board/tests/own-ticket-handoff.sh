#!/usr/bin/env bash
# BOXP-826 / BOXP-918: a Task Board worker cannot change the assignee, lane or
# status of the ticket it is running (CODEX_TASK_BOARD_RUN_ID +
# CODEX_TASK_BOARD_TICKET), and its other updates never change the card's
# assignee or rev; other tickets and other callers are unchanged. Expected values come from the vault spec
# Projects/task-board-assignment-integrity/spec.md (helper の制約).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BIN="$ROOT/bin/task-board.bb"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
unset CODEX_TASK_BOARD_RUN_ID CODEX_TASK_BOARD_TICKET

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

mkdir -p "$TMP/Boards" "$TMP/Tickets"
cat >"$TMP/Boards/Task Board.md" <<'BOARD'
# Task Board

## Backlog

## Ready

## In Progress

- [ ] [[Tickets/BOXP-7|BOXP-7: Running]] #ticket status::in-progress priority::medium assignee::claude-fable rev::r0-1
- [ ] [[Tickets/BOXP-8|BOXP-8: Other]] #ticket status::in-progress priority::medium assignee::codex

## Review

## Blocked

## Done
BOARD
for id in 7 8; do
  assignee=claude-fable
  [[ "$id" == 8 ]] && assignee=codex
  cat >"$TMP/Tickets/BOXP-$id.md" <<TICKET
---
id: BOXP-$id
type: task
status: in-progress
priority: medium
assignee: $assignee
---

# BOXP-$id: t

## Notes
TICKET
done

run_env() { CODEX_TASK_BOARD_RUN_ID=r1 CODEX_TASK_BOARD_TICKET=BOXP-7 "$@"; }

# The run's own ticket: an assignee change is refused with exit 4 and nothing is written.
cp "$TMP/Tickets/BOXP-7.md" "$TMP/before-ticket"
cp "$TMP/Boards/Task Board.md" "$TMP/before-board"
set +e
run_env bb "$BIN" update BOXP-7 --vault "$TMP" --assignee claude-opus --note handoff 2>"$TMP/err"
code=$?
set -e
[[ "$code" == 4 ]] || fail "expected exit 4, got $code"
grep -q 'TASK_BOARD_HANDOFF: claude-opus' "$TMP/err" || fail "refusal does not name TASK_BOARD_HANDOFF"
grep -q 'TASK_BOARD_HANDOFF_REASON' "$TMP/err" || fail "refusal does not name TASK_BOARD_HANDOFF_REASON"
grep -q 'TASK_BOARD_RESULT: continue' "$TMP/err" || fail "refusal does not name TASK_BOARD_RESULT: continue"
if grep -q '引き継ぎ先' "$TMP/err"; then fail "refusal still asks for an Owner approval"; fi
cmp -s "$TMP/before-ticket" "$TMP/Tickets/BOXP-7.md" || fail "ticket written despite the refusal"
cmp -s "$TMP/before-board" "$TMP/Boards/Task Board.md" || fail "board written despite the refusal"

# request-codex on the run's own ticket changes the assignee to codex: refused the same way.
set +e
run_env bb "$BIN" request-codex BOXP-7 --vault "$TMP" --lane Ready --note handoff 2>"$TMP/err"
code=$?
set -e
[[ "$code" == 4 ]] || fail "request-codex: expected exit 4, got $code"
grep -q 'TASK_BOARD_HANDOFF: codex' "$TMP/err" || fail "request-codex refusal does not name TASK_BOARD_HANDOFF"
cmp -s "$TMP/before-ticket" "$TMP/Tickets/BOXP-7.md" || fail "request-codex wrote the ticket despite the refusal"
cmp -s "$TMP/before-board" "$TMP/Boards/Task Board.md" || fail "request-codex wrote the board despite the refusal"

# A lane change, also together with a hand-edited assignee, and a hand-edited
# status are refused: nothing of it reaches the card.
refuse_update() {
  local label="$1"
  shift
  cp "$TMP/Tickets/BOXP-7.md" "$TMP/before-ticket"
  cp "$TMP/Boards/Task Board.md" "$TMP/before-board"
  set +e
  run_env bb "$BIN" update BOXP-7 --vault "$TMP" "$@" 2>"$TMP/err"
  code=$?
  set -e
  [[ "$code" == 4 ]] || fail "$label: expected exit 4, got $code"
  cmp -s "$TMP/before-ticket" "$TMP/Tickets/BOXP-7.md" || fail "$label: ticket written"
  cmp -s "$TMP/before-board" "$TMP/Boards/Task Board.md" || fail "$label: board written"
}
refuse_update "lane only" --lane Ready
sed -i 's/^assignee: .*/assignee: codex/' "$TMP/Tickets/BOXP-7.md"
refuse_update "hand-edited assignee and a lane" --lane Ready
sed -i 's/^status: .*/status: ready/' "$TMP/Tickets/BOXP-7.md"
refuse_update "hand-edited status" --title Renamed
refuse_update "hand-edited status and the same lane" --lane Ready
sed -i 's/^status: .*/status: in-progress/' "$TMP/Tickets/BOXP-7.md"

# A title-only update after a hand-edited assignee: the card keeps its assignee
# and rev. The same when the edited assignee is also passed as an option.
run_env bb "$BIN" update BOXP-7 --vault "$TMP" --title Renamed >/dev/null
grep -q 'BOXP-7: Renamed.* assignee::claude-fable rev::r0-1$' "$TMP/Boards/Task Board.md" || fail "own card assignee or rev changed"
run_env bb "$BIN" update BOXP-7 --vault "$TMP" --assignee codex --title Renamed >/dev/null
grep -q 'BOXP-7: Renamed.* assignee::claude-fable rev::r0-1$' "$TMP/Boards/Task Board.md" || fail "own card assignee or rev changed by --assignee"
sed -i 's/^assignee: .*/assignee: claude-fable/' "$TMP/Tickets/BOXP-7.md"

# The same assignee or a note only: allowed.
run_env bb "$BIN" update BOXP-7 --vault "$TMP" --assignee claude-fable --note same >/dev/null
run_env bb "$BIN" append-note BOXP-7 --vault "$TMP" --note progress >/dev/null
grep -q '^assignee: claude-fable$' "$TMP/Tickets/BOXP-7.md" || fail "own ticket assignee changed"

# Another ticket, and outside a run: allowed.
run_env bb "$BIN" update BOXP-8 --vault "$TMP" --assignee codex-sol >/dev/null
grep -q '^assignee: codex-sol$' "$TMP/Tickets/BOXP-8.md" || fail "other ticket not updated"
CODEX_TASK_BOARD_TICKET=BOXP-7 bb "$BIN" update BOXP-7 --vault "$TMP" --assignee claude-opus >/dev/null
grep -q '^assignee: claude-opus$' "$TMP/Tickets/BOXP-7.md" || fail "update without a run id refused"

echo "own-ticket-handoff tests passed"
