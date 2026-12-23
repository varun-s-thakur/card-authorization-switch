Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# Lessons

What went wrong before, and the fix. Read the entries that match the task. Add a line when a new kind of
mistake appears (and a rule in `rules/` if a file-level check could catch it).

| #   | Lesson                                                                                                                                                                               | Fix                                                                                                                                               |
| --- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------- |
| L1  | **Time zones.** A Debian-based PostgreSQL image can refuse some Windows time-zone names. A JVM or session left in the machine's zone also makes `timestamptz` comparisons confusing  | Run JVM and database sessions in UTC: `-Duser.timezone=UTC`, `SET TIME ZONE 'UTC'`. Store `timestamptz`. Tests run in UTC                         |
| L2  | **Socket buffers differ between Windows and Linux CI.** A test that needs a blocked write passed locally and hung or passed vacuously in CI because the buffer was bigger or smaller | A test that needs a blocked write must force one: small send/receive buffers and a payload larger than both. Never assume a write blocks          |
| L3  | **Timing assertions are flaky.** "Replied within 50 ms" fails on a loaded laptop or a shared CI runner                                                                               | Assert on what happened (states, rows, messages), never on elapsed time. Wait for a condition with a deadline. Inject a `Clock` when time matters |
| L4  | **Official pages can be unreachable.** While checking Java 25 facts in S0, openjdk.org answered 403 to automated fetches                                                             | Use another primary source (Oracle docs, release notes) or mark the claim unverified in the gate; never fill the gap from memory                  |
| L5  | **Hook commands must be a real executable.** Claude Code runs `command` plus `args` without a shell, so `"command": "node script.mjs"` fails                                         | Use `"command": "node"` with the script in `args` (`${CLAUDE_PROJECT_DIR}` is expanded in each argument)                                          |
| L6  | **Hooks may not be active in the session that created them.** Settings are read at session start                                                                                     | Test hook scripts directly (`node --test`, `node finish-gate.mjs --check <id>`), then confirm in the next session                                 |
