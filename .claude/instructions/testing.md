Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Testing: which tests to run, and when

Read before running tests. The coding rules for test code are in `rules/testing.md`.

## Commands

| What           | Command                                                            | When                                                                                                                                                            |
| -------------- | ------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Hook tests     | `node --test .claude/hooks/test/`                                  | After any change under `.claude/hooks/`, and in the gate's `hooks` row                                                                                          |
| Fast loop      | `.\gradlew.bat :<module>:test`                                     | While working on one module                                                                                                                                     |
| Database tests | `.\gradlew.bat integrationTest`                                    | After a change to the journal, `Database` or a migration. Needs Docker                                                                                          |
| Full build     | `.\gradlew.bat build`                                              | Before a task is called done; includes format check, `-Xlint:all -Werror`, Error Prone, all tests                                                               |
| Tests for real | `.\gradlew.bat clean`, then `.\gradlew.bat build --no-build-cache` | For the gate: a plain `build` may run no test (L17). Two commands: in one, `spotlessJavaCheck` fails (L13). Not `--rerun-tasks`: it rebuilds `build-logic` (L9) |
| One test class | `.\gradlew.bat :<module>:test --tests <Class>`                     | Reproducing a failure                                                                                                                                           |

A failed random test names its seed. Repeat it with `.\gradlew.bat :iso:test "-Dfuzz.seed=<n>"`; the
quotes matter, PowerShell splits the argument at the dot without them. The chaos and outage tests take the same property:
`.\gradlew.bat :acquirer-sim:integrationTest --tests "*ChaosTest" "-Dfuzz.seed=<n>"`, or `"*OutageTest"` (about 40 s each,
need Docker).

Use PowerShell or Claude's Bash tool. `bash` typed into PowerShell starts WSL, which has no JDK here.

## Which tests, for which change

| Change                         | Run                                                                                     |
| ------------------------------ | --------------------------------------------------------------------------------------- |
| Hook or `settings.json`        | Hook tests, then a manual check that the hook still fires                               |
| `iso` module                   | `:iso:test` (round-trips, malformed input, fuzz)                                        |
| Anything touching the database | Integration tests (Testcontainers `postgres:18-alpine`). Docker Desktop must be running |
| Concurrency, state, SAF        | Unit tests plus the chaos test from milestone 3 on, with the printed seed               |
| Performance work               | The `benchmark` skill, not a unit test                                                  |
| `console/` (milestone 7)       | `npm test`, type check, lint; open the screen in a real browser for the `ui` gate row   |

## Rules of thumb

- Docker must be running before any build that includes integration tests (T07 onwards). If Docker is
  stopped, say so; do not skip the tests.
- Tests use Testcontainers. **Never** the local PostgreSQL service on 5432.
- The result files must be newer than the sources before they count as evidence in the gate.
- A flaky test is a bug in the test or the code. Find the cause; do not add a retry or a sleep.
- Assert on what happened (rows, messages, states), never on elapsed time.
- Chaos and load runs: close IntelliJ, browsers and other containers first (about 2.6 GB RAM is free).
- Many chaos runs in a row, or with 2 CPUs: run a copy of the compiled classes and their jars with the JUnit launcher, not through
  Gradle. The working directory needs `../demo/routes.sql`. In a container (`--cpus 2`, `-XX:ActiveProcessorCount=2`) mount the Docker
  socket and set `TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal`.
- Long output: use the `test-runner` agent. It returns counts and only the failures.

## Evidence for the gate's `tests` row

Test counts (run, failed, skipped) from the last full build, with the tests run and not `FROM-CACHE`, and the time of the last code change versus
the result files. For a task with no code (design, setup) write `N/A` and the reason.
