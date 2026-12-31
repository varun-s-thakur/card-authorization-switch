# Card authorization switch

A small card-payment switch that speaks ISO 8583 over TCP. A simulated acquirer sends authorization
requests; the switch routes them by card range (BIN) to simulated issuers and handles timeouts,
reversals, duplicates, issuer outages and load. Built from the public ISO 8583 spec only.

**Status:** the switch answers echo tests. It journals a valid authorization, routes it by card range, forwards it to
the issuer and passes the answer on. Without a usable answer it says `68` and queues a reversal advice in `saf`, which one
worker for each issuer sends as `0420` and then `0421` until the issuer confirms it (T13). A copy of a request gets the
answer of the first, and a used key with other content gets `94` (T14). An acquirer's `0400` undoes its `0100` in any state,
also if it comes first, and gets `00` once that is stored; a sweep finishes rows left `FORWARDED` (T15). `ChaosTest` mixes
all of this at random and compares the balances (T16). `issuer-sim` can be taken down and brought back (T19). An issuer is up only
while it answers echoes; when it is down its requests get `91` at once and its advices wait (T20). The pause between attempts of
an advice grows from 30 s to 30 min; the 10th refusal makes it a dead letter, which `switch requeue <id>` puts back (T21).
`OutageTest` takes an issuer down under load and brings it back (T22). Milestones 1 to 4 are done and reviewed (milestone 4: design
sections 35 to 37). Milestone 5, load and measure, has started: `acquirer-sim load` (T24, design 38) and the switch's metrics on `/metrics`
(T25, design 39). Prometheus,
one Grafana dashboard and four alerts are in `monitoring/` (T26, design 40). The baseline (T27, `BENCHMARKS.md`) is 600 requests/s with p99 under 50 ms. T28 found what grew the tail: commits wait for the
log flush of PostgreSQL, and the pool of 10 made a queue of it. The pool now has 30 connections (T29, design 23). T30 measured both pools in one session: the median is the same, the tail above 600
requests/s is much shorter, and p99 under 50 ms now holds at 700, only just. Milestone 5 is done and reviewed. Milestone 6, ship it, is
done and reviewed (T35): `docker compose up` runs the whole system in containers (T31, design 41). `infra/` makes one EC2 instance that runs it, and destroys
it; the stack ran there unchanged (T32, design 42). On that instance, a `c7a.2xlarge`, the rate with p99 under 50 ms
and no refusals is 2,000 requests/s (T33, `BENCHMARKS.md`); it was destroyed afterwards. `README.md` is written for strangers; design 43 says what 10 times the load
would need and 44 what went wrong (T34). Milestone 7, the ops console, is designed (T36): screens and libraries in design 45, the API in
46 and `admin/openapi.yaml`. The switch does its part of it (T37a): it says for each issuer whether it is up, since when and how fast it answers, `V8` holds
the indexes of the searches, and `admin/db/console-reader.sql` makes the read-only user (design 46, 47). `admin` answers the four
`GET`s (T37b) and the stream (T41); `console/` has its routes, layout and shared parts
(T38), the transactions screen with the trail of a payment (T39), the screens Store-and-forward and Issuers (T40) and the
live Overview (T41).
`docker compose up` now starts the console too, on 127.0.0.1:8080, where `admin` serves its files; a Playwright run takes an issuer down
and sees it there, also in CI (job `e2e`, T42, design 45 and 46). Milestone 7 is done and reviewed (T43), and with it the plan. Of the optional work after it, `switch settle` writes the settlement
file of a day (T44, design 48). Current task:
`.claude/plans/current-task.json`.

## Stack and modules

| Decision | Choice                                                                                                   |
| -------- | -------------------------------------------------------------------------------------------------------- |
| Language | Java 25 (LTS), no preview features. Virtual threads; each connection's writer is a platform thread       |
| TCP      | Plain blocking sockets. Netty only if milestone 5 profiling shows a need                                 |
| ISO 8583 | Own parser for a 16-field subset. Framing: 2-byte unsigned big-endian length prefix                      |
| Database | PostgreSQL 18, Flyway, HikariCP, plain JDBC (no JPA)                                                     |
| Tests    | JUnit 5, AssertJ, Testcontainers (`postgres:18-alpine`). Never the local PostgreSQL service              |
| Build    | Gradle wrapper (9.x), Kotlin DSL, version catalog. Modules `iso`, `switch`, `issuer-sim`, `acquirer-sim` |
| Console  | `admin` (module, Spring Boot, read-only API); `console/` (React + TypeScript, npm, Vite)                 |

## Rules

1. **Persist before send.** Commit a state change before the message that reflects it goes out. If the
   commit fails or its outcome is unknown, send nothing.
2. **68 vs 91.** `91`: the request never left the switch, nothing to reverse. `68`: it was sent but no
   usable answer came in time; queue a `0420` reversal advice in SAF at once, even if the issuer is up.
