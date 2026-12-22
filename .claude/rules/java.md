---
paths:
  - "**/*.java"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Java rules (Java 25)

Only what the compiler, `-Xlint:all -Werror`, Spotless and Error Prone cannot catch.

## Language and platform

- **No preview features.** In JDK 25, Structured Concurrency (JEP 505), Primitive Types in Patterns and
  Stable Values are still preview; Scoped Values, Flexible Constructor Bodies, Module Import
  Declarations and compact source files are final. Never add `--enable-preview`.
- **Records and sealed types for data and outcomes.** A result is a sealed interface with record cases
  (`Approved`, `Declined(code)`, `TimedOut`), not a nullable field or a magic string.
- **Exhaustive `switch`** over sealed types, with no `default` branch: a new case must break the build.
- **Money is `long` minor units**, never `double` or `float`. Currency travels with the amount.
- **Time comes from an injected `Clock`.** No `Instant.now()` or `System.currentTimeMillis()` in logic.
  Durations for timeouts use `System.nanoTime()` deltas, never wall clock.
- **Immutable by default.** `final` fields, unmodifiable collections returned from public methods,
  defensive copy of `byte[]` at API edges.

## Resources and errors

- try-with-resources for every socket, stream, `Connection`, `Statement`, `ResultSet`.
- No swallowed exceptions. Catch the narrowest type; either handle it (and say how), wrap it with the
  cause, or let it propagate. An empty `catch` needs a comment saying why that is safe.
- Never catch `InterruptedException` without restoring the flag (`Thread.currentThread().interrupt()`)
  or rethrowing.
- Validate at the boundary (a parsed message, a config value) and fail with a typed exception. Inside
  the module, trust the types.
- No `null` as a return for "not found" in new code: use `Optional` or a sealed result.

## Card data and logging

- **A PAN never appears in full** in a log line, exception message, `toString()`, test name or
  assertion message. Use the masked form (first 6, last 4). Message and card types override `toString`
  to mask.
- Log with a stable key=value shape and the transaction or STAN, not message dumps.
- Test card numbers come from the generator (BIN `99...`), never typed by hand.

## Design

- Prefer composition and small classes with one reason to change. No static mutable state.
- No reflection, no `sun.misc.Unsafe`, no `Thread.stop`-style APIs.
- A new dependency needs a reason in `docs/design.md`.
- Public methods that can block say so in their Javadoc, and take or document their timeout.
