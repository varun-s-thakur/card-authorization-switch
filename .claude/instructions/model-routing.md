Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Model, effort and mode routing

Read this when choosing settings or when the Settings warning from the guard hook appears. The
recommended setting for each task is in its row in `private/PLAN.md` (if present) and in
`plans/current-task.json`.

## Models

API prices per million tokens, input / output (Anthropic's price list, November 2026). On a subscription
nothing is billed per token, but dearer models use up the limit faster.

| Model      | Command         | Price         | Use it here for                                                                                  |
| ---------- | --------------- | ------------- | ------------------------------------------------------------------------------------------------ |
| Haiku 5.5  | `/model haiku`  | $0.10 / $0.50 | Running tests, finding code, logs, mechanical edits                                              |
| Sonnet 5.5 | `/model sonnet` | $2 / $10      | Most building work when the spec is clear: tests, simulators, metrics, React, Compose, Terraform |
| Opus 5.5   | `/model opus`   | $4 / $20      | Design, concurrency, state transitions, performance diagnosis, milestone reviews                 |
| Fable 5.2  | `/model fable`  | $8 / $40      | Rare: a race Opus could not solve in two attempts, or the final review                           |

## Effort

| Effort | Use it for                                                               |
| ------ | ------------------------------------------------------------------------ |
| low    | Mechanical work with one obvious way to do it                            |
| medium | The default for well-specified building                                  |
| high   | Design, concurrency, reviews, anything where a mistake is hard to notice |
| xhigh  | A bug that survived a `high` attempt                                     |
| max    | Not planned anywhere. Only if the user chooses it for one stuck problem  |

## Mode

| Mode   | Means                                                           | Use it for                           |
| ------ | --------------------------------------------------------------- | ------------------------------------ |
| PLAN   | Claude reads and proposes; changes nothing until approved       | Design tasks                         |
| AUTO   | Claude works without asking; a safety check reviews its actions | Building and testing inside the repo |
| MANUAL | Claude asks before edits and commands                           | AWS, Terraform, hooks, benchmarks    |

Project settings cannot set `defaultMode` to `auto`; the user picks the mode (`--permission-mode`, or
Shift+Tab).

## Rules that save the most

1. **Pick settings at the start of a session, not in the middle.** Each model has its own cache. Changing
   _effort_ keeps the cache on these four models.
2. **Plan with Opus, build with Sonnet, in separate sessions.** The spec file carries the decisions. Do
   not use `opusplan`: it switches model each time plan mode goes on or off and loses the cache each time.
3. **One task, one session.** A fresh session beats a long one full of old test output.
4. **Send long output to `test-runner`,** so the main session sees only failures.
5. **Read sections, not files.** `design.md` through the index; code through `code-map.md`.
6. **Go up one step only after a failure:** first more effort, then a bigger model. Note it in
   `logs/usage-log.md`.
7. **Go down when it was easy.** If a type of task passes the gate first time twice in a row, try the
   next one a step cheaper.

## Per-file settings (for editing this system)

| File                                                                    | Model      | Effort | Mode   |
| ----------------------------------------------------------------------- | ---------- | ------ | ------ |
| `instructions/*`, `rules/*`, `knowledge/design-index.md`, `code-map.md` | Sonnet 5.5 | medium | AUTO   |
| `knowledge/environment.md`, `lessons.md`, `templates/*`, `logs/*`       | Haiku 5.5  | low    | AUTO   |
| `plans/tasks/*`, `private/PLAN.md`                                      | Opus 5.5   | high   | PLAN   |
| `hooks/*`, `settings.json`                                              | Sonnet 5.5 | high   | MANUAL |
| `skills/benchmark`                                                      | Sonnet 5.5 | low    | MANUAL |
| `skills/milestone-review`                                               | Opus 5.5   | high   | AUTO   |

Skills never set `model:` in their frontmatter: that would switch the main session's model for the turn
and re-read the conversation without the cache. Agents do set `model:` and `effort:`; they run in their
own context.

## usage-log.md

One line per task: `date | task | model | effort | mode | cost or usage from /usage | gate passed first
time? | better setting next time`. The recommendations above are starting estimates; the log corrects
them.
