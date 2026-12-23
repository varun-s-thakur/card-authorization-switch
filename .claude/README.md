Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# `.claude/` index

Every file, what it is for, and the setting to use when _editing_ it (reading never needs a model change).
`CLAUDE.md` (repo root) is the entry point; it says when to read each folder. Files that cannot carry a
header line (JSON, scripts that carry it as a comment, plain text) are listed here with their setting.

**Loaded by Claude Code itself:** `CLAUDE.md`, `rules/` (when a matching file is read), skill and agent
descriptions, hooks and permissions through `settings.json`. **Not loaded:** `instructions/`,
`knowledge/`, `templates/`, `plans/`, `logs/`: read them on purpose.

**Tracked in git:** everything here except `plans/`, `logs/` and `settings.local.json`. So nothing here
may name an employer or client, hold personal notes, or copy anything from `private/`.

## Settings and hooks

| File                        | Purpose                                                                                                                                                                                                                                                                                                                                    | Model / effort / mode      |
| --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------------- |
| `settings.json`             | Hook wiring and permission rules (JSON, no header)                                                                                                                                                                                                                                                                                         | Sonnet 5.5 / high / MANUAL |
| `hooks/lib.mjs`             | Shared helpers: read input, paths, git, JSON                                                                                                                                                                                                                                                                                               | Sonnet 5.5 / high / MANUAL |
| `hooks/record-model.mjs`    | SessionStart, PostModelSwitch: saves the active model; on SessionStart prints the current task, its settings, branch and model (10 lines or fewer)                                                                                                                                                                                         | Sonnet 5.5 / high / MANUAL |
| `hooks/guard.mjs`           | PreToolUse (Bash, PowerShell, Edit, Write): blocks force push, push to `main` once it is on GitHub, edits to tracked migrations, writes of `.env`/key files; asks before `git push`, Luhn-valid numbers outside the `99` BINs, `terraform apply/destroy`, AWS create/delete; warns once per session if effort or mode differ from the task | Sonnet 5.5 / high / MANUAL |
| `hooks/track-changes.mjs`   | PostToolUse (Edit, Write): records edited paths in `logs/touched-files.txt`                                                                                                                                                                                                                                                                | Sonnet 5.5 / high / MANUAL |
| `hooks/finish-gate.mjs`     | Stop: if the last message has a `TASK COMPLETE: <id>` line (outside code fences), checks the gate file and blocks with what is missing. `--check <id>` runs the check by hand                                                                                                                                                              | Sonnet 5.5 / high / MANUAL |
| `hooks/test/hooks.test.mjs` | Tests for the four hooks: `node --test .claude/hooks/test/`                                                                                                                                                                                                                                                                                | Sonnet 5.5 / high / MANUAL |

Hooks are Node scripts (about 70 ms to start; PowerShell takes about 440 ms). They fail open: a hook
that crashes lets the action proceed. They print nothing unless they have something to say. A hook that
was changed may not be active until the next session starts.

## Instructions (read on purpose)

| File                            | Purpose                                               | Model / effort / mode      |
| ------------------------------- | ----------------------------------------------------- | -------------------------- |
| `instructions/workflow.md`      | The six-step loop of one task                         | Sonnet 5.5 / medium / AUTO |
| `instructions/model-routing.md` | Model, effort and mode tables and the cost rules      | Sonnet 5.5 / medium / AUTO |
| `instructions/testing.md`       | Which tests to run for which change, and the commands | Sonnet 5.5 / medium / AUTO |
| `instructions/git.md`           | Branches, commits, pull requests, what needs approval | Sonnet 5.5 / medium / AUTO |

## Rules (load by themselves, 60 lines or fewer each)

| File                                  | Applies to                                             | Model / effort / mode      |
| ------------------------------------- | ------------------------------------------------------ | -------------------------- |
| `rules/java.md`                       | `**/*.java`                                            | Sonnet 5.5 / medium / AUTO |
| `rules/concurrency.md`                | `switch/src/**`, `*-sim/src/**`                        | Sonnet 5.5 / medium / AUTO |
| `rules/sql-jdbc.md`                   | `**/*.sql`, `Journal*`, `Saf*`, `Database*` Java files | Sonnet 5.5 / medium / AUTO |
| `rules/gradle.md`                     | `**/*.gradle.kts`, `gradle/**`                         | Sonnet 5.5 / medium / AUTO |
| `rules/testing.md`                    | `**/src/test/**`                                       | Sonnet 5.5 / medium / AUTO |
| `rules/react-ts.md`, `rules/infra.md` | Added in milestones 7 and 6 (T36, T31)                 | Sonnet 5.5 / medium / AUTO |