3. **Idempotency.** Key = acquirer ID + STAN + transmission date/time + inferred year, enforced by a
   unique index in the journal, not only in memory. Never forward a request to an issuer twice.
4. **Compare-and-set state changes:** `UPDATE ... WHERE id = ? AND state = ?`. Zero rows changed means
   the caller lost a race: record an event, send nothing.
5. **Bounded everything.** Every queue, map and executor has a cap and a stated policy when full. Every
   socket read, connect, wait, lock and database call has a timeout.
6. **Card numbers.** Never logged in full (first 6 and last 4 only). Encrypted at rest (AES-256-GCM, key
   from the environment) and HMAC-hashed for matching. Test cards only: generated, Luhn-valid, BINs
   starting with `99`. Never type a card-like number into a file.
7. **Public spec only.** Nothing from any employer or client, no personal notes, nothing from `private/`
   in tracked files. The repo is public.
8. No Spring or web dependency in `iso`, `switch`, `issuer-sim` or `acquirer-sim`.
9. Every behaviour change has a test. `.\gradlew.bat build` runs before a task is called done.
10. Plain Java first. A library needs a reason written in `docs/design.md`.
11. Money is `long` minor units. Time comes from an injected `Clock`. JVM and database sessions use UTC.
12. Commit or push only when the user asks. Never force-push. Never push to `main` once it is on GitHub.

## How to work here

One task per session. The loop, in short (full text: `.claude/instructions/workflow.md`):

1. **Settings first.** Run the `start-task` skill: read `.claude/plans/current-task.json`, show the
   recommended model, effort and mode against what is active, and **wait for the user's "go"**.
2. **Load only what the task needs:** `instructions/workflow.md`, the task spec in
   `.claude/plans/tasks/<id>.md`, the `docs/design.md` sections that `knowledge/design-index.md` names,
   matching lines of `knowledge/code-map.md` and `knowledge/lessons.md`. Not whole folders.
3. **Check the ground:** Docker running if tests need it, right branch, clean tree, tests green.
4. **Work** in small steps, tests with code. If the spec's approach proves wrong, stop and say so.
5. **Finish gate:** run the `finish-task` skill. Fill every row of `.claude/logs/gates/<id>.md` with
   evidence, write the next session's prompt to `.claude/plans/next-session.md`, back up to OneDrive.
6. **Hand over:** what changed, test result, open points, commit commands, the next prompt in a code
   block, then `TASK COMPLETE: <id>` on a line of its own. The Stop hook checks the gate; if it blocks,
   the task is not complete.

When this file and a spec disagree, say so and ask. A cheaper model or lower effort is better when the
task allows it (`.claude/instructions/model-routing.md`).

## What Claude Code does not load by itself

Read these on purpose, when the loop says so. Do not `@import` them: imports cost tokens every session.

| Folder                            | Holds                                                                   | Read when                                                                           |
| --------------------------------- | ----------------------------------------------------------------------- | ----------------------------------------------------------------------------------- |
| `.claude/instructions/`           | workflow, model routing, testing, git                                   | Step 2 of the loop; `testing.md` before running tests; `git.md` before any git work |
| `.claude/knowledge/`              | environment, design index, code map, lessons                            | Environment: first build or tool trouble. Others: step 2                            |
| `.claude/templates/`              | task spec, gate report, session prompt, benchmark entry, design section | When writing that kind of file                                                      |
| `.claude/plans/`, `.claude/logs/` | the current task, specs, gate files, logs (git-ignored)                 | Step 1 and step 5                                                                   |

`.claude/rules/*.md` load by themselves when a matching file is read. Skills and agents are listed in
`.claude/README.md`. Use an agent only when it keeps a lot of output out of the main session.

## Design notes

`docs/design.md` (written from T01) holds every decision with its reason. Read only the section that
`.claude/knowledge/design-index.md` points to, never the whole file. Behaviour changes update the same
section in the same change.

## Commands

Windows. Use PowerShell, or Claude's Bash tool (Git Bash). `bash` inside PowerShell starts WSL, which is
not what you want.

