Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Workflow: how one task runs

One task per session. The order is the same every time. `CLAUDE.md` has the short version; this is the
full one. Read it in step 2 of every task.

## Step 1. Settings first (skill `start-task`)

Before reading anything large:

1. Read `.claude/plans/current-task.json` (id, title, model, effort, mode, spec, gate, next).
2. Show this table and **stop until the user replies `go`**:

   |        | Use for this task      | Now                                                  | Change it with                           |
   | ------ | ---------------------- | ---------------------------------------------------- | ---------------------------------------- |
   | Model  | from current-task.json | from `logs/session-state.json` (written by the hook) | `/model <alias>`                         |
   | Effort | from current-task.json | ask the user, or the hook's warning                  | `/effort <level>` or the model menu      |
   | Mode   | from current-task.json | ask the user                                         | Shift+Tab, or the mode button in VS Code |

3. Give the reason in one line. Say so if a cheaper setting would do.

Why first: switching model makes the next message re-read the whole conversation at full price. Switch
while the conversation is still tiny.

## Step 2. Load only what the task needs

Always: this file and the task spec. Then, as the spec says: the `docs/design.md` sections named by
`knowledge/design-index.md`, matching entries in `knowledge/code-map.md` and `knowledge/lessons.md`, and
the skills and agents named in the spec. Read sections, not whole files.

## Step 3. Check the ground

- `git status` clean (or you know why not), right branch (never work on `main` once it is on GitHub).
- Docker running if tests need it (Testcontainers). Free RAM is small: close heavy apps for load tests.
- Tests green before the first change (once tests exist).

## Step 4. Do the work

Tests and code together, small steps. `rules/` load by themselves for the files being edited. If the
approach in the spec turns out wrong, stop and say so instead of improvising. Long output (a full build,
a chaos run) goes to the `test-runner` agent so only failures reach this session.

Changes to `switch/src/main` end with `best-practices-reviewer`, and also `concurrency-reviewer` if they
touch threads, locks, state or SAF.

## Step 5. The finish gate (skill `finish-task`)

Fill `.claude/logs/gates/<id>.md` from `templates/gate-report.md`. Every row needs evidence, or `N/A`
with a reason. An empty row fails the gate. Rows: tests, best-practices, hooks, instructions, rules,
knowledge, skills, agents, templates, plans, logs, next-session, backup (and `ui` for console tasks).

One line per folder, not a re-read of every file: re-reading everything after every task would cost more
than many tasks do.

## Step 6. Hand over

Reply with: what changed, the test result, anything left open, the exact commands to commit (commit or
push only when asked), the next session's prompt in a copyable block (also saved in
`plans/next-session.md`), and `TASK COMPLETE: <id>` on a line of its own, only after the gate passes.
The Stop hook (`finish-gate.mjs`) then checks the gate file and blocks if something is missing. To stop
without completing, say the task is not complete and why; do not write the phrase.

## If a session stops halfway

Open a new session with the same settings. Read `current-task.json` and the spec, compare with
`git status` and the last lines of `logs/work-log.md`, say what is done and what is left, show the
settings table, and wait for "go".

## When this file proves wrong

Fix it in the same task and say so in the gate's `instructions` row.
