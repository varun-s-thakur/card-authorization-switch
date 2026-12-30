---
paths:
  - "**/src/test/**"
  - "**/src/integrationTest/**"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Testing rules

- **Each test fails without the change it covers.** Before trusting a new test, break the code (or
  stash the fix) and watch it fail for the right reason. A guard that two
  callers share is broken for each of them apart (lesson L41).
- **Assert on what happened, never on elapsed time.** No "took under 50 ms". If timing matters, inject a
  `Clock` or fake scheduler and advance it.
- **No `Thread.sleep` for synchronisation.** Wait for a condition with a deadline (latch, future, poll
  helper). See `rules/concurrency.md`.
- **Fixed seeds, printed on failure.** Random and chaos tests take a seed from a property or default,
  log it, and accept it back so a failing run repeats exactly.
- **Real database, never the local service.** Integration tests use Testcontainers with
  `postgres:18-alpine`. Never connect to the PostgreSQL service on port 5432. Run tests in UTC.
- **Test cards come from the generator** (BIN starting with `99`, Luhn-valid). Never type a card-like
  number into a test, a fixture or a log expectation. Assert that logs and rows hold only masked PANs.
- **A blocked-write test must force the block.** Socket buffers differ between Windows and Linux CI:
  shrink the buffers and send enough data, instead of assuming the write blocks.
- **Assert the premise.** If a test needs a state to prove anything (a full queue, a stalled writer), it
  asserts that state first, or it can pass without the fix.
- **A test that something is refused also shows its nearest accepted neighbour** (50 headers pass, 51 do not). Without it the
  refusal can have another reason (lesson L59).
- **One behaviour per test**, named for the behaviour (`duplicateAfterCompletion_isAnsweredFromJournal`).
  Arrange, act, assert; AssertJ assertions with a clear failure message.
- **No shared mutable state between tests.** Each test owns its data (a fresh schema or unique keys).
- Malformed-input tests prove "rejected, never crashes": assert on the typed error, not just "no
  exception".
- Tests are code: same formatting, `-Werror`, and no ignored results. A skipped test needs a linked
  reason in the code and a line in the task's gate.
- Keep unit tests fast (the fast loop should take seconds); put slow or Docker-dependent tests in the
  integration source set so they can be run on their own.
