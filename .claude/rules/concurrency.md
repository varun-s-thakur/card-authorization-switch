---
paths:
  - "switch/src/**"
  - "*-sim/src/**"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Concurrency rules (virtual threads, plain sockets)

## Threads

- **One virtual thread per blocking task.** Create them with `Executors.newVirtualThreadPerTaskExecutor()`
  or `Thread.ofVirtual()`. Never pool virtual threads, and never cache them.
- **Limit concurrency with a `Semaphore`**, not with a pool size. A database connection pool already
  acts as one; size it on purpose and say why in `design.md`.
- **A permit lasts as long as what it limits.** Give it back when the last work under it has ended, not when the
  connection or object that owns it is closed (lesson L21).
- Platform threads only for the accept loop if needed, scheduled housekeeping, the `LISTEN`
  connection and a socket's writer; name every thread (`Thread.Builder.name`).
- **Never a virtual reader and a virtual writer on one socket.** On Windows the write can stall for ever
  (JDK-8334574, lesson L14). Put the writer on a platform thread (`ConnectionThreads`).
- No `ThreadLocal` caches of expensive or non-thread-safe objects: with one virtual thread per task they
  never get reused.
- JDK 25 virtual threads no longer pin on `synchronized` (JEP 491, delivered in JDK 24). Native frames
  still pin. Even so, do not hold a monitor or lock across a socket or database call.

## Time

- **Every wait has a timeout:** socket connect, socket read, queue `poll`, `Future.get`, lock
  `tryLock`, semaphore `tryAcquire`, JDBC query. No unbounded `take()`, `join()` or `lock()` in the
  request path. The timeout value is a named constant or config with a comment saying where it comes from.
- Deadlines, not per-step timeouts, across a multi-step request: compute one deadline and pass it down.

## State

- **Bounded queues with a stated policy when full:** reject, drop oldest, or block with a timeout. Write
  the policy next to the declaration. Same for maps (the in-flight map has a cap and an eviction rule).
- Shared state changes go through one owner, or through compare-and-set in the database. A
  check-then-act on a `ConcurrentHashMap` is a bug; use `compute`/`putIfAbsent`/`replace`.
- **Lock order is written down** next to the locks. Nested locks follow it.
- **No lock held over a socket or database call** unless `design.md` says so for that lock.
- Restore the interrupt flag; treat interruption as cancellation and clean up (release permits, remove
  in-flight entries) in `finally`.
- Shutdown is part of the design: stop accepting, drain with a deadline, close sockets, then exit.
- Register a shutdown hook before the resource it closes is opened, and remember that
  `java.util.logging` drops its handlers in a hook of its own and creates none after it (lesson L15).

## Tests

- **Wait for a condition, not a duration.** Use a latch, a future, or a poll helper with a deadline.
  No `Thread.sleep` as synchronisation.
- Print the random seed on failure so a run can be repeated. Fixed seeds in CI.
- A concurrency test that cannot fail without the fix is not a test: show the interleaving it forces.
- Socket buffer sizes differ between Windows and Linux CI. A test that needs a blocked write must force
  one (small buffers, large payload), never assume one.