## Knowledge (read on purpose)

| File                        | Purpose                                                     | Model / effort / mode      |
| --------------------------- | ----------------------------------------------------------- | -------------------------- |
| `knowledge/environment.md`  | This machine: tools, versions, what to fix                  | Haiku 5.5 / low / AUTO     |
| `knowledge/design-index.md` | Which lines of `docs/design.md` to read when. Filled by T01 | Sonnet 5.5 / medium / AUTO |
| `knowledge/code-map.md`     | One line per main class. Filled from T03                    | Sonnet 5.5 / medium / AUTO |
| `knowledge/lessons.md`      | What went wrong before, and the fix                         | Haiku 5.5 / low / AUTO     |

## Skills

| Skill                         | Purpose                                                                   | Model / effort / mode      |
| ----------------------------- | ------------------------------------------------------------------------- | -------------------------- |
| `skills/start-task`           | Show settings against the task's, wait for "go", load only what is needed | the task's own             |
| `skills/finish-task`          | Fill the gate, back up, write the next prompt, then `TASK COMPLETE`       | the task's own             |
| `skills/best-practices-check` | Check the diff against `rules/`                                           | Sonnet 5.5 / medium / AUTO |
| `skills/benchmark`            | A careful load measurement, recorded in `BENCHMARKS.md`                   | Sonnet 5.5 / low / MANUAL  |
| `skills/milestone-review`     | End-of-milestone review and PR preparation                                | Opus 5.5 / high / AUTO     |

Skills do not set `model:` in frontmatter (it would switch the main session's model and lose the cache).

## Agents (their own context and cost; use when output is large)

| Agent                            | Use it for                                                | `model` / `effort` in frontmatter |
| -------------------------------- | --------------------------------------------------------- | --------------------------------- |
| `agents/code-explorer`           | Questions that need many files read                       | haiku / medium, read-only         |
| `agents/test-runner`             | Builds and test runs; returns counts and failures only    | haiku / low                       |
| `agents/best-practices-reviewer` | The diff against `rules/`                                 | sonnet / medium, read-only        |
| `agents/concurrency-reviewer`    | Races and lost updates in switch code, with interleavings | opus / high, read-only            |

## Templates

`templates/task-spec.md`, `gate-report.md`, `session-prompt.md`, `benchmark-entry.md`,
`design-section.md`. Haiku 5.5 / low / AUTO to edit.

## Plans and logs (git-ignored, backed up to OneDrive by `finish-task`)

| File                      | Purpose                                                                                 | Model / effort / mode  |
| ------------------------- | --------------------------------------------------------------------------------------- | ---------------------- |
| `plans/current-task.json` | The one active task: id, title, model, effort, mode, spec, gate, next (JSON, no header) | Opus 5.5 / high / PLAN |
| `plans/tasks/<id>.md`     | A spec per task                                                                         | Opus 5.5 / high / PLAN |
| `plans/next-session.md`   | The prompt to paste into the next session                                               | Opus 5.5 / high / PLAN |
| `logs/work-log.md`        | One line per task: what changed                                                         | Haiku 5.5 / low / AUTO |
| `logs/usage-log.md`       | One line per task: settings, usage, whether the gate passed first time                  | Haiku 5.5 / low / AUTO |
| `logs/gates/<id>.md`      | The finished gate for each task                                                         | Haiku 5.5 / low / AUTO |
| `logs/touched-files.txt`  | Files edited this task (written by `track-changes`; plain text)                         | n/a, hook-written      |
| `logs/session-state.json` | Active model and settings seen by hooks (written by hooks)                              | n/a, hook-written      |

## Backup

`private/`, `plans/` and `logs/` exist only on this laptop. `finish-task` copies them with
`robocopy <src> <dst> /E` to `%USERPROFILE%\OneDrive\Documents\card-switch-claude\`. Never `/MIR`.