| Command                                                                                                                        | Does                                                                                                             |
| ------------------------------------------------------------------------------------------------------------------------------ | ---------------------------------------------------------------------------------------------------------------- |
| `.\gradlew.bat build`                                                                                                          | Compile, format check, all tests                                                                                 |
| `.\gradlew.bat test`                                                                                                           | Tests that need no Docker                                                                                        |
| `.\gradlew.bat integrationTest`                                                                                                | Tests against PostgreSQL 18; needs Docker                                                                        |
| `docker compose up -d --wait`                                                                                                  | Everything in containers: switch, issuers, database, monitoring, console on :8080; `.env` first (design 41)      |
| `docker compose up -d --wait postgres`                                                                                         | Only PostgreSQL 18 on 127.0.0.1:5433, for a switch on the host                                                   |
| `$env:PROMETHEUS_CONFIG='prometheus.host.yml'; docker compose up -d --wait postgres grafana`                                   | Monitoring of a switch on the host (design 40)                                                                   |
| `.\admin\build\install\admin\bin\admin.bat`                                                                                    | The console's API on :8080, its files too with `--console`; `CONSOLE_DB_URL`, `_PASSWORD`, `PROMETHEUS_URL` (46) |
| `npm ci`, then `npm run dev`, in `console/`                                                                                    | The console on localhost:5173; `/api` goes to `admin` on 8080 (design 45)                                        |
| `npm run api`, `typecheck`, `lint`, `format:check`, `test`, `build`, in `console/`                                             | Types from `admin/openapi.yaml`, then the checks of CI                                                           |
| `npm run e2e`, in `console/`                                                                                                   | Browser test on a running stack; first `npx playwright install chromium` (design 45)                             |
| `.\gradlew.bat spotlessApply`                                                                                                  | Fix formatting                                                                                                   |
| `.\gradlew.bat installDist`                                                                                                    | Build the runnable programs                                                                                      |
| `.\switch\build\install\switch\bin\switch.bat`                                                                                 | Run the switch on 127.0.0.1:8583, metrics on 9464, until Ctrl+C                                                  |
| `.\acquirer-sim\build\install\acquirer-sim\bin\acquirer-sim.bat echo`                                                          | Send an echo to the running switch                                                                               |
| `.\switch\build\install\switch\bin\switch.bat requeue <id>`                                                                    | Put a dead letter back; `<id>` as in `event=dead_letter`                                                         |
| `.\switch\build\install\switch\bin\switch.bat settle --date <yyyy-mm-dd> --out <dir>`                                          | The settlement file of a UTC day that has ended (design 48)                                                      |
| `.\issuer-sim\build\install\issuer-sim\bin\issuer-sim.bat --port 9001 --bin 99000101`                                          | One simulated issuer until Ctrl+C; type an outage (below)                                                        |
| `.\acquirer-sim\build\install\acquirer-sim\bin\acquirer-sim.bat authorize --bin 99000101`                                      | Send a purchase for a test card (design 29)                                                                      |
| `.\acquirer-sim\build\install\acquirer-sim\bin\acquirer-sim.bat load --bin 99000101 --connections 8 --tps 100 --duration-s 60` | Purchases at a fixed rate, latency from the planned time (design 38)                                             |
| `Get-Content demo/routes.sql -Raw \| docker compose exec -T postgres psql -U $env:DB_USER -d cardswitch`                       | Demo issuers and routes, after the switch has started once                                                       |
| `docker compose run --rm acquirer-sim authorize --host switch --bin 99000101`                                                  | A purchase at the switch in its container                                                                        |
| `terraform -chdir=infra test`                                                                                                  | Check the Terraform, AWS mocked; `plan`, `apply`, `destroy` of the EC2 box (design 42)                           |
| `node --test .claude/hooks/test/`                                                                                              | Hook tests (about 10 s)                                                                                          |
| `node .claude/hooks/finish-gate.mjs --check <id>`                                                                              | Check a task's gate file by hand                                                                                 |

Compose takes `DB_USER` and `DB_PASSWORD` from the environment, for monitoring `GRAFANA_ADMIN_PASSWORD`, and for the console's database user `CONSOLE_DB_PASSWORD`. The switch needs those two and `DB_URL`,
`PAN_ENCRYPTION_KEY`, `PAN_HMAC_KEY` and `PAN_KEY_VERSION` there (see `.env.example`; in containers `demo/make-env.sh` writes them), and rows in the tables `issuer`
(read at the start) and `route` (a change counts at once). It takes `--bind`, `--port`, `--metrics-bind` and `--metrics-port` (`GET /metrics`, design 39); `echo` takes `--host`, `--port`, `--count` and `--timeout-ms`
(design sections 15 and 16); `issuer-sim` also takes settings for cards, declines, delays and lost answers
(`--drop-percent`), and reads `refuse`, `hang-up`, `silent` and `up` from its standard input while it runs (section 29).
Later tasks add more.

## Safety

- Hooks (`.claude/hooks/`) block force push, push to `main` after the first push, edits to tracked
  migrations and writes to `.env` or key files. They ask before `git push`, `terraform apply/destroy`,
  AWS create/delete and Luhn-valid numbers outside the `99` BINs. Do not work around a block: say why it
  fired and ask.
- Docker Compose maps PostgreSQL 18 to host port **5433**. Never point the switch, tests or a benchmark at
  a PostgreSQL service on 5432.
- Laptop numbers are for before/after only. A number quoted publicly comes from the EC2 run (T33).
