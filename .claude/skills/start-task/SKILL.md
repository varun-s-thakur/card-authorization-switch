---
name: start-task
description: Start the current task of this project. Use at the beginning of every session and whenever the user says "continue the task" or pastes a task prompt. Reads current-task.json, shows the recommended model, effort and mode against the active ones, and waits for "go" before loading anything large.
---

Model to use: the task's own setting (from `.claude/plans/current-task.json`) | Effort to use: same | Mode: same

# start-task

Settings first, because switching model later re-reads the whole conversation at full price.

## Steps

1. Read `.claude/plans/current-task.json` (fields: id, title, model, effort, mode, spec, gate, next).
   If it is missing, ask the user which task this is and stop.
2. Read the active model from `.claude/logs/session-state.json` (written by the SessionStart hook; it
   can say `unknown`). Effort and mode are not readable from here: say "not sure" and tell the user how
   to check.
3. Show this table, filled in, and **stop until the user replies `go`**. Do not read the spec, the
   design or any code before that.

   |        | Use for this task | Now                           | Change it with                                         |
   | ------ | ----------------- | ----------------------------- | ------------------------------------------------------ |
   | Model  | `<task model>`    | `<from the hook, or unknown>` | `/model <haiku\|sonnet\|opus\|fable>`                  |
   | Effort | `<task effort>`   | `<confirm with the user>`     | `/effort <low\|medium\|high\|xhigh>` or the model menu |
   | Mode   | `<task mode>`     | `<confirm with the user>`     | Shift+Tab, or the mode button in VS Code               |

4. One line of reasoning for the recommendation. If a cheaper setting would do (see
   `.claude/instructions/model-routing.md` and `.claude/logs/usage-log.md`), say so.
5. After "go": read `.claude/instructions/workflow.md` and the task spec, then only what the spec's
   "Read first" lists. Check the ground (workflow step 3): branch, clean tree, Docker if tests need it,
   tests green.
6. Say in three lines what you will do, then start.

## Do not

- Do not load `design.md` whole, or whole folders. Use `knowledge/design-index.md`.
- Do not start work before "go", even if the prompt looks complete.
- Do not set `model:` in this skill's frontmatter. It would switch the model for the turn and drop the
  cache.
