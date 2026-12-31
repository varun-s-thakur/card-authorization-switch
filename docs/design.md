# Design: card authorization switch

## 1. Scope and how to read this file

**Decision.** This file records every design decision with its reason. It is written one milestone at a
time, before the code. Sections 2 to 9 cover the stack. Sections 10 to 19 cover milestone 1: the switch
and the acquirer simulator speak ISO 8583 over TCP and prove it with an `0800/0810` echo. Sections 20 to 29
cover milestone 2: the journal, two issuers, routing and card encryption. Sections 30 to 34 cover milestone 3:
timeouts, reversals, copies and unfinished rows. Sections 35 to 37 cover milestone 4: issuers that are down, back-off, dead letters
and `requeue`. Sections 38 to 40 cover milestone 5: the load mode, the metrics, and the alerts on them. Sections 41 to 44 cover milestone 6: the
stack in containers, the benchmark machine, what 10 times the load would need, and what went wrong. Sections 45 to 47 cover milestone 7: the console, its API and what it reads. Section 19 holds the limits of all milestones. A rule of milestone 4 holds once the task named beside it (T19
to T22) is done.

**Why.** A wrong decision about framing or parsing is cheap to change on paper and expensive to change
once three processes depend on it. The rejected alternative was to let the code be the documentation:
code shows what was done, not why, or what was turned down.

**Behaviour.**

- Each section has the same parts: Decision, Why, Behaviour, Failure modes, Tests, Open questions.
- A change in behaviour updates its section in the same commit.
- Everything here comes from public knowledge of ISO 8583 (the 1987 version of the message layout). It
  describes no real network's private variant. The limits, timeouts and presence rules are this
  project's own choices.
- Test cards are generated. Their BINs start with `99`.

**Failure modes.** The file and the code drift apart. The check at the end of each task asks whether
behaviour changed and whether the section changed with it.

**Tests.** None. Every other section names the test classes that prove it.

**Open questions.** None.

## 2. Language: Java 25

**Decision.** Java 25 (LTS), with no preview features. One blocking virtual thread per task. The one
exception is a connection's writer, which is a platform thread (section 15).

**Why.** Virtual threads make a blocked thread cheap, so the code can read top to bottom and still hold
many connections. Since JDK 24 a virtual thread that blocks inside `synchronized` no longer pins its
carrier thread. Rejected: Java 21, which still has that pinning problem; Kotlin or Go, which add nothing
this project needs; preview features such as structured concurrency, whose API can change between
releases.

**Behaviour.**

- `--enable-preview` is never used.
- The JVM runs in UTC (`-Duser.timezone=UTC`), in production and in tests.
- Time comes from an injected `Clock`. Deadlines use differences of `System.nanoTime()`, never the wall
  clock.
- Money is a `long` in minor units.

**Failure modes.** A native call still pins the carrier thread. Nothing in milestone 1 makes one on the
message path.

**Tests.** `JavaRuntimeTest` (T02) checks that tests run on Java 25 and in UTC.

**Open questions.** None.

## 3. TCP layer: plain blocking sockets

**Decision.** `ServerSocket` and `Socket` with blocking streams: a virtual thread reads each connection and
a platform thread writes it (section 15). No Netty.

**Why.** The code is short, a stack trace shows the whole story, and a profiler shows our code and not a
framework's. Rejected for now: Netty, which handles far more connections per core but brings its own
threading model, buffer reference counting and a large dependency. NIO selectors were rejected for the
same complexity without Netty's polish.

**Behaviour.** Section 11 defines framing and section 15 defines connections, limits and timeouts.

**Failure modes.** A blocking write has no timeout in the JDK. Section 15 adds one.

**Tests.** `ConnectionTest`, `AcquirerListenerTest` (T04a).

**Open questions.** Netty comes back only if profiling in milestone 5 shows that the socket layer is the
bottleneck.

## 4. ISO 8583 parser: our own

**Decision.** A small parser and builder in the `iso` module, for the subset in section 10 only.

**Why.** The subset is 16 fields, and what happens to a malformed message is a core part of this design,
so it must be under our control. Rejected: jPOS (AGPL-3.0, and a whole framework); j8583 (Apache 2.0),
which would do the job but would hide the part this project is about.

**Behaviour.** Sections 11 to 14.

**Failure modes.** A bug shared by the encoder and the decoder passes a round-trip test. At least one
frame is therefore written out by hand, byte by byte, from section 12 (the golden frame).

**Tests.** `IsoCodecRoundTripTest`, `MalformedInputTest`, `DecoderFuzzTest` (T03).

**Open questions.** None.

## 5. Database: PostgreSQL 18 with plain JDBC

**Decision.** PostgreSQL 18, Flyway migrations, a HikariCP pool and plain JDBC. No JPA. First used in
milestone 2.

**Why.** The switch needs exactly what PostgreSQL does well: a unique index for the idempotency key,
compare-and-set updates that report how many rows changed, `FOR UPDATE SKIP LOCKED` for the
store-and-forward queue, and `LISTEN/NOTIFY` to refresh routing. Plain JDBC keeps every statement and
transaction boundary visible. Rejected: JPA, which hides when a statement runs, and "commit before send"
depends on knowing that; an embedded database, which would not behave like the real one under
concurrency.

**Behaviour.** Nothing in milestone 1 touches a database. Schema: section 20. States: section 21. Pool, limits
and libraries: section 23.

**Failure modes.** Sections 20, 21 and 23.

**Tests.** From milestone 2, against `postgres:18-alpine` in Testcontainers.

**Open questions.** None here; section 23 has the pool size and what it was measured with.

## 6. Tests: JUnit 5, AssertJ, Testcontainers

**Decision.** JUnit 5 and AssertJ for all tests. Testcontainers for tests that need PostgreSQL (from
milestone 2). Fuzz tests are plain loops with a fixed seed.

**Why.** These are the common tools and need no explanation. Rejected: jqwik for property tests, because
a seeded loop of random frames covers our cases with no extra library; mocking libraries, because small
interfaces and loopback sockets are enough.

**Behaviour.**

- A random test prints its seed when it fails and accepts it back (`-Dfuzz.seed=<n>`). The build passes
  the property on to the test JVM. In PowerShell, quote it: `"-Dfuzz.seed=<n>"`.
- Tests assert on results, messages and states, never on elapsed time.
- Card numbers in tests come from `TestCards` (section 17). None is typed into a file.
- Tests that need Docker are in the source set `integrationTest` of `switch` and, from T10, of `acquirer-sim`, so that `test` runs
  without it. `build` runs both. They start one container for the test JVM and make a new database for each class.

**Failure modes.** Socket buffers differ between Windows and Linux, so a test that relies on a write
blocking can pass on one and hang on the other. Such a test sets small buffers and keeps sending until
the write blocks.

**Tests.** Not applicable.

**Open questions.** JUnit 6 is available. The project stays on the newest 5.x for now; moving is a version
change in the catalog, and the user decides.

## 7. Build: Gradle with five modules

**Decision.** The Gradle wrapper (9.x), Kotlin DSL and a version catalog. Modules: `iso`, `switch`,
`issuer-sim`, `acquirer-sim` and, from T37b, `admin`. Shared build settings live in two convention plugins in `build-logic`: one for every
module, one for the modules whose tests need Docker.

**Why.** The three programs share message code but run as separate processes, as they would in real life.
Rejected: Maven, which is more verbose for shared settings; a single module, which would let the switch
reach into simulator code.

**Behaviour.**

- Toolchain Java 25, `options.release = 25`, `-Xlint:all -Werror`.
- Versions live only in `gradle/libs.versions.toml`.
- The wrapper carries the distribution's SHA-256.
- `iso`, `switch`, `issuer-sim` and `acquirer-sim` have no Spring or web dependency. `admin` takes the Spring Boot platform and with it
  JUnit 6; the others stay on 5.
- Build-time tools, both added in T02:
  - **Spotless** (plugin 8.12.0) with google-java-format 2.0.0, default style. One format, nothing to
    configure. `build` fails on a badly formatted Java file or an unused import, which `javac` does not warn
    about; `spotlessApply` fixes it. Spotless's changelog requires google-java-format 1.30.0 or newer on
    JDK 25.
  - **Error Prone** 2.54.0, through the `net.ltgt.errorprone` plugin: bug patterns the compiler accepts.
    Its own CI at that release runs on JDK 25.
- Line endings are LF on every system (`.gitattributes`); only `.bat` files are CRLF.
- The programs and the tests start with `-Duser.timezone=UTC`.
- `switch` and `acquirer-sim` have a source set `integrationTest` (section 6) through the plugin
  `cardswitch.integration-test`, added in T10. `switch` has test fixtures with a database, card keys and a running
  switch, which both of them use.
- The build never downloads a JDK: JDK 25 must be installed.
- CI runs `./gradlew build` and the hook tests on Linux, on every branch push and pull request.

**Failure modes.** A build tool lags behind the JDK and breaks the build. The tool is then left out and
the reason written here, instead of lowering the JDK.

**Tests.** The build itself, locally and in CI.

**Open questions.** None.

## 8. Spring Boot only in `admin`

**Decision.** Spring Boot appears only in the `admin` module (milestone 7), a separate process with a
read-only API. `NoSpringTest` in every other module fails if Spring or a web server is on its class path (T37b). The build compiles it from
`gradle/no-spring-test` into each.

**Why.** The message path stays small, starts fast and is easy to profile. Rejected: Spring in the switch,
which would add a container, proxies and its own thread pools to a program that has one job.

**Behaviour.** The four modules of milestone 1 use constructors for wiring and a `main` method that builds
the objects.

**Failure modes.** A dependency added to `iso` spreads to every module, so `iso` has none beyond the JDK.

**Tests.** `NoSpringTest` (T37b), tried with Spring planted in `iso`.

**Open questions.** None. What `admin` does is in section 46.

## 9. Logging: `System.Logger`

**Decision.** The JDK's `System.Logger`, with the default `java.util.logging` backend and one line per
event in `key=value` form.

**Why.** Milestone 1 needs a few event lines and no features beyond that. Rejected: SLF4J with Logback,
which is better at asynchronous and structured output, but is two dependencies with no use yet.

**Behaviour.**

- A line starts with `event=<name>`, then `conn=<id>`, then details. Example:
  `event=unreadable_message conn=7 fault=TRAILING_BYTES offset=39 length=44`.
- Levels: `INFO` for start, stop, connect and disconnect; `WARNING` for faults; `ERROR` for a bug or a
  resource failure; `DEBUG` for each message.
- A line never holds raw frame bytes or a full card number (section 17). A message that could not be read
  is described by fault, offset, field number and length only.
- `SwitchMain` sets a one-line format, `<time> <level> <message>` with the time's offset from UTC, and names
  `SwitchLogManager` as the log manager. A `-D` on the command line wins over both.

**Failure modes.** The backend writes synchronously, so a slow console slows the message path. A flood of
faulty messages could also flood the log; the fault limit in section 14 bounds that per connection.
A connection refused at the cap logs one line, and nothing bounds how often a peer tries. That is
acceptable while only the loopback address is served; the refusals are also a metric (section 39).
A console that stops reading without closing would block every thread that logs, the switch's shutdown
included; only a kill ends that.
`java.util.logging` removes its handlers in a shutdown hook of its own, which runs at the same time as the
switch's, so the lines of the close were lost (seen in T04b). `SwitchLogManager` holds that back until the
switch has closed. It also creates the handlers before the switch's hook is registered. The JDK creates
them at the first line that passes the level check, and no longer once its own hook has started, so a
switch that had logged nothing until then lost every line of its close (found in T05). That happened when
the start hung, and with the root level at `WARNING`. Rejected: closing the switch from somewhere else than a shutdown hook, as Ctrl+C gives
no other place; a log handler of our own, which the same hook would remove.

**Tests.** `PanTest` (T03) checks masking; `AcquirerHandlerTest` (T04b) checks that fault events hold no
card number. `SwitchMainTest` (T04b, T05) runs the switch in a JVM of its own and checks that the lines of
the shutdown are printed, also when they are the first lines of all.

HikariCP and Flyway (milestone 2) log through SLF4J. A binding to `java.util.logging` sends their lines to the
same place and in the same line format, but not as `event=` lines. Our own code does not use SLF4J. HikariCP
prints the exception of a connection that broke, with its stack: a text about the connection, not a row.

**Open questions.** If the milestone 5 profile shows logging as a cost, revisit an asynchronous backend. It
would also keep a console that stops reading from blocking the threads that log.

## 10. Message subset

**Decision.** Nine message types, 16 data fields and 11 response codes.

**Why.** This is the smallest set that covers an authorization, its reversal and a link check. Field 70 is
included because it is what marks an `0800` as an echo test, and because it lives in the secondary bitmap,
which milestone 1 then exercises from the first message. Rejected: `0200` financial messages, PIN and chip
fields, and sign-on/sign-off, none of which changes how the switch handles failures.

**Behaviour.**

| MTI    | Meaning                    | Sent by                              | Response |
| ------ | -------------------------- | ------------------------------------ | -------- |
| `0800` | Network management request | Either side of a link                | `0810`   |
| `0100` | Authorization request      | Acquirer to switch, switch to issuer | `0110`   |
| `0400` | Reversal request           | Acquirer to switch only (section 32) | `0410`   |
| `0420` | Reversal advice            | Switch to issuer only                | `0430`   |
| `0421` | Reversal advice, repeated  | Switch to issuer only                | `0430`   |

An `0421` has the same content as its `0420`; only the MTI differs.

The switch's **acquirer port accepts these requests: `0800`, `0100`, `0400`.** Section 14 says what
happens to anything else.

| Code | Meaning                | In milestone 1                                                  | Now                                                       |
| ---- | ---------------------- | --------------------------------------------------------------- | --------------------------------------------------------- |
| `00` | Approved, or echo OK   | Echo                                                            | Also from an issuer; an `0400` is taken over (section 32) |
| `05` | Do not honour          | Not sent                                                        | From an issuer                                            |
| `12` | Invalid transaction    | Request type not accepted on this port; field 70 is not `301`   | Also: an `0400` that does not fit its original            |
| `14` | Invalid card number    | Not sent                                                        | The switch: Luhn check fails. An issuer: unknown card     |
| `30` | Format error           | A field is malformed, missing or not allowed                    | Also: no year fits field 7; card number in field 37 or 42 |
| `51` | Insufficient funds     | Not sent                                                        | From an issuer                                            |
| `61` | Over the card's limit  | Not sent                                                        | From an issuer                                            |
| `68` | Response received late | Not sent                                                        | The switch: no usable answer came (section 30)            |
| `91` | Issuer unavailable     | Every valid `0100` and `0400`, because there are no issuers yet | No route, link down, 256 in flight                        |
| `94` | Duplicate              | Not sent                                                        | The switch: a used key with other content (section 33)    |
| `96` | System error           | Not sent                                                        | The switch's STAN is still in use (section 25)            |

The `94` is also for an `0400` with a used key, and the `30` for the faults of an `0400` in step 1 of section 32. An `0400` never
gets `91`: the switch takes it over, whatever its issuer does.

**Failure modes.** Someone reads the `00` to an `0400` as "the issuer has reversed it". It says only that the switch will see to it
(section 32).

**Tests.** `IsoCodecRoundTripTest` (T03) covers every MTI; `AcquirerHandlerTest` (T04b) covers the codes
sent on the reader thread, `AuthorizationHandlerTest` (T09b) those of an `0100`, `ReversalHandlerTest` (T15) those of an `0400`.

**Open questions.** None.

## 11. Framing

**Decision.** Each message is preceded by a 2-byte unsigned big-endian length. The length counts the
message only, not itself. A message is 12 to 512 bytes long.

**Why.** TCP delivers a stream of bytes, not messages, so something must mark the boundaries. A 2-byte
length is common and simple. Rejected: a 4-digit ASCII length, which adds a parse step; a delimiter byte,
which could appear inside a binary bitmap.

**Behaviour.**

- `length = (b0 & 0xFF) << 8 | (b1 & 0xFF)`.
- The minimum, 12, is the MTI (4) plus the primary bitmap (8). The largest legal message in the subset is
  an `0420` of 184 bytes, so 512 leaves room without letting a peer ask for much memory.
- The length is checked **before** a buffer is allocated.
- A length outside 12 to 512 closes the connection.
- The end of the stream between frames is a normal disconnect. Inside a frame (including after one length
  byte) it is a fault.
- The first length byte may take as long as the idle timeout. From that byte on, the whole frame must
  arrive within the frame deadline of 5 s (section 15).
- The writer sends the length and the message in one `write` call, and refuses a message outside 12 to
  512 bytes before writing anything.

**Failure modes: how this could go wrong.**

| Mistake or attack                       | Effect                                                | Defence                                        |
| --------------------------------------- | ----------------------------------------------------- | ---------------------------------------------- |
| Length read as a signed `short`         | `0x8000` and above become negative                    | Mask each byte with `0xFF`; test with `0x8000` |
| `read` returns fewer bytes than asked   | The rest of the message is read as a new length       | Loop until the frame is full                   |
| A peer sends one byte every few seconds | A per-read timeout never fires and the reader is held | One deadline for the whole frame               |
| A peer announces a huge length          | Memory is allocated for data that never comes         | Check the limit before allocating              |
| A wrong length                          | Every later message is read from the wrong place      | Close: a byte stream can't be re-synchronised  |

**Tests.** `FrameReaderTest`, `FrameWriterTest` (T04a).

**Open questions.** None.

## 12. Encoding, bitmaps and field formats

**Decision.** Fields are ASCII. Bitmaps are binary: 8 bytes each. The secondary bitmap is supported, for
fields 70 and 90 only.

**Why.** ASCII fields can be read in a hex dump and have no odd-length cases. The 1987 layout defines the
bitmap as 64 bits, and a binary bitmap keeps to that. Rejected: BCD numbers, which save about 40 bytes a
message at the price of padding rules for odd lengths; a bitmap as hexadecimal text, which is easier to
read but further from the definition.

**Behaviour.**

A message is: MTI (4 ASCII digits), primary bitmap (8 bytes), secondary bitmap (8 bytes, only if bit 1 is
set), then the fields in ascending order.

- **Bit order.** Bit 1 is the most significant bit of the first byte. Bit _n_ is in byte `(n - 1) / 8`
  with mask `0x80 >> ((n - 1) % 8)`.
- **Bit 1** says a secondary bitmap follows. It is not a field. It is set exactly when a field above 64 is
  present, so an all-zero secondary bitmap is a fault.
- **Bit 65** would announce a third bitmap. It is always a fault.
- **Characters.** Always `US_ASCII`, never the platform's default charset. A byte above `0x7F` in a field
  is a format fault.
- **Fixed `n` fields** are right-justified and filled with zeros on the left.
- **Fixed `an` and `ans` fields** are left-justified and filled with spaces on the right.
- **LLVAR fields** have a length of 2 ASCII digits, then the value with no padding.
- The builder pads short values, and refuses empty, long or invalid ones. A message stores values as they are on
  the wire, padding included, so decode then encode gives the same bytes.

| Field | Name                      | Format       | Content rule                                                                                                                                                       |
| ----- | ------------------------- | ------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 2     | Card number (PAN)         | n..19, LLVAR | 12 to 19 digits. The Luhn check is not a format rule: the switch does it in milestone 2 and answers `14` (section 26)                                              |
| 3     | Processing code           | n6           | Digits                                                                                                                                                             |
| 4     | Amount                    | n12          | Digits; minor units, read as `long`                                                                                                                                |
| 7     | Transmission date/time    | n10          | `MMDDhhmmss` in UTC. A real month and day (29 February is allowed: there is no year), hour 00 to 23, minute and second 00 to 59                                    |
| 11    | STAN (trace number)       | n6           | `000001` to `999999`                                                                                                                                               |
| 12    | Local time                | n6           | `hhmmss`, same ranges as field 7                                                                                                                                   |
| 13    | Local date                | n4           | `MMDD`, same rule as field 7                                                                                                                                       |
| 32    | Acquirer ID               | n..11, LLVAR | 1 to 11 digits                                                                                                                                                     |
| 37    | Retrieval reference (RRN) | an12         | Letters and digits, then space padding. Not all spaces                                                                                                             |
| 38    | Authorization code        | an6          | Same rule as field 37                                                                                                                                              |
| 39    | Response code             | an2          | One of the 11 codes in section 10                                                                                                                                  |
| 41    | Terminal ID               | ans8         | Printable ASCII, `0x20` to `0x7E`                                                                                                                                  |
| 42    | Merchant ID               | ans15        | Printable ASCII, `0x20` to `0x7E`                                                                                                                                  |
| 49    | Currency                  | n3           | Digits (ISO 4217 numeric). Not checked against the list                                                                                                            |
| 70    | Network management code   | n3           | Digits. `301` means echo test                                                                                                                                      |
| 90    | Original data elements    | n42          | Original MTI (4, must be `0100`), STAN (6), field 7 (10), acquirer ID (11, zero-filled on the left), forwarding ID (11, zeros). Each part follows its field's rule |

**Golden frame.** An echo request with field 7 = `1223093817`, field 11 = `000001`, field 70 = `301`.
The message is 39 bytes (`0x0027`):

```
00 27                            length
30 38 30 30                      MTI 0800
82 20 00 00 00 00 00 00          bits 1, 7, 11
04 00 00 00 00 00 00 00          bit 70
31 32 32 33 30 39 33 38 31 37    field 7
30 30 30 30 30 31                field 11
33 30 31                         field 70
```

**Failure modes.** An off-by-one in the bit order shifts every field, and a round-trip test does not
notice because both sides are wrong together. The golden frame does. Field 7 has no year: whoever needs
one (the idempotency key) must infer it: section 28.

**Tests.** `BitmapTest`, `FieldFormatTest`, `IsoCodecRoundTripTest` (T03).

**Open questions.** None.

## 13. Which fields each message carries

**Decision.** One table, enforced by one class (`PresenceRules`) that both the encoder and the decoder use.

**Why.** If each side had its own copy, the switch could send what it would refuse to receive. Rejected:
accepting unexpected fields and ignoring them, which hides mistakes in the sender.

**Behaviour.**

M = mandatory. E = echo: mandatory, with the same value as in the request. C = conditional. A dash means
the field is not allowed.

| MTI                    | 2   | 3   | 4   | 7   | 11  | 12  | 13  | 32  | 37  | 38  | 39  | 41  | 42  | 49  | 70  | 90  |
| ---------------------- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `0800`                 | -   | -   | -   | M   | M   | -   | -   | -   | -   | -   | -   | -   | -   | -   | M   | -   |
| `0810`                 | -   | -   | -   | E   | E   | -   | -   | -   | -   | -   | M   | -   | -   | -   | E   | -   |
| `0100`                 | M   | M   | M   | M   | M   | M   | M   | M   | M   | -   | -   | M   | M   | M   | -   | -   |
| `0110`                 | -   | E   | E   | E   | E   | -   | -   | E   | E   | C1  | M   | E   | -   | E   | -   | -   |
| `0400`, `0420`, `0421` | M   | M   | M   | M   | M   | M   | M   | M   | M   | C2  | -   | M   | M   | M   | -   | M   |
| `0410`, `0430`         | -   | E   | E   | E   | E   | -   | -   | E   | E   | -   | M   | E   | -   | E   | -   | E   |

- **C1:** mandatory when field 39 is `00`, not allowed otherwise.
- **C2:** optional: the authorization code of the original, if it is known.
- `Mti.echoedFields()` gives the E fields of a response type from the same table, so that whoever builds a
  response keeps no copy of it.
- **Field 2 is never in a response.** The other fields are enough to match it, so the card number stays
  off the wire where nobody needs it.
- `PresenceRules` checks that a field is there or not. Whether an E field **equals** the request is checked
  by whoever matches the response to its request. A response that matches nothing is dropped with an event.

**Error-reply rule.** A `30` or `12` answers a request that may itself lack fields or hold bad ones, so
the reply can't always echo them all:

- When field 39 is `30` or `12`, every E field is optional. Any E field that is present must be valid.
- Nothing else is relaxed. Field 39 stays mandatory, fields marked with a dash stay forbidden, and field
  38 stays absent.
- With any other code, or when field 39 is missing or invalid, all E fields are mandatory.
- The encoder and the decoder both follow this rule.

**Failure modes.** A `30` that lacks field 7, 11 or 70 can't be matched by the sender. The sender logs it
and its request times out, which is safe: it is the same result as no answer.

**Tests.** `PresenceRulesTest` (T03) covers every cell of the table and the error-reply rule, for the
encoder and the decoder. `AcquirerHandlerTest` (T04b) covers an `0800` with a bad field 11.

**Open questions.** None.

## 14. Reading a message and handling bad input

**Decision.** The decoder never throws on bad input. It returns one of three results. The handler turns
the result into one of four actions: answer, drop, close, or answer with an error code.

**Why.** Bad input is normal on a network port, so it is a result and not an exception. Whether to answer
depends on how much of the message can be trusted. Rejected: closing on every fault, which lets one bad
message interrupt all the good ones on a link; answering every fault, which would echo fields that may
have been read from the wrong place.

**Behaviour.**

`DecodeResult` is a sealed type:

- `Valid(message)`
- `Invalid(validFields, violations)`: the message could be split into fields, but some are malformed,
  missing or not allowed. `validFields` is a message of the same type (`mti()`) that holds only the fields
  that passed their format rule. A malformed field is reported once, as malformed, and not also as
  missing or not allowed.
- `Unreadable(fault, field, offset, length)`: the message can't be split into fields.

A violation is a kind, a field, the offset where the field starts and the length of its value; a missing
field has offset `-1`. Violations come in field order. In `Unreadable`, `field` is the field or bit at
fault (0 if none) and `length` is a byte count that depends on the fault. Neither ever holds a value.
All bits are looked up before any field is read, so an unknown field is reported before a later overrun.

**Order of checks for a complete frame. The first failure decides the outcome.**

1. **Structure**, which includes "the MTI is in the subset". Fails: drop.
2. **MTI accepted on this port.** A request that is not accepted: answer `12`. A response goes to matching
   and is never answered.
3. **Field format.** Fails: answer `30`.
4. **Presence.** Fails: answer `30`.
5. **Field 70 value** (`0800` only). Not `301`: answer `12`.

The decoder does not know the port. It does steps 1, 3 and 4 and reports steps 3 and 4 together; the
handler checks the MTI against the port **before** it looks at the violations. So an `0420` with a
malformed field on the acquirer port gets `12`, not `30`.

| Fault                                                                                                                                                                                                                                                       | Action                                                                                  |
| ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------- |
| Length below 12 or above 512; the stream ends inside a frame; the frame is not complete within 5 s                                                                                                                                                          | **Close.** The next message boundary is unknown                                         |
| MTI is not 4 digits, or not in the subset; a bitmap names a field outside the subset; third bitmap announced; secondary bitmap missing or all zero; an LLVAR length is not 2 digits or is above the maximum; a field runs past the end; bytes are left over | **Drop**, no answer. The boundary is still known, so the connection stays open          |
| Request accepted on this port, but a field is malformed, missing or not allowed                                                                                                                                                                             | **Answer `30`**, echoing only the E fields that are valid                               |
| Request in the subset but not accepted on this port, or field 70 is not `301`                                                                                                                                                                               | **Answer `12`**, echoing only the E fields that are valid                               |
| A response that is invalid or matches nothing                                                                                                                                                                                                               | **Drop.** A response is never answered, or two peers could answer each other for ever   |
| The same field twice                                                                                                                                                                                                                                        | Can't happen on the wire: a field has one bit. The builder refuses to set a field twice |
| 10 faulty messages in a row on one connection                                                                                                                                                                                                               | **Close**                                                                               |

An LLVAR length that is readable but too short for its field (for example a card number of 5 digits) is
a format fault, because the message can still be split. The answer is `30`.

**What counts towards the 10 in a row.**

| Effect      | Outcomes                                                                                                                                    |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| Adds 1      | An unreadable message dropped; a `30` sent; a `12` sent, for either reason; an invalid response dropped                                     |
| Resets to 0 | Any other answer to a request; a valid response that matches its request. A valid `0100` resets it when it is accepted, whatever its answer |
| No change   | A valid response that matches nothing. A late answer is normal from milestone 3 and says nothing about the peer's quality                   |

Faults that close the connection at once never reach the count. If the 10th fault has an answer, that
answer is queued first and the connection then closes in the orderly way described in section 15.

**Events of the handler.** At `WARNING`: `unreadable_message` (fault, field, offset, length),
`request_refused` (`rc`, with the reason or the violations), `invalid_response` (violations),
`unmatched_response`. At `DEBUG`: `echo`. A violation is
printed as field number and kind. The STAN is added when it passed its format rule. An issuer link adds
`mismatched_response` (field numbers) at `WARNING` and `matched_response` at `DEBUG`. Section 27 lists the
events of an authorization, section 32 those of a reversal.

`MessageChecks` does the steps above, the echo and the refusals for both sides. `AcquirerHandler` and
`IssuerHandler` say which requests they accept and what a valid response means.

**Structural fault kinds:** `BODY_TOO_SHORT`, `MTI_NOT_NUMERIC`, `MTI_NOT_SUPPORTED`,
`SECONDARY_BITMAP_MISSING`, `SECONDARY_BITMAP_EMPTY`, `TERTIARY_BITMAP`, `FIELD_NOT_SUPPORTED`,
`BAD_LENGTH_PREFIX`, `FIELD_OVERRUNS_MESSAGE`, `TRAILING_BYTES`. **Violation kinds:** `BAD_FORMAT`,
`MISSING`, `NOT_ALLOWED`.

**Failure modes.**

- **Logging the bad message.** The bytes that couldn't be parsed may be a card number, or part of one.
  Events carry the fault, field number, offset and lengths, never bytes. This includes an MTI that wasn't
  recognised.
- **A crash on hostile input.** An unexpected exception in the decoder would end the reader thread. The
  fuzz test feeds it changed and random messages of any length, including empty ones.
- **Reading past the message.** Every field length is checked against the bytes that remain before the
  field is read.

**Tests.** `MalformedInputTest`, `DecoderFuzzTest` (T03); the fault count in `ConnectionTest` (T04a); each
answer and the order of checks in `AcquirerHandlerTest` (T04b); the issuer side in `IssuerHandlerTest` (T09a).

The issuer side uses the same limit and the same counting; section 24 says why.

**Open questions.** None.

## 15. Connections

**Decision.** Each connection has two threads with a bounded queue between them: a virtual thread that
reads and a platform thread that writes. A shared watchdog closes a socket whose write takes too long.

**Why.** From milestone 2 several threads will answer on one connection. A single writer keeps their
frames from mixing, without holding a lock during a socket call. The JDK has a timeout for reads
(`SO_TIMEOUT`) but none for writes, so a peer that stops reading would block a writer for ever. Rejected:
a lock around the socket, which every answering thread would wait on when a peer is slow; one thread for
both directions, which can't read while it writes.

The writer is a platform thread because the two threads of one socket must not both be virtual. On
Windows the JDK can then lose the wake-up of a write that had to wait
([JDK-8334574](https://bugs.openjdk.org/browse/JDK-8334574)): the writer stays blocked although the peer is
reading. It was reproduced in T04a with plain sockets on JDK 25.0.5.1: with 4 KB buffers every time, and
with the default buffers in some runs. Linux did not show it. The fix is in the JDK's main branch
([openjdk/jdk#33297](https://github.com/openjdk/jdk/pull/33297)). At most one writer per connection, so at
most 64 such threads. Rejected: a platform reader instead, which also avoids it but keeps a thread per
connection either way; a platform writer on Windows only, a path that CI would never run; keeping both
virtual and leaving the watchdog to drop connections that were only slow.

**Behaviour.**

- **Accepting.** One virtual thread accepts. A semaphore allows 64 connections. Above that, the socket is
  accepted and closed at once, with `event=connection_refused reason=cap`. If `accept` fails while the
  listener is open, it logs, waits 100 ms and tries again. A socket that can't be set up gives its permit
  back, and accepting goes on. A connection whose threads can't be started ends with `reason=bug`.
- **Address.** The switch listens on `127.0.0.1` unless told otherwise (`--bind`), because there is no
  authentication. Default port 8583.
- **Program.** `switch [--bind 127.0.0.1] [--port 8583]`. Wrong arguments, or an address that can't be
  listened on, end it with exit code 2. It runs until Ctrl+C or a kill signal, which run a shutdown hook
  that closes the switch; the main thread only waits for that. The hook is registered before anything
  opens, and waits up to 5 s for a start that is still under way. The settings of the database and the card
  keys come from the environment (sections 22 and 23), so that no secret is on a command line. A start that
  fails for any reason ends with exit code 2 and one line that holds no secret.
- **Reading.** The reader reads a frame, decodes it and calls a `MessageHandler` with the connection's id. The
  handler runs on the reader thread and never blocks. It returns at once, either `Done` with an optional answer
  or `Later` with work for a thread of its own (section 27), and in both cases the effect on the fault count
  (add, reset, none).
- **Read timeouts.** The first byte of a frame may take 120 s (idle timeout); then the connection closes.
  The rest of the frame shares one 5 s deadline. Before **each** read the time left becomes the socket
  timeout:
  - round it **up** to whole milliseconds, so it is at least 1 ms;
  - if the time left is zero or negative, throw the timeout **without reading**.
- **Writing.** The outbound queue holds 64 frames. Adding never waits: if the queue is full, the peer isn't
  reading, and the connection closes with `event=outbound_full`. Two kinds of entries have room of their own and
  don't count towards the 64: wake-ups (below), and the answers of later work, which the permits of section 27
  limit. Those answers are committed in the journal, and one echo too many must not lose them. The writer
  waits on the queue for at most 1 s at a time. An empty wake-up entry makes it look at once: when a close
  begins, when the last message in hand is done during a close, and when the socket closes. At most one
  waits in the queue, besides that of the socket's end.
- **Sending from any thread.** `send` queues a message from any thread and never waits. It reports
  `NOT_SENT` if the connection was no longer open or the queue refused the frame, and `MAYBE_SENT` once the
  frame is in the queue. It looks at the state before it queues and never after, because by then the writer
  may have the frame. The answer of the message in hand does not go through `send`: it is still queued while
  the connection drains.
- **Write deadline.** Before each write the writer registers a task with the `write-watchdog`, one platform
  thread. If the write hasn't returned after 5 s, the task closes the socket and the write fails. The
  writer cancels the task when the write returns.
- **Orderly close** (after the 10th fault, when the peer ends its output, and at shutdown). Handle no new
  message, but finish those in hand and queue their answers. A count of the messages in hand tells the writer when
  the last answer is in the queue: the reader counts a message first and looks at the state second, the writer
  does the opposite. Then let the writer empty the queue; signal the end of output (`shutdownOutput`);
  discard what the peer still sends until it closes; then close. The socket closes when both the writer is
  done and the peer has closed, in either order. A bad frame during the drain is discarded like other
  input. All of it within one 5 s drain deadline, which the watchdog thread also keeps, after which the
  socket is closed anyway. So the watchdog holds at most two tasks for a connection.
- **Who is told.** The owner of a connection is told once when it has closed, and also when an orderly close
  begins. An issuer link needs the second: nothing that arrives is handled from then on. A third call says that
  the connection has closed **and** the last message in hand is done. The acquirer port gives the connection's
  permit back only then. Otherwise a peer that sends 64 requests and hangs up, again and again, could have any
  number of them worked on at the same time (found in the review of T09b).
- **Any other close** closes the socket at once. That makes both threads fail out of their socket calls.
  Cleaning up happens once: remove the connection from the registry. An answer of later work that was still
  in the queue, or in the middle of its write, gets a line `event=answer_dropped`, because the journal
  says that it was given.
- **Shutdown.** Stop accepting, close every connection in the orderly way at the same time, interrupt the work
  that is left at the drain deadline, then stop the watchdog. One deadline, the drain timeout and 1 s, covers
  the wait for the accept loop, for the connections' threads and for the work.
- `TCP_NODELAY` is on: frames are small and should not wait for each other.

**Failure modes.**

- **`setSoTimeout(0)` means wait for ever.** Converting the last 0.9 ms of a deadline to milliseconds by
  truncation gives 0, and the deadline becomes an endless read. Hence the rounding up, and the check
  before reading.
- **A lost last answer.** Closing a socket that still has unread input makes TCP send a reset, which drops
  what is still in the send buffer. The orderly close discards that input first.
- **A peer that stops sending but still reads** (half-close) gets the answers in hand, by an orderly close
  (section 27). An issuer that does so can't answer any more, so its link closes at once (section 24).
- **A leaked permit.** A connection that ends without releasing its permit lowers the cap for good. The
  release runs exactly once, whichever ends last, the socket or the work.
- **A watchdog that fires late,** after its write returned, would close a healthy connection. The writer
  cancels the task as soon as the write returns, and the task closes the socket only if that same write is
  still running.
- **Too little time to stop.** The close takes 7 s at most: 6 s for the threads and 1 s for the watchdog.
  A start still under way adds up to 5 s. It takes that long only if a peer doesn't close its end. Windows
  ends a program about 5 s after its console window is closed, so the last lines can then be missing;
  Ctrl+C has no such limit. No state depends on the close. A container needs a stop timeout above 12 s,
  and Docker's default is 10 s: `compose.yaml` gives 20 s (section 41). The links, the route listener and the pool add 2 s
  (section 27), so the timeout must be above 14 s.
- **No memory left in `accept`.** Only an `IOException` from `accept` is tried again. An
  `OutOfMemoryError` there ends the accept loop while the process goes on; the JVM prints its stack trace.
  In its container the JVM exits instead (section 41); on the host it goes on.
- **A slow handler** would stop the reader. So an authorization, which waits for an issuer, runs on a
  thread of its own (section 27).
- **The same stall elsewhere.** Any code that reads and writes one socket at once, such as the issuer links
  of milestone 2 or a simulator, needs one of the two on a platform thread.

**Tests.** `FrameReaderTest` (T04a) for the read deadline, with a time source it controls. `ConnectionTest`,
`AcquirerListenerTest`, `ShutdownTest`, `WriteWatchdogTest` (T04a). `ConnectionTest` checks that the writer
is not a virtual thread, because the stall itself shows only on Windows and only sometimes. For `send`
(T09a): whole frames from 8 threads; `NOT_SENT` when draining, closed or full; and a queue that closes the
connection in the middle of a send forces the race in which `NOT_SENT` would be wrong. `AcquirerListenerTest`
(T09b): a connection that ends with work in hand keeps its place until the work ends. `SwitchMainTest` runs
the program for what needs no database, `SwitchProgramTest` (T09b) with a real one.

**Open questions.** Whether the writer can be virtual again on a newer JDK.

## 16. Echo and the milestone 1 demo

**Decision.** The switch answers an `0800` with field 70 = `301` by an `0810` with field 39 = `00`. The
command `acquirer-sim echo` sends echoes and checks the answers.

**Why.** An echo tests the whole path (framing, bitmaps, encoding, matching) without a card or a database.
From milestone 4 the switch uses the same message to notice that an issuer is down. Rejected: a test-only
"ping" outside ISO 8583, which would prove nothing about the message code.

**Behaviour.**

- The `0810` echoes fields 7, 11 and 70.
- `acquirer-sim echo [--host 127.0.0.1] [--port 8583] [--count 1] [--timeout-ms 5000]`
- Echoes go one at a time: send, wait for the match, send the next. A timeout, a bad frame or a closed
  connection ends the run. An answer with a code other than `00` does not.
- `--count` is 1 to 1,000,000 and `--timeout-ms` 1 to 86,400,000 (one day).
- STANs count from `000001`, and `999999` is followed by `000001`. Field 7 comes from a UTC `Clock`.
- An answer matches when it is an `0810` with the same fields 7, 11 and 70. Anything else is reported as
  `unmatched`, and the client keeps waiting until the timeout.
- The connect timeout is 3 s.

```
connected 127.0.0.1:8583
sent 0800 stan=000001 f7=1223093817 f70=301
recv 0810 stan=000001 rc=00 matched (3 ms)
echo ok: 1/1 matched
```

The other lines are `recv ... unmatched` (with the STAN and code, if there are any), `timeout stan=... after
... ms`, `connection closed stan=...`, `bad frame stan=...`, and as the last line `echo failed: 0/1 matched`,
with `, 0/1 approved` added when an echo was matched but not approved.

| Exit code | Meaning                                                                        |
| --------- | ------------------------------------------------------------------------------ |
| 0         | Every echo was matched with code `00`                                          |
| 1         | An echo timed out, was not matched, got another code, or the connection closed |
| 2         | Could not connect, or the arguments are wrong                                  |

**Failure modes.** The client has no write watchdog. It stops at the first echo without an answer, so it
has at most one 41-byte frame outstanding, which always fits in the socket's send buffer, and its write
can't block. The load mode sends without waiting and
watches its writes (section 38).

**Tests.** `EchoEndToEndTest`, `StanCounterTest`, and the echo cases in `AcquirerHandlerTest` (T04b). The
end-to-end test runs the real switch, so `acquirer-sim` depends on `switch` in its tests only.

**Open questions.** None.

## 17. Card numbers: masking and test cards

**Decision.** A card number is held in a `Pan` type that prints itself masked. Test cards come from a
generator that only makes numbers with a BIN starting with `99` and a valid Luhn digit.

**Why.** If the type masks itself, forgetting to mask is harmless. If a generator is the only source of
card numbers, a real one can't slip into the repository. Rejected: masking at each log call, which works
until someone forgets; a list of published test numbers, which look like real cards to every scanner.

**Behaviour.**

- `Pan` holds 12 to 19 digits. `masked()` gives the first 6 digits, one `*` for each hidden digit, and the
  last 4. `toString()` returns the masked form. `digits()` returns the full number, for encoding and,
  later, encryption only.
- An exception from `Pan` reports the length, never the value.
- `IsoMessage.toString()` masks field 2. A violation on field 2 reports its length only.
- `IsoMessage` holds the number only as a `Pan`: `get(Field.PAN)` is refused, and `pan()` reads it.
- `TestCards.generate(bin, length, random)` needs a BIN of 6 to 8 digits starting with `99` and a length of
  12 to 19. It fills the middle with random digits and adds the Luhn check digit. Anything else throws
  `IllegalArgumentException`. The usual length is 16. It returns a `Pan`.
- `Luhn.checkDigit(digits)` and `Luhn.isValid(digits)`.

**Failure modes.**

- A sender can put a card number where it doesn't belong. `toString()` also masks a run of 12 or more
  digits in field 42. It prints fields 4 and 37 as they are, because a real amount or retrieval reference
  can be 12 digits. That is one reason events name single fields and never dump a message.
- Masking a 12-digit number hides only 2 digits. That is acceptable for generated cards and would not be
  for real ones.
- A record prints its components by default, so `Pan` must override `toString()`, and any type holding the
  number as a plain `String` would leak it. Only `Pan` and the encoded bytes may hold it.

**Tests.** `PanTest`, `TestCardsTest`, `LuhnTest` (T03). They check properties of generated cards (changing
any one digit breaks the Luhn check); no card number is typed in.

**Open questions.** None. Encryption at rest and the matching hash: section 22.

## 18. Modules and public types

**Decision.** `iso` is a library that needs only the JDK. The three programs depend on it and not on each
other. The base package is `cardswitch`.

**Why.** Framing is part of the wire format and all three programs need it, so it lives in `iso`. `switch`
is a Java keyword and can't be a package name, so that module uses `cardswitch.server`. Rejected: a
separate module for framing, which would hold a few small classes; Java module descriptors
(`module-info.java`), because package-private classes hide enough.

**Behaviour.**

| Module         | Package                | Public types in milestone 1                                                                                                     |
| -------------- | ---------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| `iso`          | `cardswitch.iso`       | `Mti`, `Field`, `ResponseCode`, `IsoMessage` and its builder, `IsoCodec`, `DecodeResult`, `Violation`, `StructuralFault`, `Pan` |
| `iso`          | `cardswitch.iso.frame` | `FrameReader`, `FrameWriter`, `FrameLimits`, `FrameException` and its subtypes                                                  |
| `iso`          | `cardswitch.iso.card`  | `Luhn`, `TestCards`                                                                                                             |
| `switch`       | `cardswitch.server`    | `SwitchMain`, `SwitchConfig`, `AcquirerListener`, `MessageHandler`, `AcquirerHandler`, `SwitchLogManager`                       |
| `acquirer-sim` | `cardswitch.acquirer`  | `AcquirerSimMain`                                                                                                               |
| `issuer-sim`   | `cardswitch.issuer`    | `IssuerSimMain`: a stub until T08 (section 29)                                                                                  |

Added in milestone 2. A type is public only if another package needs it:

| Module         | Package                     | Main types                                                                                                                                                          | Task |
| -------------- | --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---- |
| `switch`       | `cardswitch.server.journal` | `Database`, `DatabaseConfig`, `DatabaseException`, `Journal`, `JournalState`, `Authorization`, `IdempotencyKey`, `InsertResult`, `ChangeResult`, `TransmissionTime` | T07  |
| `switch`       | `cardswitch.server.card`    | `PanVault`, `PanKeys`, `ProtectedPan`, `UnreadablePanException`                                                                                                     | T07  |
| `iso`          | `cardswitch.iso.card`       | `TestCards.deck`                                                                                                                                                    | T08  |
| `issuer-sim`   | `cardswitch.issuer`         | `IssuerSimMain`, `IssuerSim`, `IssuerSimConfig`, `IssuerRules`, `Decision`                                                                                          | T08  |
| `switch`       | `cardswitch.server`         | `ConnectionLimits`, `IssuerLink`, `IssuerLinks`, `IssuerLinkConfig`, `IssuerAddress`, `IssuerHandler`, `MessageChecks`, `InFlight`, `IssuerReply`                   | T09a |
| `switch`       | `cardswitch.server`         | `AuthorizationHandler`, `SwitchServer` (starts and stops all parts in order), `SwitchStartException`                                                                | T09b |
| `switch`       | `cardswitch.server.routing` | `RouteTable`, `RouteListener`                                                                                                                                       | T09b |
| `acquirer-sim` | `cardswitch.acquirer`       | `AuthorizationClient`, `SwitchClient` (what both commands share); neither is public                                                                                 | T10  |

Added in milestone 3:

| Module       | Package                     | Main types                                                        | Task |
| ------------ | --------------------------- | ----------------------------------------------------------------- | ---- |
| `switch`     | `cardswitch.server.journal` | `SafStore`, `ClaimResult`, `Advice`, `ReversalReason`             | T13  |
| `switch`     | `cardswitch.server`         | `SafWorker`, `SafWorkers`; neither is public                      | T13  |
| `switch`     | `cardswitch.server.journal` | `StoredAuthorization`, `FindResult`                               | T14  |
| `switch`     | `cardswitch.server.card`    | `PanHash`                                                         | T14  |
| `switch`     | `cardswitch.server`         | `RequestsInHand`; not public                                      | T14  |
| `issuer-sim` | `cardswitch.issuer`         | `RequestKey`                                                      | T13  |
| `switch`     | `cardswitch.server.journal` | `Reversal`, `ReversalResult`, `FindReversalResult`, `SweepResult` | T15  |
| `switch`     | `cardswitch.server`         | `ReversalHandler`, `JournalSweep`; neither is public              | T15  |

Added in milestone 5:

| Module         | Package               | Main types                                                                             | Task |
| -------------- | --------------------- | -------------------------------------------------------------------------------------- | ---- |
| `acquirer-sim` | `cardswitch.acquirer` | `LoadClient`, `LoadConnection`, `LoadPlan`, `LoadTally`, `Ticker`; none of them public | T24  |

And for the metrics:

| Module   | Package                     | Types                                                                                        | Task |
| -------- | --------------------------- | -------------------------------------------------------------------------------------------- | ---- |
| `switch` | `cardswitch.server.journal` | `IssuerQueue`, public                                                                        | T25  |
| `switch` | `cardswitch.server`         | `SwitchMetrics`, `MetricsServer`, `MetricsConfig`, `AdviceQueueMonitor`; none of them public | T25  |

`SwitchServer` and `AuthorizationHandler` are package-private: only `SwitchMain` and tests beside them use them. A test
in another module starts the switch through `SwitchUnderTest`, a public test fixture in the same package.

The link classes stay in `cardswitch.server` because they use `Connection`, which is package-private. Of
them only `ConnectionLimits` is public, as a part of `SwitchConfig`.

- `Bitmap`, the field formats and `PresenceRules` are package-private in `cardswitch.iso`.
- Types in the program modules are public only where a test or `main` in another package needs them.
- `IsoMessage` can't be changed once built. Its builder checks each field's format and refuses a field set
  twice. It does **not** check presence, because `Invalid` carries incomplete messages. `IsoCodec.encode`
  does, and throws if a message breaks section 13: sending one is a bug in our code, not bad input.
- `iso` also has test fixtures, used by the tests of other modules: `SampleMessages`, one valid message per
  MTI, and `Wire`, which builds bytes that the encoder refuses to.
- The one use of a program module by another is in tests: `acquirer-sim` uses `switch` (section 16), and from
  T10 `issuer-sim` and the test fixtures of `switch` too. Tests of `switch` use a scripted issuer of their own, not `issuer-sim`.

**Failure modes.** A simulator that shares the switch's message code also shares its mistakes, so two of
our programs agreeing proves little. The golden frame in section 12 is the independent check.

**Tests.** The build fails if a module uses another it doesn't declare.

**Open questions.** None.

## 19. Limits and timeouts

**Decision.** Everything that can grow or wait has a limit, listed here with what happens when it is hit.

**Why.** One table makes a missing limit visible. Rejected: leaving each value to the class that uses it,
which hides how they fit together.

**Behaviour.**

| Limit                                    | Value       | When it is hit                                           | Section |
| ---------------------------------------- | ----------- | -------------------------------------------------------- | ------- |
| Message length                           | 12 to 512 B | Close                                                    | 11      |
| Idle time before a frame                 | 120 s       | Close                                                    | 15      |
| Whole frame, from its first byte         | 5 s         | Close                                                    | 11, 15  |
| One write                                | 5 s         | The watchdog closes the socket                           | 15      |
| Outbound queue per connection            | 64 frames   | Close                                                    | 15      |
| Writer's wait on the queue               | 1 s         | Check whether the connection is closing, then wait again | 15      |
| Writer threads on the acquirer port      | 1 each      | Capped with the connections                              | 15      |
| Connections on the acquirer port         | 64          | Accept, then close at once                               | 15      |
| Pause after a failed `accept`            | 100 ms      | Try again                                                | 15      |
| Faulty messages in a row                 | 10          | Send the last answer, then close                         | 14      |
| Drain at an orderly close or at shutdown | 5 s         | Close the socket anyway                                  | 15      |
| Shutdown's wait beyond the drain         | 1 s         | Log `event=bug`, close what is left                      | 15      |
| Wait for the watchdog to stop            | 1 s         | Log `event=bug` and go on                                | 15      |
| Shutdown's wait for a start under way    | 5 s         | Log `event=bug` and exit                                 | 15      |
| `acquirer-sim`: connect                  | 3 s         | Exit code 2                                              | 16, 29  |
| `echo`: wait for an answer               | 5 s         | Exit code 1                                              | 16      |
| `echo`, `authorize`: requests in one run | 1,000,000   | Exit code 2                                              | 16, 29  |

Added in milestone 2:

| Limit                                          | Value               | When it is hit                                          | Section |
| ---------------------------------------------- | ------------------- | ------------------------------------------------------- | ------- |
| Messages in hand per connection (`maxInHand`)  | 64                  | The reader stops reading until one is done              | 27      |
| Their answers in the outbound queue            | The same 64         | Can't be hit: each has a permit until the writer has it | 15, 27  |
| Wait for one of those 64 (`inHandWait`)        | 1 s, 30 s in all    | Look whether the connection closes; after 30 s close it | 27      |
| Requests in flight per issuer                  | 256                 | `91` at once                                            | 25      |
| Wait for an issuer's answer (`answerTimeout`)  | 10 s                | `68` to the acquirer, and an advice (section 30)        | 21, 25  |
| Connect to an issuer                           | 3 s                 | Try again after the pause                               | 24      |
| Pause between connects                         | 1 to 8 s            | Try again; the table of milestone 4 has the steps       | 24, 35  |
| Issuer link: nothing heard, before an echo     | 10 s                | Send an echo; the table of milestone 4 has the rest     | 24, 35  |
| Issuer link: outbound queue                    | 320 frames          | `NOT_SENT`, and the link closes                         | 24      |
| Issuer link: idle, frame, write, faults, drain | As above            | As above                                                | 24      |
| Database connections                           | 30, and 1 to listen | Wait 1 s                                                | 23      |
| Wait for a database connection                 | 1 s                 | Send nothing                                            | 23      |
| Statement; lock wait                           | 2 s; 1 s            | Rolled back; send nothing                               | 23      |
| Database socket read; connect                  | 5 s; 3 s            | Connection closed; send nothing                         | 23      |
| Migration socket read                          | 60 s                | Exit code 2                                             | 23      |
| Age of a database connection                   | 30 min              | Replaced                                                | 23      |
| Issuers (rows of the table)                    | 64                  | Exit code 2                                             | 24      |
| Age of the route table                         | 30 s                | Read again                                              | 26      |
| Route listener: pause after a failure          | 1 s                 | Try again                                               | 26      |
| Route listener's wait for a notification       | 1 s                 | Look whether to stop, then wait again                   | 26      |
| Links: wait for their threads to end           | 1 s, within the 2 s | Log `event=bug` and go on                               | 24      |
| Stopping all other parts (metrics to the pool) | 2 s in all          | Log it and go on; the same after a failed start         | 27      |
| Route listener: wait for its thread to end     | 1 s, within the 2 s | Log `event=bug` and go on                               | 26      |
| `issuer-sim`: connections; waiting answers     | 8; 1,024 each       | Close the connection                                    | 29      |
| `issuer-sim`: pause after a failed `accept`    | 100 ms              | Try again                                               | 29      |
| `issuer-sim`: close; a start under way         | 2 s; 5 s            | Log `event=bug` and exit                                | 29      |
| `authorize`: wait for an answer                | 20 s                | Exit code 1                                             | 29      |

Added in milestone 3:

| Limit                                                     | Value                           | When it is hit                                      | Section |
| --------------------------------------------------------- | ------------------------------- | --------------------------------------------------- | ------- |
| Places in flight for the SAF worker                       | 1 per issuer, beside the 256    | Can't be hit: the worker is the only user           | 31      |
| SAF workers                                               | 1 thread per issuer             | One advice at a time; the others wait in the table  | 31      |
| SAF worker: pause when the link is down or nothing is due | 1 s                             | Look again                                          | 31      |
| Wait for an `0430`                                        | 10 s, as for an `0110`          | Again when the next attempt is due                  | 31      |
| Shortest time between two attempts (the lease of a claim) | 30 s                            | Send again as `0421`; the pause grows (milestone 4) | 31, 36  |
| SAF workers: wait for their threads to end                | 500 ms in all, within the 2 s   | Log `event=bug` and go on                           | 31      |
| Earliest advice after an `0100` without an answer         | 10 s after its field 7          | Stays in the table                                  | 31      |
| Advices waiting (rows of `saf`)                           | No cap                          | Section 31 says why                                 | 31      |
| Working on an `0400`                                      | 5 rounds; none starts after 5 s | Send nothing, `event=reversal_given_up`             | 32      |
| A copy's wait for the first (`COPY_WAIT`)                 | 25 s                            | `event=copy_gave_up`, send nothing                  | 33      |
| Requests in hand (map)                                    | 64 × 64, by the permits         | Can't be hit                                        | 33      |
| Sweep: pause; age of a row; rows in one statement         | 10 s; 60 s; 100                 | The next run; left alone; run again at once         | 34      |
| Sweep: wait for its thread to end                         | 500 ms, within the 2 s          | Log `event=sweep_still_running` and go on           | 34      |
| `issuer-sim`: requests and reversals remembered           | 100,000                         | Forget the oldest                                   | 29      |

Added in milestone 4:

| Limit                                               | Value                                    | When it is hit                               | Section |
| --------------------------------------------------- | ---------------------------------------- | -------------------------------------------- | ------- |
| Issuer link: nothing heard, before an echo          | 10 s; at once on a new connection        | Send an echo                                 | 35      |
| Wait for something to be heard after an echo        | 5 s                                      | Counts as missed; send the next              | 35      |
| Echoes missed in a row                              | 3                                        | Close the link; the issuer is down           | 35      |
| Echoes that can still be answered                   | The last 3                               | The oldest is forgotten                      | 35      |
| Pause between connects                              | 1, 2, 4, then 8 s, up to 25% more        | Try again                                    | 35      |
| Time up after which these pauses start again        | 30 s                                     | The next pause is 1 s                        | 35      |
| Pause between two attempts of an advice             | 30 s, doubling to 30 min, up to 25% more | Send again as `0421`                         | 36      |
| Refusals of an advice                               | 10                                       | `DEAD_LETTER`                                | 36      |
| Attempts without an answer                          | No cap                                   | Section 36 says why                          | 36      |
| `requeue`: connect, statement, lock, socket         | As for the switch (section 23)           | Exit code 2                                  | 37      |
| `issuer-sim`: opening the port again after `refuse` | 5 s                                      | `event=listen_failed`, the port stays closed | 29      |
| `issuer-sim`: a line on standard input              | 64 characters                            | The whole line is an unknown command         | 29      |
| `issuer-sim`: pause between tries to open that port | 100 ms                                   | Try again                                    | 29      |
| `issuer-sim`: threads and answers at an outage      | 2 s                                      | Log it and go on                             | 29      |
| `issuer-sim`: a change waits for the one before     | 17 s                                     | The change fails; `close` logs `event=bug`   | 29      |
| `issuer-sim`: an answer waits for its lock          | 10 s                                     | Log `event=bug`, close the connection        | 29      |
| `issuer-sim`: decisions kept for tests              | 10,000                                   | Forget the oldest                            | 29      |
| The id given to `requeue`                           | 11 digits                                | Exit code 2                                  | 37      |

Added in milestone 5:

| Limit                                         | Value                               | When it is hit                  | Section |
| --------------------------------------------- | ----------------------------------- | ------------------------------- | ------- |
| `load`: connections; requests a second        | 64; 100,000                         | Exit code 2                     | 38      |
| `load`: measured seconds; warm-up seconds     | 3,600 each                          | Exit code 2                     | 38      |
| `load`: requests of a connection that wait    | 1,000                               | The sender waits                | 38      |
| `load`: wait for an answer (`--timeout-ms`)   | 20 s                                | Counted as `timeout`            | 38      |
| `load`: last send                             | Planned end and the answer timeout  | The rest is `not-sent`          | 38      |
| `load`: one write                             | 30 s                                | Close the connection            | 38      |
| `load`: wait for a message                    | 1 day                               | The connection counts as broken | 38      |
| `load`: whole run, against a fault of its own | Last send, answer timeout and write | Cut it off and report           | 38      |
| `load`: wait for its threads to end           | 5 s each                            | Go on to the report             | 38      |

Three of these depend on others. 10 s and three times 5 s are 25 s, well below the 120 s of an idle connection. The shortest pause of an
advice is the lease of the table above, and the random part never shortens it. The first pause between connects is the second that
section 31 needs between two connections.

Two of the limits of milestone 3 depend on others. The lease of 30 s must be longer than an attempt with its commits, or an advice
could be on its way twice. That is 16 s, 22 s if the database is slow, and 28 s if there is a lost race to write down too. The 25 s of a copy lie between the 22 s that the first
can take and the 30 s after which a connection without a free permit closes. Only a first that also loses a race for its row can
take longer than 25 s (section 33). The last round of an `0400` starts before its 5 s are over and has four database calls at
most, of 6 s each with the wait for a connection. That makes 29 s, below the 30 s too.

They fit together like this: an acquirer's client waits 20 s, longer than the 16 s a handler can normally take,
which is longer than the 10 s an issuer gets. If the replies of the database are slow on their way, the socket
read of 5 s counts and not the 2 s of a statement. A handler can then take about 22 s, and its answer may come
after the client has gone. That is still below the 30 s after which a connection without a free permit closes. All acquirer connections together have at most 64 × 64 messages in
hand, because a connection keeps its place until its work has ended.

`switch settle` (section 48) works on the whole journal, so it has limits of its own:

| Limit                                  | Value         | When it is hit                   | Section |
| -------------------------------------- | ------------- | -------------------------------- | ------- |
| `settle`: statement                    | 5 min         | Nothing is settled, exit code 2  | 48      |
| `settle`: lock, socket                 | 5 min; 310 s  | Exit code 2                      | 48      |
| `settle`: idle while the file is written | 60 s        | The server ends the session, exit code 2 | 48 |
| `settle`: rows the driver holds        | 1,000         | It asks for the next             | 48      |

The metrics endpoint, added in milestone 5, has its own limits in section 39.

The values are fields of `FrameLimits`, `ConnectionLimits`, `SwitchConfig`, `IssuerLinkConfig`,
`DatabaseConfig`, `RouteListener.Timing`, `JournalSweep.Limits` and `IssuerSimConfig`, with these defaults, so tests can use small ones.
The waits for something to stop, a copy's wait, the rounds and time of an `0400`, the 64 issuers and the limits of `acquirer-sim` are constants or option
limits.
The configs refuse a time below 1 ms, which would become a socket timeout of 0, or above 1 day, and a
count of 0. `IssuerSimConfig` differs: its delays and its wait for a taken port are 0 to 10 minutes, and its idle
limit has no longest value. `IssuerLinkConfig` also refuses a queue without room for the requests in flight, one advice and three echoes, a
lease that is not longer than the wait for an answer, a longest pause between connects below the first, and an idle limit that
is not longer than the silence before an echo and the three waits after it. It refuses a longest pause of an advice below the lease too.
Only the two addresses and ports, of the acquirers and of the metrics, can be set on the switch's command line.

`accept` is the one call without a timeout: it waits until a connection comes or shutdown closes the
listener. The lookup of an issuer's host name has only the system's limit (section 24). The number of routes has no
limit: the operator writes them, a row costs a few dozen bytes, and a read that takes over 2 s is cancelled.

**Failure modes.** The idle timeout must be longer than the time between a peer's echoes, or a healthy
quiet link closes. The switch sends echoes on its issuer links. On the acquirer port no peer does yet.

**Tests.** Each limit is tested where its section says.

**Open questions.** All values but the pool size (section 23) are first estimates. Two to look at: whether the
answer step should wait longer for a database connection than the first step, since losing an answer costs
more than losing a request; and whether 64 messages in hand hold back a busy acquirer link. The first matters most when
several full issuer links break at once: every waiting request then wants a connection in the same second. One that gets
none sends nothing and stays `FORWARDED` until the sweep of section 34. The pool of 30 (T29) was measured with one issuer, so
this case is still open.

## 20. Journal schema

**Decision.** Four tables, two more since milestone 3 and two for the settlement file (section 48). `issuer` and `route` say where a card goes. `journal` has one row per `0100`, with
its present state. `journal_event` has one row per change and is only ever added to.

**Why.** The present state must be one row, because a compare-and-set needs one row to compare. The history
must be separate, because the console shows it and a review needs it. Rejected: events only, with the state
worked out from them, which makes "change it only if it is still X" a lock or a scan; one JSON column for the
message, which no constraint can check.

**Behaviour.** Migrations are in `switch/src/main/resources/db/migration`:

| File                                | Holds                                                        | Task |
| ----------------------------------- | ------------------------------------------------------------ | ---- |
| `V1__create_issuers_and_routes.sql` | `issuer`, `route`                                            | T07  |
| `V2__create_journal.sql`            | `journal`, `journal_event`, the sequence                     | T07  |
| `V3__notify_route_changes.sql`      | The trigger that sends `NOTIFY`                              | T09b |
| `V4__reversal_advice.sql`           | The states of section 30, `saf` and its index (section 31)   | T13  |
| `V5__acquirer_reversals.sql`        | `reversal` (section 32), the index of the sweep (section 34) | T15  |
| `V6__dead_letters.sql`              | `DEAD_LETTER` and `refusals` in `saf` (section 36)           | T21  |
| `V7__index_open_advices.sql`        | The index `saf_open`, for the metrics (section 39)           | T25  |
| `V8__index_console_searches.sql`    | Eight indexes for the searches of the console (section 47)   | T37a |
| `V9__settlement.sql`                | `settlement`, `settlement_item` (section 48)                 | T44  |

`issuer`: `id` (text key, 1 to 20 of `A-Z`, `0-9` and `_`), `host`, `port`.

`route`: `id`, `bin_low` and `bin_high` (integers of exactly 8 digits, both ends included), `issuer_id`. An
exclusion constraint on the range makes two overlapping routes impossible, so a card never has two issuers.

`journal`:

| Column                                  | Type          | Notes                                                                 |
| --------------------------------------- | ------------- | --------------------------------------------------------------------- |
| `id`                                    | `bigint`      | Identity. Ids are made in the database, so `uuidv7()` has no use here |
| `acquirer_id`                           | `text`        | Field 32, filled with zeros on the left to 11 digits                  |
| `stan`                                  | `text`        | Field 11 of the acquirer's message                                    |
| `transmitted_at`                        | `timestamptz` | Field 7 with its year (section 28)                                    |
| `state`                                 | `text`        | One of the states of section 21, by `CHECK`                           |
| `pan_masked`                            | `text`        | First 6, stars, last 4. A `CHECK` refuses anything without the stars  |
| `pan_ciphertext`, `pan_hash`            | `bytea`       | Section 22                                                            |
| `pan_key_version`                       | `smallint`    | Which key pair made those two                                         |
| `processing_code`, `amount`, `currency` | text, bigint  | Fields 3, 4 and 49. The amount is in minor units                      |
| `local_time`, `local_date`              | `text`        | Fields 12 and 13 as sent: the terminal's zone is not known            |
| `rrn`, `terminal_id`, `merchant_id`     | `text`        | Fields 37, 41 and 42, padding included                                |
| `issuer_id`                             | `text`        | Foreign key. Null if the card has no route or fails the Luhn check    |
| `issuer_stan`, `issuer_transmitted_at`  | text, instant | Fields 11 and 7 of the switch's own `0100`; null if never `FORWARDED` |
| `response_code`, `auth_code`            | `text`        | Fields 39 and 38 of the answer                                        |
| `received_at`, `updated_at`             | `timestamptz` | From the injected `Clock`                                             |

`journal_event`: `id`, `journal_id` (foreign key), `at`, `event`, `from_state`, `to_state`, `detail`. The two
states are null for an event that changed nothing. They have no `CHECK` of their own: they are copied from
`journal.state`, which has one, and a new state then means replacing one constraint and not three. The journal writes `received` for a new row, `state_changed` and
`lost_race`, and `reversed_before_request` for a new row that an `0400` made; the SAF worker adds `advice_refused` and
`dead_letter`, and the command of section 37 `requeued`. A
`state_changed` to `TIMED_OUT`, `REVERSING` or `REVERSED` has its reason in `detail`,
which has at most 200 characters.

- **Idempotency key:** the unique index `journal_idempotency_key` on `(acquirer_id, stan, transmitted_at)`.
  `transmitted_at` holds both the transmission date and time and the inferred year of `CLAUDE.md` rule 3.
- **The acquirer ID is stored in one form.** Field 90 of a later reversal fills it with zeros to 11 digits, so
  the journal does the same. The switch also sends that form to issuers. The answer to the acquirer echoes
  the field as the acquirer sent it.
- **The switch's own STANs** come from the sequence `issuer_stan_seq`, 1 to 999999 and round again, shared by
  all issuers. It survives a restart. A second unique index covers `(issuer_id, issuer_stan,
issuer_transmitted_at)`.
- `CHECK`s tie the state to the columns: every state but `REFUSED` needs the three issuer columns;
  `APPROVED` and `REVERSING` need `00` and an authorization code; `DECLINED` and `REFUSED` need another code;
  `TIMED_OUT` needs `68` and no authorization code; `REVERSED` needs what one of the two before it had. A `CHECK` passes when
  its result is null, so these name null themselves.
- More `CHECK`s hold each column to the length or digits of its field, and the two card columns to the lengths of
  section 22. Every constraint has a name, so that an error says which rule was broken.
- An issuer that has journal rows can't be deleted, because of the foreign key.

**Milestone 3** adds two tables, `saf` (section 31) and `reversal`
(section 32). An `0420` can be built from a journal row alone: the card number is stored encrypted, and field 90 takes its
STAN and field 7 from the two issuer columns. A row that went from `FORWARDED` to `REFUSED` keeps those two
columns although nothing was sent. So the state says whether there is something to reverse, never the columns.

**Failure modes.**

- **A card number in the wrong field.** Fields 37 and 42 are free text long enough to hold one, and are stored
  as sent. An `0100` that repeats its own card number in either is answered `30` and not stored. A different
  card number there can't be told from a numeric merchant ID.
- **The table grows without end.** Nothing deletes rows yet. That is fine for a demo and named here.
- **A database error text quotes the row.** The switch logs the SQLState and exception class, never the text,
  and `logServerErrorDetail` is off.

**Tests.** `MigrationTest` (T07): from an empty database; every constraint refuses a bad row, and the same row goes
in once that constraint is dropped. The test reads the constraints from the database, so a new one without a case
fails it. `CardDataLeakTest` (T10) reads every column of every table.

**Open questions.** Deleting or partitioning old rows: not planned.

## 21. States of an authorization

**Decision.** Four states in milestone 2; section 30 adds three (T13). A row is inserted in its first state, once the
route is known. Every later change is a compare-and-set, and every step is one SQL statement that commits by itself.

**Why.** Whether a request may have reached an issuer is the one thing that decides between `91` and `68`, so
that is what the first state records. Rejected: a `RECEIVED` state before routing. It costs a second commit for
each request and adds nothing: routing is a look-up in memory, and if the switch dies before the insert there
is no row, so a copy is handled as new, which is right. Also rejected: a transaction of two statements for
each step, which takes more round trips and can fail between the statement and the commit.

**Behaviour.**

| State       | Means                                                                  | Final |
| ----------- | ---------------------------------------------------------------------- | ----- |
| `REFUSED`   | The switch answered by itself. The issuer never got the request        | Yes   |
| `FORWARDED` | The request may have reached the issuer. Committed **before** the send | No    |
| `APPROVED`  | The issuer answered `00`                                               | Yes\* |
| `DECLINED`  | The issuer answered another code                                       | Yes   |

\* Unless the acquirer reverses it (sections 30 and 32).

| From        | To          | When                                                         | Sent after the commit         |
| ----------- | ----------- | ------------------------------------------------------------ | ----------------------------- |
| (new row)   | `REFUSED`   | Luhn check fails                                             | `0110` with `14`              |
| (new row)   | `REFUSED`   | No route, link down, or no free place in flight              | `0110` with `91`              |
| (new row)   | `FORWARDED` | Route found, link up, place in flight taken                  | `0100` to the issuer          |
| `FORWARDED` | `REFUSED`   | The link **certainly** did not take the message (section 24) | `0110` with `91`              |
| `FORWARDED` | `REFUSED`   | The switch's STAN is still in use, so not sent (section 25)  | `0110` with `96`              |
| `FORWARDED` | `APPROVED`  | A matching `0110` with `00`                                  | `0110` with `00` and field 38 |
| `FORWARDED` | `DECLINED`  | A matching `0110` with another code, but not `68` or `94`    | `0110` with that code         |

The changes of section 30 join these. No other is allowed. The `UPDATE` names the state it expects, and writes the event row in the same
statement:

```sql
WITH changed AS (
  UPDATE journal SET state = ?, response_code = ?, auth_code = ?, updated_at = ?
  WHERE id = ? AND state = ?
  RETURNING id, old.state AS from_state, new.state AS to_state)
INSERT INTO journal_event (journal_id, at, event, from_state, to_state)
SELECT id, ?, 'state_changed', from_state, to_state FROM changed
```

The count it returns is 1 or 0. The first insert has the same shape, with `ON CONFLICT DO NOTHING` on the
idempotency key; no row back means a duplicate. PostgreSQL 18 checks the foreign key of the event at the end of the
statement, so it accepts a row that the same statement added (tried in T07). A duplicate uses up a trace number,
which is harmless.

`Journal` returns sealed types: `Inserted`, `Duplicate` or `Failed`; `Changed`, `LostRace` or `Failed`. Only
`Inserted` and `Changed` allow a message to go out. Asking for a change that is not in the table throws: that is a
bug of ours, not a race.

| Result of a step                  | What the switch does                                                                                    |
| --------------------------------- | ------------------------------------------------------------------------------------------------------- |
| Committed, one row                | Sends the message of the table above                                                                    |
| Insert found a duplicate          | Answers from the row (section 33), `event=duplicate_request`. Never forwarded                           |
| Update changed no row             | Sends nothing, `event=lost_race`, and adds an event row. A late copy (33) and an `0400` (32) look again |
| Any exception, a timeout included | Sends nothing, `event=journal_failed`. The commit failed or its outcome is unknown                      |

A failure to get a database connection is certain, not unknown, but the switch still sends nothing. If it
answered `96`, a copy sent a moment earlier could still be journaled and approved, and the acquirer would have
been told that it failed. For the same reason every answer to a valid `0100` is journaled, `14` and `91` too.

**No usable answer from the issuer.** The wait ends after 10 s, or at once if the link is lost. The switch does not say
`91`, because the issuer may have approved. It says `68` and queues the reversal that `68` promises (section 30). A late
`0110` matches nothing and is dropped.

**Failure modes.**

- **A row says `FORWARDED` but nothing was sent:** the commit worked and its confirmation was lost, or the
  switch died in between. The mistake is on the safe side: the sweep reverses something that never happened.
- **The issuer approved and the update failed.** The row stays `FORWARDED` and nobody is told. A copy
  (section 33), an `0400` (section 32) or the sweep (section 34) finishes it, whichever comes first.
- **The issuer approved and only the confirmation of the update was lost** (an interrupt, a broken connection, 5 s
  of silence). The server may commit after the switch has given up, so the row can say `APPROVED` or `DECLINED`
  although nobody was told. Looking for `FORWARDED` rows does not find it. The log has `event=journal_failed` with
  the row's id. A copy of the request is answered from the journal (section 33), and the acquirer's `0400` reverses it
  (section 32).
- **`synchronous_commit` turned off** would let a crash lose a commit that a message already reflects, and a copy
  would then be forwarded again. Each session of the pool asks for `on` itself, which wins over the settings of the
  server, the database and the user. Rejected: a check at the start, because the setting can change afterwards.

**Tests.** `JournalTest` (T07): every allowed change; every other pair of states changes no row; two threads
race for one change and one wins; two threads insert one key and one row exists. Both races are forced: a third
session holds the lock until both threads wait for it. An interrupted change gives `Failed` although the server
commits it later. `AuthorizationHandlerTest`
(T09b): each row of the three tables above, and "nothing is sent" for each failure.

**Open questions.** None.

## 22. Card numbers at rest

**Decision.** AES-256-GCM for the number, HMAC-SHA-256 for matching, two separate keys from the environment.

**Why.** The switch needs the full number back to build an `0420`, so a hash alone is not enough. It needs to
find rows with the same card, so encryption alone is not enough either: a random nonce gives another
ciphertext each time. Rejected: a plain SHA-256, which anyone can undo by trying every card number under a
known BIN; encryption inside PostgreSQL, which sends the key and the number to the server; one key for both
jobs.

**Behaviour.**

| Variable             | Holds                                             |
| -------------------- | ------------------------------------------------- |
| `PAN_ENCRYPTION_KEY` | 32 random bytes in Base64                         |
| `PAN_HMAC_KEY`       | 32 random bytes in Base64, not equal to the first |
| `PAN_KEY_VERSION`    | 1 to 32767; names this **pair** of keys           |

- `PanVault` does all of it: `protect(pan, context)` gives the masked form, ciphertext, hash and version, and
  `reveal` gives the `Pan` back.
- **Layout of `pan_ciphertext`:** 12-byte nonce, then the encrypted digits, then the 16-byte tag.
- **Nonce:** 12 bytes from `SecureRandom` for each encryption. NIST SP 800-38D (section 8.3) allows 2^32
  encryptions with one key that way, far more than this project makes.
- **Bound to its row.** The additional authenticated data is the text
  `<key version>|<acquirer ID, 11 digits>|<STAN>|<transmission time, as 2026-12-24T09:59:58Z>`. A ciphertext moved
  to another row does not decrypt: `reveal` throws `UnreadablePanException`. Changing this text makes every stored
  number unreadable.
- A missing, malformed or wrong-sized key stops the start with exit code 2. The message names the variable and
  never its value.
- `Cipher` and `Mac` objects are made for each call. They can't be shared between threads, and a cache for each
  thread is never reused with virtual threads.

**Failure modes.**

- **A lost key** makes the stored numbers unreadable for good. The masked form and all other columns remain.
- **Changing the keys.** The version column leaves room for it, but one pair is loaded at a time. A row with
  another version can't be read, and hashes made with different keys never match. Not planned.
- **The hash key leaks.** The masked form leaves about 10^5 numbers to try for a 16-digit card, so the hash is
  only as safe as its key.
- **A number in memory.** `Pan` holds a `String`, which can't be wiped. A heap dump would show it.

**Tests.** `PanVaultTest` (T07): the round trip; two encryptions of one card differ and their hashes don't; a
changed byte, another row's context and another version all fail; bad keys are refused without printing them.

**Open questions.** None.

## 23. Database access

**Decision.** A HikariCP pool of 30 connections, migrations by Flyway at the start, and time limits that the
switch sets itself instead of trusting `DB_URL` to carry them.

**Why.** A limit in a URL disappears when somebody writes a new URL. The 30 are measured (T29, `BENCHMARKS.md`). A step
holds its connection for 4 to 5 ms, about two thirds of it the wait until PostgreSQL's log is on the disk, and a request needs two
steps. At 900 requests/s that keeps 8 to 11 connections busy on average, so a pool of 10 has nothing left for a slow moment, and its
queue stayed for seconds. With 20 the average wait for a connection was 0.2 to 1.5 ms in 3 of 5 runs, and once 58 threads waited. With
30 it was 0.1 ms or less in every run without a stall, and 40 were no better. Commits that wait inside PostgreSQL share a flush of the
log, and threads that wait for a connection can't.
Rejected: a connection for each handler, which PostgreSQL's 100 connections don't allow; a migration that only a
command does, one more step to forget while there is one switch. `switch migrate` (T31) is an extra and not such a step.

New libraries, all in `switch` only, and why plain Java is not enough:

| Library                                     | Reason                                                             |
| ------------------------------------------- | ------------------------------------------------------------------ |
| `org.postgresql:postgresql`                 | The JDBC driver                                                    |
| `com.zaxxer:HikariCP`                       | Replaces broken and old connections; easy to get wrong by hand     |
| `flyway-core`, `flyway-database-postgresql` | Ordered migrations with checksums and a lock                       |
| `org.slf4j:slf4j-jdk14` (at run time)       | HikariCP logs through SLF4J. This sends it to the log of section 9 |
| `testcontainers-postgresql` (tests)         | A real PostgreSQL 18 for each test run                             |

**Behaviour.**

| Limit                                       | Value  | When it is hit                                                    |
| ------------------------------------------- | ------ | ----------------------------------------------------------------- |
| Pool size (also the minimum)                | 30     | Wait for a connection                                             |
| Wait for a connection (`connectionTimeout`) | 1 s    | `journal_failed`, nothing sent                                    |
| Statement (`statement_timeout`, server)     | 2 s    | The server cancels and rolls back; `journal_failed`, nothing sent |
| Lock wait (`lock_timeout`, server)          | 1 s    | As above                                                          |
| Socket read (`socketTimeout`, driver)       | 5 s    | The driver closes the connection. The outcome is unknown          |
| Connect (`connectTimeout`, driver)          | 3 s    | The pool tries again                                              |
| Age of a connection (`maxLifetime`)         | 30 min | Replaced when idle                                                |

- The two server limits and `synchronous_commit=on` are sent as connection options. `socketTimeout` is longer than `statement_timeout`, so
  that a slow statement normally ends with a certain answer.
- The driver prefers a setting in the URL to one given as a property. `Database` therefore lets the driver's data
  source read the URL first and sets the limits after that, so ours win.
- Each new connection runs `SET TIME ZONE 'UTC'`. As an option it would lose: the driver also sends the zone of the
  JVM, and that wins. The connection of the migrations has the JVM's zone, which the start scripts set to UTC.
- HikariCP also limits the whole login of a new connection to the wait for a connection, in whole seconds and at
  least one. So 1 s, not 3 s, is what a slow login gets once the pool is up.
- PostgreSQL allows 100 connections by default and keeps 3 of them for superusers. A switch takes 31, so three switches fit on one
  database, with 4 connections left for `requeue` (section 37) and a person. A fourth switch needs a higher `max_connections` first.
- `ownConnection()` gives a connection outside the pool, with the same limits, to the one caller that keeps it: the
  route listener (section 26).
- The check of an idle connection may take half of the wait for a connection.
- `Statement.setQueryTimeout` is not used. It cancels from the client over a second connection, which is
  what fails when the network is the problem.
- Migrations use a connection of their own without the 2 s limit. The driver and the server both
  give up after 60 s. Flyway holds
  a lock meanwhile, so two switches that start together don't migrate twice.
- `switch migrate` runs the migrations and ends, without a pool, a port or a card key: exit code 0, or 2 with the
  reason. A start reads the issuers right after it has migrated, so this is how their rows can be loaded before the
  first start (section 41).
- `DB_URL`, `DB_USER` and `DB_PASSWORD` come from the environment. If one is missing, the database can't be
  reached or a migration fails, the start ends with exit code 2. `Database.open` throws `DatabaseException`, whose
  message holds the SQLState but no setting; its cause may hold one.
- The driver logs a `DB_URL` that has no `/` after the host or a second one after it, and what it takes for a port, which
  is the password in `//user:password@host/db` (found in T11). So `DatabaseConfig` checks the shape first, and refuses
  all of these.
- Every statement runs with `autoCommit` on: one statement is one transaction (section 21).

**Failure modes.**

- **The database goes away while the switch runs.** Echoes are still answered. No `0100` gets an answer, and
  the log says why. The pool recovers by itself.
- **A connection hangs while the pool closes.** HikariCP's own limits then add up to about 30 s, more than the 2 s
  of section 27. So `SwitchServer` closes it on a thread of its own and goes on after those 2 s.
- **The pool runs out.** Handlers then fail after 1 s instead of queueing without end. With 30 connections that was still seen when
  a cold switch got full load at once, and threads still queue when PostgreSQL falls behind for a few seconds (`BENCHMARKS.md`).
- **An interrupted virtual thread closes its socket** (the `Socket` documentation says so). A handler
  interrupted inside a statement loses that connection, and the outcome is unknown: nothing is sent.

**Tests.** `DatabaseTest` (T07): the session has the two server limits, UTC and `synchronous_commit` on; a slow
statement is cancelled; an empty pool fails after its wait; limits in the URL and another zone of the JVM change
nothing, nor does `synchronous_commit` off in the database; a blocked migration is given up by the server too. `DatabaseConfigTest` (T07, T11): a bad URL is
refused, and nothing of it is printed or logged. `SwitchMainTest` (T09b): exit code 2 for each bad
setting. `RouteListenerTest` (T09b) checks the connection outside the pool.

**Open questions.** What causes the stalls of a few seconds in some load runs; they came with pools of 10, 30 and 40, and shorter
ones on EC2 (T33). The size also depends on how long the disk takes for a flush (1.5 ms on the laptop). On EC2 with 30 connections a
step held one for 1.4 ms and waited 0.1 ms for it at 2,000 requests/s (`BENCHMARKS.md`), so the pool stays; no other size was tried
there.

## 24. Issuer links

**Decision.** The switch opens one connection to each issuer and keeps it. It uses the same `Connection` class
as the acquirer port, and its own STAN and field 7 on that leg.

**Why.** One lasting link per issuer is how such hosts are usually joined, and it makes "is the issuer
reachable" a plain yes or no. `Connection` already has the platform writer thread that Windows needs (L14), the
write watchdog, the bounded queue and the fault count. Rejected: a connection for each request, which costs a
connect each time and hides an outage until the request; the acquirer's STAN on the issuer leg, because two
acquirers can use the same one at the same time.

**Behaviour.**

- **Connecting.** One virtual thread per issuer: connect (3 s at most), run the connection until it ends, wait, start again.
  The pauses grow from 1 s to 8 s (section 35). The start of the switch does not wait for the links. Host and port are read once, at
  the start; a new issuer needs a restart. More than 64 issuers stop the start with exit code 2, as each one costs threads and a
  connection. A host name is looked up again for each connect.
- **Events.** `issuer_up` and `issuer_down` (section 35). `link_connect_failed` is a `WARNING` for the first failure and `DEBUG` for
  those that follow it, as an issuer that is away is tried again and again. `link_up` and `link_pause` are `DEBUG`. The links share
  one counter for the numbers of their connections with the acquirer port, so a `conn` names one connection.
- **The message.** The `0100` to the issuer has the acquirer's fields, but field 11 from the sequence, field 7
  from the switch's clock and field 32 filled to 11 digits. The code that sends gets the exact message back
  later, to compare the answer with.
- **What `send` reports.** Rule 2 needs to know whether a message left:
  - `NOT_SENT`: the link was not open, or its queue was full. The message is in no queue. Certain.
  - `MAYBE_SENT`: it was put in the queue. Even if the link fails before the write, this does not change back.
- **Echoes.** The link sends one at once on a new connection, and then when it has heard nothing for 10 s. That keeps both sides from
  the 120 s idle limit, and three without an answer close the link (section 35). An answer is logged at `DEBUG`. Echoes have a STAN
  count of their own and take no place in flight. Any of the last three can be answered.
- **What an issuer may send:** an `0110` or `0810`, matched as section 25 says; an `0800`, answered like on the
  acquirer port; any other request gets `12`.
- **Faults.** The same limit of 10 in a row as on the acquirer port, with the same counting (section 14). Ten
  unusable messages with no good answer between them mean that the link delivers nothing. Closing it ends the
  waits at once instead of after 10 s each, and a new connection starts clean. The waits end when the orderly
  close begins and not when the socket closes, which can take 5 s more. Rejected: no limit on this side,
  which keeps a broken link for ever and fills the log.
- **The queue** of a link holds 320 frames, more than the 256 requests that can be in flight, so a burst can't
  close a healthy link. A peer that stops reading is caught by the 5 s write limit.
- `Connection` takes its limits from a record, `ConnectionLimits`, so the two sides can differ.
- **An issuer that ends its output** can't answer any more, but may still read and approve. So the link closes at
  once and not in order, and the requests that still wait for the writer are not sent. The writer may still take
  one in that moment; it was reported as `MAYBE_SENT`, so its row stays `FORWARDED`.
  After the 10th fault it is different: requests that are queued then still go out before the last `12` or `30`,
  and nobody waits for their answers. Their rows stay `FORWARDED`, as after a lost link. Section 31 says why the reversal
  of such a request does not overtake it.
- **Closing.** At shutdown the links close at once and not in order: nothing is left to say, and an issuer that
  is slow to hang up would use up the time. A connect under way and the pause between two connects end too.

**Failure modes.**

- **A link drops with requests in flight.** Every one of them stops waiting at once and is treated as "no
  answer" (section 21), never as `91`.
- **A host name that takes long to look up.** The JDK has no limit for a lookup, and closing the socket does not
  end one. It holds up only that issuer's link thread; at shutdown the close goes on after 1 s with
  `event=bug error=link_threads_left_at_shutdown`. An address instead of a name avoids it.
- **An issuer that accepts and hangs up** gives one attempt in 8 to 10 s once the pauses have grown (section 35).
- **An issuer that is up but does not answer** fills its 256 places in 10 s. After that its requests get `91`
  at once. The other issuer has places of its own and is not touched. After 25 s it is down (section 35).

**Tests.** `IssuerLinkTest` (T09a), against a scripted issuer: reconnects; `NOT_SENT` when down; `MAYBE_SENT`
and an early end of the wait when the link breaks after the send; the 10th fault closes it; an echo goes out
after each silence and not on a link that hears answers; a close ends the waits, the pause and a connect under way. The
writer is a platform thread. An issuer that hangs up at random moments never has a request that was reported as
`NOT_SENT`. One that ends its output while the writer is stuck never gets the requests behind it (T09b).

**Open questions.** None. When an issuer counts as down, and the pauses between connects: section 35.

## 25. Matching an answer to its request

**Decision.** Each connection to an issuer has a map from the switch's STAN to the waiting request. An answer
counts only if all its echoed fields equal the ones sent.

**Why.** The STAN is unique among the requests in flight, so it is enough to find the request. It is not enough
to trust the answer: a wrong match would approve another customer's purchase. Rejected: matching on the RRN,
which the acquirer chooses and may repeat; a map that lives longer than its connection, where an answer to an
old request could meet a new one with the same STAN.

**Behaviour.**

1. Before the journal insert, the handler takes one of 256 **places** of that issuer (a semaphore, no
   waiting). None free, or the issuer is down (section 35): `REFUSED` with `91`. The SAF worker has one place apart from these (section 31).
2. After the insert has committed, it puts its entry in the map, then sends.
3. The link's reader thread takes the entry **out** of the map when an answer matches, and hands the answer
   over. It never touches the database.
4. The handler waits for the answer until its deadline, 10 s after the send. In a `finally` it removes its
   entry, if it is still there, and gives the place back.

In code: `link.tryAcquire()` gives a `Place`, and `link.tryAcquireAdvice()` the one of the worker; `place.exchange(request, timeout)` does steps 2 to 4. It returns
`Answered`, `NotSent`, `StanInUse` or `NoAnswer` (`TIMEOUT` or `LINK_LOST`). A place belongs to the connection it
was taken on: if that ends before the exchange, the result is `NotSent`, also if the link is up again.

| Answer                                                         | Action                                                                              | Fault count |
| -------------------------------------------------------------- | ----------------------------------------------------------------------------------- | ----------- |
| Valid, its STAN is in the map, every echoed field equal        | Hand it over                                                                        | Reset       |
| Valid, its STAN and type are not those of a request in the map | Drop, `event=unmatched_response`. Normal for a late answer                          | No change   |
| Valid, its STAN is in the map, but an echoed field differs     | Drop, `event=mismatched_response` with the field numbers. The request keeps waiting | Add 1       |
| A `30` or `12` that lacks echoed fields                        | Compared on those it has; fields 7 and 11 must be there                             | As above    |
| Invalid or unreadable                                          | Drop, as in section 14                                                              | Add 1       |

- **The cap needs no eviction rule.** Every entry belongs to a handler that is waiting with a deadline, and that
  handler removes it.
- **When the connection ends,** the map is marked closed and every entry gets "link lost". The handler puts its
  entry in first and looks at the mark second; the closing thread does the opposite. So one of the two always
  sees the other, and no handler waits for a link that is gone. If the handler finds the mark before it sent
  anything, that is `NOT_SENT`.
- **The same STAN twice.** The sequence comes round after 999,999 requests. If the STAN is still in the map,
  the request has not been sent, and is refused with `96`.

**Failure modes.**

- **Answer and deadline at the same moment.** The reply is a future that can be completed once. The reader
  completes it with the answer, the handler with "timed out", and whoever is first decides for both: the reader
  logs an answer that came second as unmatched. Taking the entry out of the map only keeps a second answer from
  matching. Rejected: letting the removal alone decide, because a handler that lost it would have to wait once
  more for the answer to be handed over.
- **A place that is never given back** lowers the cap for good. The `finally` covers every way out, an
  interrupt included.
- **An interrupt** ends the exchange with an exception, also after the send. The caller must assume that the
  request was sent. A thread that is already interrupted sends nothing.

**Tests.** `InFlightTest` (T09a): a table of answers, one per row above; each echoed field changed in turn is
refused; the closing race is forced in both orders; after 1,000 mixed endings all 256 places are free.

**Open questions.** None.

## 26. Routing by card range

**Decision.** Routes are read from the database into an unchangeable table in memory. `LISTEN/NOTIFY` triggers
a new read, and a read every 30 s makes up for a lost notification.

**Why.** Routing happens for every request and changes a few times a year. Rejected: a query for each request;
routes in a file, which needs a restart; relying on notifications alone, because one sent while the connection
is down is lost without a trace.

**Behaviour.**

- `RouteTable.issuerFor(pan)` takes the first 8 digits and finds the range that holds them (`TreeMap.floorEntry`
  on the lower end, then a check of the upper end). Ranges can't overlap (section 20).
- **Checks, in this order:** the Luhn digit, then the route. A number that fails the Luhn check can't be a card,
  so it gets `14` wherever it would have gone.
- **No route:** `91` with `event=no_route`. The request never left the switch, so `91` is right by rule 2. Code
  15, "no such issuer", would say more but is not in the subset.
- A route to an issuer that was added after the start has no link. It counts as "link down".
- **Refresh.** One platform thread, `route-listener`, has a connection of its own outside the pool. It reads all
  routes and swaps the table when it starts, after each reconnect, on each notification, and 30 s after the
  last read. It waits for notifications 1 s at a time, so it stops quickly.
- The trigger runs once per statement that changes `route` and sends `NOTIFY route_changed` with no payload.
  Notifications arrive after the commit, so the read sees the change.
- **Events.** `routes_read count=` after the first read and after each that found a change.
- The first read happens before the port opens. If it fails, the switch does not start. No routes at all is
  allowed, with a `WARNING`.

**Failure modes.**

- **The database is away:** the last table stays in use, and a new try follows each second. The first failure is a
  `WARNING`, `event=route_refresh_failed` with the SQLState, and those that follow it are `DEBUG`.
- **A shutdown while the listener connects** to a database that does not respond. Nothing can end that connect
  from outside, so the close may go on after 1 s with `event=bug error=route_listener_left_at_shutdown`. The
  thread ends within a few seconds by its own limits, or with the program.
- **A change half done.** Moving a range from one issuer to the other takes two statements. In one transaction
  the switch sees both or none; in two it can see a gap, which gives `91`.
- **A request routed just before the change** goes to the old issuer. It is journaled with that issuer, so its
  reversal goes to the same place.

**Tests.** `RouteTableTest` (T09b): both ends of a range, one below, one above, gaps, no routes, card lengths 12
to 19. `RouteListenerTest` (T09b): a change arrives by notification with the 30 s read switched off, and by the
read alone after its connection was cut. `SwitchServerTest` (T09b): a changed route counts in the running switch.

**Open questions.** None.

## 27. Handling an authorization: order and threads

**Decision.** The reader thread checks a message and answers what it can. A valid `0100` gets a virtual thread
of its own, at most 64 for each connection. When all 64 are in use, the reader stops reading.

**Why.** A handler waits up to 10 s for an issuer, and the reader must go on meanwhile. Stopping the reader
passes the pressure back to the sender through TCP and loses nothing. Rejected: refusing at the cap with `91`,
which can't be journaled without the database that is probably the cause (section 21 says why an answer must
be); dropping requests silently; a queue in front of a fixed number of threads, where requests grow old
unseen; one cap for all connections, which lets one acquirer starve the others.

**Behaviour.** The order for an `0100`. The first check that fails decides:

| Step | On the thread | What                                                                     | If it fails                                               |
| ---- | ------------- | ------------------------------------------------------------------------ | --------------------------------------------------------- |
| 1    | Reader        | Section 14: structure, type, format, presence                            | As section 14 says                                        |
| 2    | Reader        | Field 7 has a year (section 28); the card number is not in fields 37, 42 | `30`, not journaled                                       |
| 3    | Reader        | Take one of the connection's 64 permits                                  | Wait                                                      |
| 3a   | Handler       | Enter the key among the requests in hand (section 33)                    | A copy: wait for the first, answer as it was answered     |
| 4    | Handler       | Luhn, route, link up, place in flight                                    | Insert `REFUSED`, then answer `14` or `91`                |
| 5    | Handler       | Insert `FORWARDED`. The key is new                                       | Give the place back. Stored before: 33. Else send nothing |
| 6    | Handler       | Entry in the map, send to the issuer                                     | Not sent: change to `REFUSED`, then `91`, or `96` (25)    |
| 7    | Handler       | Wait for the answer                                                      | Change to `TIMED_OUT` with an advice, then `68` (30)      |
| 8    | Handler       | Change to `APPROVED` or `DECLINED`                                       | Send nothing                                              |
| 9    | Handler       | Queue the answer                                                         | Connection gone: `event=answer_dropped`. The row is right |

- **`MessageHandler`** returns an `Outcome` at once. One form of it, `Outcome.later(work, effect)`,
  carries the work of steps 4 to 9. `Connection` runs the work and queues its answer. The fault count changes on
  the reader thread: a valid `0100` resets it, whatever its answer.
- **The permit** is given back when the writer takes the answer from the queue, or when the work ends without
  one. The queue has 64 slots for these answers beside the 64 for other frames (section 15), so neither kind
  can close the connection because of the other.
- **The connection's own place** among the 64 of the port is given back when its last work has ended, not when its
  socket closes (section 15).
- **The place in flight** is held until the change of step 8 has ended, so a slow database also slows down what is
  sent to an issuer.
- **The wait for a permit** is 1 s at a time, looking each time whether the connection is closing. Handlers end
  within about 16 s (1 + 2 s database, 10 s issuer, 1 + 2 s database), or 22 s if the database's replies are slow
  (section 19). After 30 s without a permit something is
  broken: `event=bug error=handlers_stuck` and the connection closes.
- **A close during that wait** drops the message, also if a permit comes free: `event=request_dropped`. Nothing was
  stored or sent, so the acquirer may send it again.
- **Events.** `invalid_card_number`, `no_route`, `issuer_unavailable` (with the issuer), `duplicate_request`, and
  with the row's `id`: `issuer_timeout`, `issuer_link_lost`, `unusable_answer` (with the code),
  `authorization_interrupted`, `recovered` and `card_key_changed`. `duplicate_request` is for every request with a known
  key; `key_reused` follows it if the content is another. The insert is what finds a late copy, so `no_route` or
  `issuer_unavailable` can come before it, whatever the copy is answered. All are a `WARNING`.
- **Answers can overtake each other** on a connection. The acquirer matches them by STAN.
- **An acquirer's `0400`** takes the same way: checks on the reader thread, then a permit and a handler thread. It waits only
  for the database. Section 32 has its steps and events.
- **Half-close.** A peer that ends its output while messages are in hand still gets those answers: the end of
  the input now starts the orderly close of section 15, with its 5 s limit. Rejected: dropping them as in
  milestone 1. That was harmless while every answer was ready at once; now a client that sends and then shuts
  its output would lose nearly all of them. The price is that a peer that is fully gone keeps its socket for up to
  5 s, if it had messages in hand.
- **Shutdown.** In this order:
  1. The listener closes; every connection stops reading and has 5 s to finish what is in hand.
  2. Handlers still waiting are interrupted and send nothing. Their rows stay `FORWARDED`, or have the
     new state if the interrupt came during the update (section 21).
  3. The metrics endpoint closes and its reader of the queue stops (section 39). The sweep and the SAF workers are interrupted
     (sections 34 and 31), then the issuer links close, then the route listener, then the pool. 2 s for all of these together. The waits of the
     single parts add up to more, so with a database that hangs the log can say `parts_left_at_shutdown`. Nothing that
     is stored depends on these closes.

  Waiting the full 10 s for issuers was rejected: Windows ends the program after about 5 s when its window is
  closed, and a crash can leave the same rows anyway, so section 34 has to handle them.

**Failure modes.**

- **A paused reader delays echoes** on that connection as well. A peer with a short echo timeout may hang up.
- **Old requests.** One that waited in the TCP buffers may be forwarded after its acquirer gave up. The
  acquirer's reversal covers that (section 32).
- **An exception in the work** ends with `event=bug`, gives its permit and place back and sends nothing. The
  connection stays open.

**Tests.** `ConnectionTest` (T09b): a slow handler doesn't hold up an echo; with all permits taken the reader
stops and nothing is lost; half-close with answers outstanding; permits are back after every kind of ending; an
echo behind a full set of answers doesn't close the connection; each answer that a close leaves behind is in the
log. `ShutdownTest` (T09b): handlers are interrupted after the drain. `AuthorizationHandlerTest` (T09b): every step
and its failure. `SwitchServerTest` (T09b): all parts together, two issuers, one of them slow; start and stop.

**Open questions.** None.

## 28. The year of field 7

**Decision.** Take the year that puts field 7 closest to the switch's clock.

**Why.** The key must be the same for a copy that arrives later, also across New Year. Rejected: the current
year, which gives a request from 23:59:59 on 31 December another key when its copy arrives two seconds later;
leaving the year out, which makes a request collide with one from the year before.

**Behaviour.** `TransmissionTime.resolve(field7, now)` tries the year of `now` in UTC, the one before and the one
after. It drops those in which the date doesn't exist and returns the instant closest to `now`; if two are
equally close, the earlier. A text that is no date at all has no result either.

| Clock (UTC)         | Field 7      | Result                                    |
| ------------------- | ------------ | ----------------------------------------- |
| 2027-01-01 00:00:03 | `1231235959` | 2026-12-31 23:59:59                       |
| 2026-12-31 23:59:58 | `0101000001` | 2027-01-01 00:00:01 (sender's clock fast) |
| 2026-12-24 10:00:00 | `1224095958` | 2026-12-24 09:59:58                       |
| 2028-03-01 00:00:00 | `0229120000` | 2028-02-29 12:00:00                       |
| 2026-03-01 00:00:00 | `0229120000` | None: no leap year near. Answered `30`    |

**Failure modes.** The result changes only when the clock passes the point half a year from field 7. A copy that
comes six months late, or a sender whose clock is six months wrong, could get another year. Neither is a real
retransmission. The switch's own clock jumping by months would do the same.

**Tests.** `TransmissionTimeTest` (T07): the table above; and for a year of random instants, a copy up to 24 hours
later gives the same result.

**Open questions.** None. Sections 32 and 33 use this for reversals and copies.

## 29. Issuer simulator and the milestone 2 demo

**Decision.** `issuer-sim` plays one issuer with a set of generated cards. `acquirer-sim authorize` sends
authorizations for the same cards. A seed makes both sides generate the same set.

**Why.** Card numbers must not be written into files (rule 6), so the two programs can't share a list. The same
BIN, count and seed give the same cards. Rejected: a file of cards; an issuer that approves everything it does
not know, which could not show the code `14`.

**Behaviour.**

- `TestCards.deck(bin, count, seed)` in `iso` gives `count` different 16-digit cards, always the same for the same
  arguments (`java.util.Random`, whose algorithm is part of its documentation).
- `issuer-sim --port 9001 --bin 99000101 [--bind 127.0.0.1] [--cards 100] [--seed 1] [--balance 1000000]
[--limit 50000] [--decline-percent 0] [--latency-ms 20] [--slow-percent 0] [--slow-ms 15000]
[--drop-percent 0]`.
  Amounts are in minor units. Exit code 2 for wrong arguments or a port that is taken.
- **Rules for an `0100`, first match:** card not in the set, `14`; amount above the limit for one purchase, `61`;
  above the balance, `51`; picked by `--decline-percent`, `05`; else `00` with an authorization code, and the
  balance goes down. Check and change of a balance happen under one lock, which the reversals share.
- **Random choices** (`05`, slow answers) depend on the seed and the RRN, not on the order of arrival, so a run
  can be repeated although requests arrive in any order.
- An `0800` with field 70 = `301` gets `00`. Other requests get `12`.
- **Outages** are switched while the simulator runs, because its balances and its memory of requests are lost when it ends. A
  test calls `IssuerSim.outage(...)`; a person types a line into its console:

| Line      | `Outage`  | What the simulator does                                                                                        |
| --------- | --------- | -------------------------------------------------------------------------------------------------------------- |
| `refuse`  | `REFUSE`  | Closes its port and all connections. A connect is refused by the system                                        |
| `hang-up` | `HANG_UP` | Closes all connections. Accepts new ones and closes them at once                                               |
| `silent`  | `SILENT`  | Keeps and accepts connections, reads and **decides** every request, changes balances, and answers nothing      |
| `up`      | `NONE`    | Works again. After `refuse` it opens the same port, and tries for 5 s if somebody has taken it in the meantime |

`silent` also drops the answers that were waiting, and answers no echo. Each request is marked with the silence at the moment it is
read, and its answer goes out only if there was none since. So a slow answer is lost too if its time comes after `up`. It approves
purchases that nobody hears of, which is the case that reversals exist for. An unknown line is not repeated, as it could be a card number. The end of the input changes nothing, so
the simulator also runs without a console. A line with only spaces is ignored. A change is logged as `event=outage kind=` with
`refuse`, `hang_up`, `silent` or `none`. If the port is still taken after 5 s, `event=listen_failed` is logged, it stays closed, and
`up` can be typed again. Rejected: options with a start time and a length, which can't follow a test or
a demo; a port for commands, which needs a protocol; ending the program, which loses the balances.

- **When `outage` returns, the new kind holds:** the port is closed or open, closed connections have no thread left that decides a
  request, and in a silence no answer from before is still on its way. Each wait for that ends after 2 s.
- **Locks for this.** One lock makes the changes follow each other. It is held while the port and connections close and open, up to 5 s
  for a port that is taken; no connection and no request takes it. `close` ends that wait and then lets a running change finish. A
  second one guards the kind and the step from looking at it to adding a connection, so a hang-up misses none; it is held for a moment
  only. Each connection has a third, held over the write of an answer. Only the start of a silence waits for it, for 2 s at most.
- **Lost answers.** `--drop-percent` loses the answer to that share of the authorizations, and to the first `0420` of a share of
  the advices, picked apart from each other by the seed and the RRN. The request is decided all the same. An `0421` always gets
  its answer, or a chosen advice would never end.
- **Reversals.** An `0420` or `0421` always gets `00`. The simulator remembers its last 100,000 requests by
  fields 11, 7 and 32, and finds the one to undo by field 90. An approved one gives its amount back to the card, **once**,
  however often the advice comes. A declined one changes nothing. An unknown one is remembered as reversed, and an
  `0100` with that key that comes later gets `05`. Finding and changing happen under one lock, since the two
  can come over two connections. An `0400` still gets `12`: the switch sends none.
- Bad input is handled as in section 14: an unreadable message or a response is dropped, a bad `0800`, `0100`, `0420` or
  `0421` gets `30`. There is no count of faults; a bad frame length closes the connection.
- **Delays.** Every answer waits `--latency-ms`. An authorization picked by `--slow-percent` waits `--slow-ms`
  instead. A latency or slow delay is at most 10 minutes, a deck at most 100,000 cards.
- **Threads.** One virtual reader for each connection, and one platform thread that sends every answer when its
  time has come. No thread sleeps for a slow answer. At most 8 connections, and 1,024 waiting answers on each;
  one more closes the connection. A write can block that connection's sender only. Idle limit 120 s and frame
  limit 5 s, as on the switch. A connection that closes drops its waiting answers.
- **No write timeout.** Unlike the switch, the simulator has no watchdog. A peer that sends but never reads keeps
  that connection's sender blocked until 1,024 answers wait or the idle limit passes; either closes the socket.
- The simulator keeps the RRN and code of the last 10,000 decisions for tests. Its log names the STAN and the
  masked card, not the RRN, which is free text from the sender.
- `acquirer-sim authorize --bin 99000101 [--host 127.0.0.1] [--port 8583] [--cards 100] [--seed 1] [--count 1]
[--amount 1000] [--timeout-ms 20000]` sends one at a time and prints a line for each, with the card masked.
  It takes the cards of the deck in turn. 20 s, because the switch can take 16 s. Exit code 0 if every request got a matching answer, whatever its
  code; 1 and 2 as in section 16.
- **STAN and RRN.** The first STAN of a run comes from the clock: the milliseconds since 1970 modulo 999,999, plus 1.
  A request takes longer than 1 ms, so a run that follows another never repeats a STAN within the same second. The RRN
  counts from `SIM000000001` in every run, so that the issuer's random choices are the same each time.
- None of the three programs repeats an argument that it does not know or can't read, as it could be a card number.
  An unknown one is named by its position. `--host` is printed, so it is refused if it holds 12 or more digits in a row.

```
connected 127.0.0.1:8583
sent 0100 stan=495021 card=990001******4443 amount=1000
recv 0110 stan=495021 rc=00 matched (139 ms)
authorize ok: 1/1 answered, 1 approved
```

- `demo/routes.sql` sets up two issuers: `99000100` to `99000199` go to `ISSUER_A` on port 9001, `99000200` to
  `99000299` to `ISSUER_B` on port 9002, both on this machine. Running it again sets their hosts and ports back.
- **The demo** with everything in containers is in section 41. With the switch on the host: it makes the tables when
  it starts, and reads the issuers only then. So: `docker compose up -d --wait postgres`,
  start and stop the switch once, run `demo/routes.sql` (running it again sets the same rows), start the two
  simulators, start the switch, then `authorize` with `--bin 99000101` and with `--bin 99000201`.

**Failure modes.** A request that is sent twice lowers the balance twice. That is wanted: `ChaosTest` finds double sends that way.
The simulator notices it, logs `event=request_seen_before` and counts it for tests, but decides it as before. It knows a
request by the switch's own STAN. A switch that forwards a **copy** gives it a new one, so the count stays 0; tests look for an
RRN that was decided twice.
Two `authorize` runs **at the same time** can still meet on one STAN within a second. The later request then gets `94` if
its card or amount differs (section 33), and otherwise the answer of the first. Until T11 every run started at `000001`, and 17 of 20 pairs of runs, one right after the other, lost the second.

**Tests.** `IssuerRulesTest`, `IssuerSimTest`, `IssuerSimMainTest`, `TestCardsTest` (T08). `AuthorizationClientTest`,
`AuthorizeEndToEndTest` and `CardDataLeakTest` (T10). `ChaosPlanTest` and `ChaosTest` (T16). `OutageSwitchTest` (T19): each kind of
outage and the way back; lost answers. `IssuerConnectionTest` (T19): a silence waits for the answer that is on its way.
`OutageTest` (T22): an issuer goes down under load and comes back, once with each kind of outage.
The end-to-end test sends 100 mixed transactions over four connections through the real switch, database and
simulators, all in one JVM, and checks the answers, every column of the journal that comes from a message, and the
issuers against each other. The leak test
runs the same mix, refused and dropped messages and two database errors, with every logger at its finest level, and
searches the log and every column for each card, its Base64 and its hex. The database driver logs query parameters
at that level, so a card number passed to a query shows up in the log even if no column keeps it.

`ChaosTest` plays 400 transactions over 16 pairs of connections, with 5% declines and 10% slow answers (4 s, for an answer
timeout of 2 s). One seed draws the kind of each: sent once; sent again on the same or on another connection; connection
closed before the answer is read, then a copy or an `0400`; an `0400` after the answer, before the `0100`, or while that waits,
and then the `0100` once more.
`ChaosAcquirer` keeps to the protocol and to the rule of section 32: a purchase stands only if it got `00` and was never
reversed. When every row and advice has its end, the test checks that no RRN was decided twice, that every request and copy got its
answer, that each approval which does not stand is `REVERSED` with one advice `DONE`, that nothing sent after its `0410` got `00`,
and that each card has lost exactly what stands. It also counts what happened, and each count must be above 0, so a run in
which, say, nothing timed out fails. A failure names its seed. `-Dfuzz.seed` gives the same plans, cards and
issuer choices again, but not the same timing. Since T22 the issuers there also lose 10% of their answers (`--drop-percent`), so
advices are repeated, and lost answers and advices that came twice are two of the counts.

`OutageTest` has two issuers that take 200 ms and 16 lanes that send purchases without a stop, by the same rules of the acquirer.
The switch has short waits: 2 s for an answer, an echo after 1 s and 2 s for it, and 6 s between two attempts of an advice.
Issuer A is taken down while it has a purchase in hand. It stays down until 50 requests got `91`, at least one got `68`, and every advice that waited has
been due for a second. Then the switch is stopped and started again, A stays down for 50 more, and comes back. Each phase ends on
something that is seen, not after a time. The test checks that every purchase gets one answer, as an `0400` of
the acquirer would hide a missing one (T23); that no advice is tried while A is down; that after the restart nothing
goes to A before it has answered an echo; that each `91` is `REFUSED`, has no advice and never reached A; that B answers only
`00`; and that in the end the queue is empty without a dead letter, each approval that does not stand is reversed, and each card
has lost exactly what stands. After a silence an advice must also have reached A twice.

**Open questions.** None.

## 30. No usable answer: `68` and the reversal it promises

**Decision.** If a request may have left the switch and no usable answer came, one statement sets the row to
`TIMED_OUT` and queues a reversal advice. Only after that commit does the acquirer get `68`.

**Why.** The issuer may have approved, so money may be held that nobody will collect. `68` tells the acquirer that the
purchase did not happen, and that is true only if the reversal can't be forgotten. So the two are one commit. Rejected:
`68` first and the advice after it, which a crash between the two turns into held money; `91`, which says that there is
nothing to reverse; waiting for the issuer to confirm the reversal before the `68`, which can take as long as an outage.

**Behaviour.** Three states are new:

| State       | Means                                                                         | Final |
| ----------- | ----------------------------------------------------------------------------- | ----- |
| `TIMED_OUT` | No usable answer. The acquirer was told `68`, or nothing. An advice is queued | No    |
| `REVERSING` | It was approved, and the acquirer has reversed it. An advice is queued        | No    |
| `REVERSED`  | The issuer has confirmed the advice                                           | Yes   |

These changes join the table of section 21. `APPROVED` is no longer final:

| From        | To          | When                                                                 | Sent after the commit      | Task     |
| ----------- | ----------- | -------------------------------------------------------------------- | -------------------------- | -------- |
| `FORWARDED` | `TIMED_OUT` | No answer in 10 s, link lost, or an answer that is not usable        | `0110` with `68`           | T13      |
| `FORWARDED` | `TIMED_OUT` | The row was left over (section 34)                                   | Nothing, or `68` to a copy | T14, T15 |
| `FORWARDED` | `TIMED_OUT` | The acquirer's `0400` came while the switch was waiting (section 32) | `0410` with `00`           | T15      |
| `APPROVED`  | `REVERSING` | The acquirer's `0400` (section 32)                                   | `0410` with `00`           | T15      |
| `TIMED_OUT` | `REVERSED`  | The issuer confirmed the advice (section 31)                         | Nothing                    | T13      |
| `REVERSING` | `REVERSED`  | The same                                                             | Nothing                    | T15      |

- **Every change to `TIMED_OUT` or `REVERSING` adds the `saf` row and the history row in the same statement.** There is no
  way to one of these states without an advice. `Journal.change` refuses them as a target; they have methods of their own.
- **The code in the row** is `68` for `TIMED_OUT`. `REVERSING` keeps the `00` and the authorization code. `REVERSED`
  keeps what it had. `CHECK`s hold this.
- **The reason** is kept in the `saf` row and in `detail` of the history row: `timeout`, `link_lost`, `unusable_answer`,
  `acquirer_reversal` or `recovered`. The log events `issuer_timeout` and `issuer_link_lost` stay as they are;
  `unusable_answer` is new.
- **`68` and `94` from an issuer are not usable.** `68` means that the issuer itself does not know in time. `94` means that
  it has seen the request before, but the switch sends each one once, so it does not say what became of it. Both are
  handled as no answer. Every other code but `00` is a decline and is passed on. Reversing something that was never
  approved does no harm; passing on a decline for something that was approved does.
- **A late `0110`** matches nothing (section 25), is dropped with `event=unmatched_response` and changes nothing. If the
  answer and the deadline meet, the future of section 25 decides; if the answer meets another change of the row, the
  compare-and-set does. The loser sends nothing.
- **An interrupt at shutdown** still sends nothing and leaves the row `FORWARDED`. Section 34 finds it.
- **A failed or unknown commit** sends nothing, as always. The row is then `FORWARDED` or `TIMED_OUT`, and both end well.

**Failure modes.**

- **A `68` that comes after the client has gone.** With a slow database a handler can take about 22 s (section 19), and the
  client waits 20 s. The `68` is then lost or matches nothing. Nothing depends on it: the advice is queued whether or
  not anyone reads the `68`. The acquirer's own `0400` gets `00` and queues no second one.
- **The issuer never got the request.** The advice then reverses nothing. An issuer has to accept that (section 31).

**Tests.** `JournalTest` (T13): every pair of states; no `saf` row without the change and no change without the `saf` row,
also when the insert into `saf` fails. `AuthorizationHandlerTest` (T13): `68` for a timeout, a lost link, a `68` and a
`94` from the issuer; when the acquirer reads the `68`, another connection already sees the state and the `saf` row;
nothing is sent if the statement fails; a late `0110` changes nothing.

**Open questions.** None.

## 31. Reversal advice and the SAF worker

**Decision.** A table `saf` holds one advice for each authorization that has to be undone. One thread for each issuer
sends them, one at a time, and repeats each until the issuer confirms it.

**Why.** An advice has to survive a crash and an outage, so it lives in the database and not in memory. One at a time for
each issuer is the simplest thing that keeps issuers apart. Rejected: one worker for all issuers, which one silent
issuer would stop for 10 s at a time; a worker for each advice, which needs a cap of its own; sending from the
handler that timed out, which is lost with the process.

**Behaviour.** The table, made by `V4__reversal_advice.sql` (T13) and `V6__dead_letters.sql` (T21):
(`V7__index_open_advices.sql` adds only an index, section 39.)

| Column                     | Type          | Notes                                                                     |
| -------------------------- | ------------- | ------------------------------------------------------------------------- |
| `id`                       | `bigint`      | Identity                                                                  |
| `journal_id`               | `bigint`      | Foreign key, **unique**: an authorization is reversed by one advice, ever |
| `issuer_id`                | `text`        | Foreign key. Copied from the journal for the index                        |
| `state`                    | `text`        | `PENDING`, `DONE` or `DEAD_LETTER` (section 36)                           |
| `reason`                   | `text`        | The five of section 30                                                    |
| `stan`, `transmitted_at`   | text, instant | Fields 11 and 7 of the advice, from `issuer_stan_seq` and the clock       |
| `attempts`                 | `integer`     | How often it was claimed                                                  |
| `refusals`                 | `integer`     | How often the issuer refused it (section 36)                              |
| `next_attempt_at`          | `timestamptz` | Not before this time                                                      |
| `response_code`            | `text`        | The code that finished it or made it a dead letter; null until then       |
| `created_at`, `updated_at` | `timestamptz` | From the injected `Clock`                                                 |

A partial index `saf_due` on `(issuer_id, next_attempt_at, id)` for `PENDING` rows serves the claim.

- **The message** is built from the journal row: the fields of the `0100`, the card number from `PanVault.reveal`,
  field 38 if there is one, and field 90 with `0100`, `issuer_stan`, `issuer_transmitted_at` and the acquirer ID. Fields 11
  and 7 are those of the `saf` row and are **the same in every repeat**, so a late `0430` to the first attempt also
  confirms it if it arrives while the second waits. The first attempt is an `0420`, every later one an `0421`.
- **The claim** is one statement. It counts the attempt and moves the next one ahead, before anything is sent: by 30 s at
  first and further with each attempt (section 36). Every "after 30 s" below means "after the pause":

```sql
WITH due AS (
  SELECT id FROM saf WHERE issuer_id = ? AND state = 'PENDING' AND next_attempt_at <= ?
  ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
UPDATE saf s SET attempts = s.attempts + 1, updated_at = ?, next_attempt_at = ? + ... -- section 36
FROM due, journal j WHERE s.id = due.id AND j.id = s.journal_id
RETURNING s.id, old.attempts, s.stan, s.transmitted_at, j.state, ...
```

- **There is no state "being sent".** The 30 s are the lease. If the switch dies after the claim, the row is due again by
  itself. An attempt takes about 16 s with its commits, 28 s in the worst case (a slow database and a lost race to write down),
  so an advice is never on its way twice at once. If the switch dies between the claim and the send, the first message the
  issuer sees is an `0421`. It has to treat it like an `0420`.
- **The worker** is a virtual thread, `issuer-<id>-saf`. It takes a place at the link, claims, sends, waits up to 10 s
  for the `0430` and starts again. If the link is down, or nothing is due, it waits 1 s. While the link is down it claims
  nothing, so no attempt is counted. A link that is just closing can take one attempt for nothing; the worker then
  waits 1 s too.
- **A place of its own.** Each issuer has one place in flight for its worker, beside the 256 for purchases. If they shared
  them, an issuer that answers nothing would be full of purchases, and its reversals would never get in.
- **What ends an advice:**

| Result                                      | What the switch does                                                                                              |
| ------------------------------------------- | ----------------------------------------------------------------------------------------------------------------- |
| A matching `0430` with `00` or `94`         | One statement, all or nothing: `saf` to `DONE`, journal to `REVERSED`, history row                                |
| A matching `0430` with another code         | `event=advice_refused` with the code, in the log and the history. Again after 30 s; the 10th ends it (section 36) |
| No answer, link lost, not sent, STAN in use | `event=advice_unanswered`. Again after 30 s                                                                       |
| The commit fails or is unknown              | `event=journal_failed`. Again after 30 s if it is still `PENDING`; the issuer sees a repeat                       |
| The card number can't be read (section 22)  | `event=advice_unreadable`, `ERROR`. Again after 30 s; the others go on meanwhile                                  |

- **`94` to an advice counts as done.** Unlike a purchase, an advice is repeated on purpose, and `94` says that the issuer
  already has it.
- **Can an `0420` overtake its `0100`?** On one connection, no: the queue keeps the order. Over two connections the switch
  helps twice. A new connection opens only after the old socket has closed and 1 s has passed, so the `0420` is
  **written** after the `0100`. And an advice for a request without an answer is due at the earliest **10 s after the `0100`**
  (`issuer_transmitted_at` plus the answer timeout; field 7 has whole seconds, so it can be up to 1 s less), which gives
  the issuer time to read what the old connection left. The repeat can't be the safeguard: an issuer that says `00` to the first
  `0420` never gets a second.
- **What is left is up to the issuer.** It can still read the two in the wrong order, or the switch can stall
  between its commit and the send. How long is safe depends on who ends the row. An acquirer's `0400` can do it as soon as the row
  is there, while the handler still waits for the reply to its insert. That can take 5 s of the 10 s, the wait for a
  database connection before it 1 s, and field 7 up to 1 s, so 3 s are left in the worst case. So an issuer has to confirm an advice for a request it does not know with `00`,
  **remember it, and decline that request if it comes later**. `issuer-sim` does (section 29).
- **Shutdown.** The workers are interrupted before the links close. An advice in hand stays `PENDING`. An interrupt in the
  middle of a claim closes that database connection (section 23) and is logged as `event=journal_failed step=claim` at `INFO`
  (T26: only a stop interrupts a worker, so it is no error). The claim may or may not have been committed: at worst the next
  attempt comes after its pause.
- **A lost race** at the end (the authorization changed after the claim) changes neither row and adds a `lost_race`
  event. The advice stays `PENDING` and is claimed again with the new state.
- **A fault in the worker** ends the attempt and not the thread: `event=bug`, a pause, and on to the next advice.
- **Log.** A confirmed advice is one `INFO` line, `event=advice_confirmed`. Each line about one advice names the `saf` row,
  the journal row, the trace number of the advice and the attempt; those of the worker name the issuer too.

**Failure modes.**

- **An issuer that does not remember** an advice for an unknown request could still hold money in that rare order. The
  switch can't see it: the late `0110` is dropped. Named, not solved.
- **An advice that is refused for ever** becomes a `DEAD_LETTER` (section 36).
- **The queue has no cap,** on purpose: an advice that is turned away is money held for good. In an outage it
  grows only by what acquirers reverse, at most once for each purchase that was approved before: a request that finds the
  link down gets `91` and needs no advice. An issuer that is up but silent adds at most 256 in 10 s.
- **The clock jumps ahead and back.** An advice that was claimed in between is due again later by as much. Longer pauses do not
  make it worse (section 36).
- **One at a time is slow** for a silent issuer: 10 s for each advice. Such an issuer is down after 25 s, so one worker
  stays enough (section 36).

**Tests.** `SafStoreTest` (T13): two claims at once get different rows; not due, other issuer and `DONE` are not claimed;
finishing twice changes one row; the claim uses `saf_due`. `SafWorkerTest` (T13), against a scripted issuer: every
field of the `0420`; no `0430`, then an `0421` with the same fields; a restart between claim and answer; each row of
the table above; a full issuer still gets its advice; nothing is sent before the 10 s; two issuers, one silent.
`InFlightTest` (T13): the place for the worker is apart from the 256.

**Open questions.** None.

## 32. An acquirer's `0400`

**Decision.** The switch stores the reversal, answers `00` at once, and passes it to the issuer as an advice through
SAF. It never sends an `0400` itself.

**Why.** An acquirer that reverses has already decided: nobody can refuse it, so there is no answer to wait for. With
SAF there is one way for a reversal to reach an issuer, it works while the issuer is down, and it adds no new "outcome
unknown". The `00` means "the switch has taken this over", and the commit before it makes that true. Rejected: sending
an `0400` and waiting for its `0410`. Without an answer it would need an `0420` as well, so an issuer could get one
reversal in two forms, and the switch would need states and recovery for a second kind of waiting.

**Behaviour.** The table `reversal`, made by `V5__acquirer_reversals.sql` (T15), has one row for each `0400` that was
answered `00`: `id`, `acquirer_id`, `stan`, `transmitted_at`, `journal_id` (foreign key) and `received_at`. The unique
key `reversal_idempotency_key` covers the acquirer ID, STAN and time of the `0400` itself. It holds no card number: the
journal row does.

An `0400` is worked on like an `0100`: checks on the reader thread, then a permit and a handler thread (section 27).

1. **Reader thread.** Field 7 and the time in field 90 both have a year (section 28); the acquirer ID in field 90 is
   that of field 32; the card number is not in field 37 or 42. Else `30`, not stored.
2. **Is this `0400` known?** Its key is in `reversal`: for the same original, `00` again; for another one, `94`.
3. **Find the original** in `journal` by the acquirer ID, STAN and time of field 90. That is the unique key of the `0100`.
4. **Compare** card hash, amount and currency with the original. If one differs, `12` and
   `event=reversal_mismatch`; nothing changes. There are no partial reversals.
5. **Do what the state asks for,** in one statement that also adds the `reversal` row:

| The original is                      | Change                                                    | Advice              | Answer |
| ------------------------------------ | --------------------------------------------------------- | ------------------- | ------ |
| `APPROVED`                           | To `REVERSING`                                            | Queued, due at once | `00`   |
| `FORWARDED`                          | To `TIMED_OUT`. The handler that waits then sends nothing | Queued              | `00`   |
| `TIMED_OUT`, `REVERSING`, `REVERSED` | None: there is an advice already                          | No second one       | `00`   |
| `DECLINED`, `REFUSED`                | None: nothing is held                                     | None                | `00`   |
| Not there                            | A journal row for it, `REFUSED` with `91`                 | None                | `00`   |

- **The `0400` came before its `0100`.** The `0400` carries every field that the journal needs, so the switch
  stores the `0100` that it has not seen, under the key from field 90, with the event `reversed_before_request`. When
  the `0100` arrives, its insert meets that key, and it is a copy of a request that was answered `91`. It can't be
  forwarded. `91` is the honest code: the request never left the switch, and there is nothing to reverse. Rejected: a
  separate list of early reversals that the insert of an `0100` would have to look at, because two sessions that look
  at the same moment don't see each other; a unique key can't be missed.
- **The state decides, not the columns.** A row that went from `FORWARDED` to `REFUSED` keeps its `issuer_stan`, although
  nothing was sent. It stays as history, and no advice is built from it.
- **A lost race** (the state changed since step 3, or the row or the key has appeared) starts again at step 2. States only
  move forward, so this ends. After 5 rounds, or 5 s, the switch sends nothing and logs `event=reversal_given_up`. Five are enough
  for every race at once: the original appears, is approved, is reversed by another `0400`, and then this key appears.
- **The own key is met last.** Two `0400`s with one key and different originals can both find it free. The second has then
  changed its own original in the statement that meets the key, so that statement has no `ON CONFLICT`: it fails with `23505` and
  is rolled back as a whole. The next round finds the key and says `94`. The switch reads the name of the constraint, because any
  other `23505` would be a bug. That is no `lost_race` in the history of the second original, which nobody else has touched.
- **A `00` can come after the `0410`.** The approval is committed first and its `0110` goes out after that. An
  `0400` that commits in between is answered `00`, and the acquirer can read the `00` of its purchase, or a waiting copy its own,
  **after the `0410`**. The same gap is between reading a row for a late copy and answering it. Left open on purpose. The money
  is right: the advice is stored before the `0410`. Closing it would mean to hold the `0400` until the writer of another
  connection has sent the `0110`, and even then the two can cross in the network. So the rule is the acquirer's: **once it has sent
  an `0400`, the purchase is off, whatever it reads later.** It sends one only when it has given up on the answer or no longer
  wants the purchase.
- **An `0100` that is sent after the `0410` never gets `00` itself.** The first request can still be in hand then, with an approval
  that was committed before the reversal, and a copy would join it (section 33). So the handler of the `0400` takes the key of the
  original out of `RequestsInHand`, **after its commit and before the `0410`**. The copy then finds no entry and reads the row. Before
  the commit it would be wrong: the row could still be `FORWARDED`, and the copy would take it for left over and reverse a
  live purchase. For the same reason `12` and `94` take nothing out. Rejected: a second look at the row by each copy that has
  waited, which adds up to 6 s to its 25 s and so passes the 30 s of a connection without a free permit.
- **Events**, all `WARNING` but the last: `duplicate_request` (the key is known) and `key_reused` after it for another original,
  `reversal_mismatch`, `reversed_before_request`, `reversal_given_up` (with the rounds), `card_key_changed` (the row was made with
  other card keys, so nobody can compare: nothing is sent), `lost_race`, and `journal_failed`, an `ERROR`.
- **Any failed commit** sends nothing. The acquirer repeats the `0400`, as it must until it has an answer.

**Failure modes.**

- **The acquirer has `00` and the issuer has not reversed yet.** For as long as an outage lasts, the cardholder's money
  stays held. The row says `REVERSING`, and that can be counted.
- **An acquirer that never sends the `0400`.** An approval that it did not hear, because the answer or the commit's
  confirmation was lost, stays approved. The switch can't tell an answer that was read from one that was lost, so the
  acquirer has to repeat or reverse whatever it has no answer to. Rejected: a column "answer sent", which costs a second
  commit for each purchase and still does not show that anybody read it.

**Tests.** `ReversalHandlerTest` (T15): each row of the table, with journal, `saf`, `reversal` and history; `12`, `30` and
`94`; a refused row with an issuer STAN queues nothing; the `0400` before the `0100`, one after the other and at the same
time in both orders; the `0400` against an answer that arrives, forced in both orders; a copy of the `0400` after and
during the first; a copy of the `0100` after the `0410`, while the approval is still in hand and while the first still waits; a
refused or uncommitted `0400` leaves the first in hand; one key for two originals at once undoes only the first; nothing is sent and nothing is left if the last part of
a statement fails. `AcquirerHandlerTest`: the checks of step 1. `JournalTest`: a reversal for a row that has moved on stores
nothing, in every state. `RecoveryTest`: an approval, its `0400` and the `0420` with the authorization code.

**Open questions.** None.

## 33. Copies of a request

**Decision.** A copy of an `0100` is never forwarded. While the first is being worked on, the copy waits for the same
result; after that it is answered from the journal. Every copy gets an answer, on its own connection.

**Why.** An acquirer repeats a request because it did not hear the answer, often over a new connection. The first
connection may be dead, and so may the second, so both are answered. Rejected: the newest copy takes over the reply
and the first stays silent, which needs an owner for the reply and loses it with the newest connection; reading the
journal again and again until the row is final, which loads the database just when it is slow.

**Behaviour.** `RequestsInHand` maps an idempotency key to a future of its result: what the row says (code, authorization
code and what identifies its content), or none.

1. The handler adds its key **before** its first database call. If it is there already, this is a copy in flight.
2. **A copy in flight** waits for the future, 25 s at most, and gets the same code. No result, because a commit failed or a
   race was lost, means that the copy gets nothing either. It holds its connection's permit meanwhile, but no place
   in flight and no database connection.
3. The first completes the future **after** its commit and removes the entry in a `finally`. An `0400` removes it earlier, once it
   has undone the request (section 32). The copies that wait by then still get the result of the first.
4. **A copy after that** finds no entry, becomes the first itself, and its insert reports a duplicate. It then reads the
   row and answers by its state:

| State                                          | Answer to the copy                                                                                                                                       |
| ---------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `REFUSED`, `DECLINED`, `APPROVED`, `TIMED_OUT` | The code in the row, with the authorization code if there is one                                                                                         |
| `REVERSING`, `REVERSED`                        | `68`. Never `00` for a row that is read as reversed                                                                                                      |
| `FORWARDED`                                    | Nobody works on it (the entry would show it), so it is left over: to `TIMED_OUT` with an advice, then `68`. If that loses a race, read the row once more |

- **Same key, other content.** Card, amount, currency and processing code are compared with the first: with its request
  if that is still in hand, else with the row (the card by its hash). If one differs, it is not a copy but another
  purchase with a used STAN. It gets `94` with
  `event=key_reused`, and is never forwarded. In flight it waits for the first to be committed, and gets nothing if that
  fails: only a stored key makes sure that the refusal stays true.
- **The request at work need not be the first of its key.** It can be another purchase with a used STAN, and a true copy of
  the first may come while it is looked up. So the result says what the **row** holds, and everyone compares with that,
  the one at work included. Rejected: comparing with the request at work, which gives that true copy a `94`.
- **A row left over is finished by whoever finds it**, also by a request with other content, which then gets its `94`. The
  row needs its reversal either way, and the true copy may be waiting for the same result.
- **An `APPROVED` or `DECLINED` that nobody was told** (section 21, an unknown commit) needs nothing special. The copy gets
  the code of the row, and an `0400` reverses it.
- **A copy of an `0400`** needs no map, because nothing waits for an issuer. Section 32, step 2 answers it.
- **The map needs no eviction rule.** An entry belongs to a running handler, and the permits cap those at 64 for each of
  64 connections.

**Failure modes.**

- **An acquirer that repeats on the same connection** gets the same answer twice and has to drop the second.
- **A `94` for a reused STAN** can be taken for the answer to the first purchase if both have the same amount and
  RRN. That is the acquirer's fault to avoid; the card number that would tell them apart is not in an answer.
- **Rows made with other card keys** can't be compared (section 22). The switch sends nothing, `event=card_key_changed`, and
  leaves the row as it is.
- **A copy that waits its 25 s in vain** gets nothing, `event=copy_gave_up`. That needs a database that takes about 5 s for
  each reply and a lost race as well: insert, read, time out, history and read again can then take 30 s. Nothing is lost:
  the acquirer may ask again. Rejected: a longer wait, which would meet the 30 s of a connection without a free permit.

**Tests.** `RequestsInHandTest` (T14): the entry is gone after every kind of ending; a copy that comes while the first
finishes gets a result either way, forced in both orders. `AuthorizationHandlerTest` (T14): the entry comes before the
first database call; a copy in flight on the same and on another connection, one of which closes; a copy after each
state; a reused key in flight and after, and a true copy that meets one at work; a row left over, also when somebody
else ends it at that moment; a failed commit gives nothing to anyone; a connection full of copies holds up nobody; the
issuer gets the request once in every case. `AuthorizeEndToEndTest` (T14): requests sent twice over two connections.

**Open questions.** None.

## 34. Unfinished rows: after a crash and after a failed commit

**Decision.** A sweep looks every 10 s for rows that have been `FORWARDED` for more than 60 s, and times them out as
section 30 does. There is no separate recovery at the start.

**Why.** A crash is not the only thing that leaves such rows. A shutdown that interrupts handlers and an update that failed
do too, and the second needs no restart to happen. One mechanism for all is tested all the time. Rejected: recovery at the
start only, which leaves the second kind for ever; asking the issuer what became of the request, for which this
message subset has no message.

**Behaviour.** What can be unfinished, and who finishes it:

| Row                                         | Means                                       | Finished by                                       |
| ------------------------------------------- | ------------------------------------------- | ------------------------------------------------- |
| No row                                      | The insert did not commit. Nothing was sent | Nobody. A copy is handled as new                  |
| `FORWARDED`                                 | It may have reached the issuer              | The sweep, a copy (33) or an `0400` (32)          |
| `TIMED_OUT`, `REVERSING`                    | There is an advice, by the same commit      | The SAF worker (31). Nothing to do at a start     |
| `saf` `PENDING`, claimed                    | Sent or not, unknown                        | The SAF worker, when its pause is over (31, 36)   |
| `APPROVED`, `DECLINED`, and nobody was told | The commit worked, the answer was lost      | A copy or an `0400`. The switch can't see it (32) |

- **The sweep** changes at most 100 rows in one statement, oldest first, with `FOR UPDATE SKIP LOCKED`, and goes on at once
  if it found 100. Reason `recovered`, `event=recovered` with the count. The acquirer is told nothing: its connection
  is gone, or its handler has given up.
- **Index:** `journal_unfinished` on `(updated_at)`, only for `FORWARDED` rows, made by `V5`. It stays small, because nearly
  every row leaves that state within seconds.
- **60 s** is well over the 22 s that a handler can take. If it were ever too short, nothing breaks: the handler loses the
  compare-and-set and sends nothing.
- **An update that is still running on the server** when the sweep comes (section 21) holds the lock of its row, and
  `SKIP LOCKED` passes it by. If it commits, the row is no longer `FORWARDED`.
- **Thread.** One platform thread, `journal-sweep`. It starts with the switch, runs once at the start, and ends before the
  pool closes, or with it. A failure is logged as `journal_failed`, and the next run tries again; a fault in the thread is `event=bug`, and it
  goes on too, because nobody would start it again. An interrupt ends its pause but not a running statement. That takes
  milliseconds, and it waits for no row, so the stop waits 500 ms for it. If the database is slower, it logs
  `event=sweep_still_running` and goes on, and the close of the pool ends the statement.

**Failure modes.**

- **A purchase is reversed that never reached the issuer.** Harmless (section 31).
- **A row that was made with other card keys** (section 22) is timed out like any other, because the sweep doesn't read the card. The
  SAF worker can't: it logs `event=advice_unreadable` at each attempt, sends nothing and goes on with the others (section 31). The
  advice stays `PENDING` until the switch runs with the old keys again.
- **Two switches on one database.** Not supported. The compare-and-sets keep the rows right, but one could time out
  what the other waits for.
- **The clock jumps back.** Rows are found later by as much. If it jumps ahead, they are found too early, as above.

**Tests.** `RecoveryTest` (T15): the switch is stopped with requests in flight and started again: each gets one advice
and ends as `REVERSED`; an update that fails while the switch runs is finished without a restart; young rows are left
alone; more than 100 rows; the sweep against an answer that arrives, forced in both orders; a look that fails is repeated;
a stop while the statement runs.
`UnfinishedRowsTest` (T15): the statement itself, to the millisecond of the age; oldest first; a locked row is passed by; all or
none; the query uses its index. `ChaosTest` (T16): slow answers, copies and reversals at random, and the balances agree in the end.

**Open questions.** None.

## 35. When an issuer is up, and what happens while it is down

**Decision.** An issuer is **up** while its connection has answered an echo and has not gone silent since. Otherwise it is
**down**: its requests get `91` at once and its advices wait.

**Why.** An open connection says little. An issuer can accept and hang up, or accept and never answer, and each time it would
get up to 256 purchases that all end in a `68` and an advice. One question and one answer settle it. Rejected:

- A number of failed connects before an issuer counts as down. Without a connection nothing can be sent, so the answer is
  `91` from the first moment anyway.
- One echo with a longer limit. TCP loses nothing, but an issuer can lose a single answer. A quiet link sends 8,640 echoes a day, so
  one lost answer in a hundred would take it down about 86 times a day.
- Counting purchases that timed out. That would also catch an issuer that answers echoes and nothing else, but it stops all
  purchases because some are slow. See "Failure modes".
- The state in the database. It would be wrong after a crash and written at each change, and nobody in the switch reads it.

**Behaviour.**

- **Heard** means: a response that matched a waiting request, an advice or an echo. A late or a wrong answer does not count.
- **A new connection** sends an echo at once. The issuer is up when the first echo is answered, and only then does the link give
  places, to purchases and to the SAF worker alike.
- **An echo goes out when nothing was heard for 10 s,** whatever was sent. Rejected: asking when nothing was _sent_ for a while, as
  milestone 2 did. Under load that never happens, so a silent issuer would never be asked.
- **Three misses close the link.** If nothing is heard within 5 s of an echo, the next one goes out. When the third has had its
  5 s, the connection closes at once with the reason `SILENT`. So a silent issuer is down after **25 s**, and a new connection
  that answers nothing is given up after 15 s. Anything heard sets the count back to 0. Each miss needs its own 5 s, so a machine that
  slept can't count three at once.
- **Who does what.** The reader thread sees an answer first and makes the issuer up by itself, so no request waits for the link
  thread. The link thread counts the misses. An answer that comes just as the third is counted has lost: the link closes, its requests
  end without an answer, and the reversal covers what the issuer did.
- **At once and not in order,** as when an issuer ends its output (section 24): what waits for the writer must not go out any more,
  because its request has ended with a `68`.
- **Any of the last three echoes can be answered,** not only the latest. Otherwise an issuer that takes 7 s for an echo would
  never answer the right one.

| What happens                                   | Up or down | Requests in flight                  | New requests |
| ---------------------------------------------- | ---------- | ----------------------------------- | ------------ |
| The switch starts                              | Down       | None                                | `91`         |
| The first echo of a connection is answered     | Up         | None                                | Sent         |
| One or two echoes are missed                   | Still up   | Wait on, 10 s each                  | Sent         |
| The third echo is missed                       | Down       | End at once with `68` and an advice | `91`         |
| The connection ends for any other reason       | Down       | The same (section 24)               | `91`         |
| A connect fails, or its 15 s pass without echo | Still down | None                                | `91`         |

- **`91` needs no reversal.** The request takes no place, so its row starts as `REFUSED` with `91` and no `saf` row (section 27).
  If the link goes down between the place and the send, `send` says `NOT_SENT`, which gives the same end. If the request may
  have left, it is a lost link: `TIMED_OUT`, `68` and an advice. A copy of a request that got `91` gets `91` again, also when the issuer
  is back (section 33): the acquirer tries again with a new trace number.
- **SAF claims nothing for an issuer that is down,** because the worker takes its place before it claims (section 31). So no attempt
  is counted, however long the outage is. When the issuer is up, the worker sees it within its pause of 1 s.
- **Pauses between connects** are 1, 2, 4 and then 8 s, each made longer at random by up to 25%. They start again at 1 s once an
  issuer has been up for 30 s. The time starts when the old connection has closed. It is never below 1 s, because section 31 needs
  that second. An issuer that comes back is so noticed within about 10 s, or 13 s if a connect hangs. Rejected: pauses of up to a
  minute, which would refuse good purchases that much longer to save a few connects.
- **In memory only.** After a restart every issuer is down until its first echo is answered. The advices are in the database.
- **Log.** `event=issuer_up` at `INFO`. `event=issuer_down` at `WARNING`, with `reason=silent` or `link_lost`, only if the issuer was
  up, so an outage is one pair of lines. The link thread writes both, so they can't change places. A fault of that thread closes the
  connection and is an outage too, with `reason=bug`. The metrics of section 46 change with these lines. A shutdown is no outage and writes
  no `issuer_down`. `link_up` is `DEBUG`, and so is `link_pause` with the length of each pause. A connection that ends before it was up
  counts as a failed connect, with the reason of its end as the `error`: a `WARNING` for the first, `DEBUG` for those that follow until
  the issuer is up.

**Failure modes.**

- **The 25 s before a silent issuer is down.** Its 256 places fill up to three times, so up to 768 purchases can end with `68` and
  leave an advice. After that there are no more.
- **An issuer that answers echoes but no purchases** stays up. It costs at most 256 places at a time, and the others are not
  touched. The log shows `issuer_timeout` for each. Named, not solved: the switch can't tell it from a slow one.
- **An issuer that comes and goes.** The pauses grow until it stays up for 30 s, so it gets a new chance every 10 s at most.
- **All links down at once** is usually the switch's own network. Nothing special happens: all requests get `91`.

**Tests.** `IssuerLinkTest` (T20), against a scripted issuer: no place before the first echo is answered; a silent issuer under
constant sending goes down after three misses; one answer between them sets the count back; an answer to the first of three
echoes counts; a wrong and a late answer do not; an answer that loses against the third miss; a silent issuer is left at once and
not in order; an issuer that hangs up 100 times never counts as up and costs no place. `ReconnectPausesTest` (T20): the pauses grow,
stay within their limits and start again. `InFlightTest` (T20): the first answer and the end of the connection in both orders.
`AuthorizationHandlerTest` (T20): `91`, `REFUSED` and no `saf` row while down; `68` and an advice for what was in flight.
`SafWorkerTest` (T20): `attempts` stays as it is during an outage. `OutageTest` (T22, section 29): under load, `91` while the
issuer is down, no attempt counted, also over a restart, and nothing sent to an issuer that has answered no echo.

**Open questions.** None. Milestone 5 measures whether 25 s is right under load. The console reads the state of
each issuer and past outages from metrics of the switch (section 46).

## 36. Back-off, the retry cap and dead letters

**Decision.** The pause between two attempts of an advice doubles from 30 s to 30 min. After an issuer has **refused** an advice 10
times, it becomes a `DEAD_LETTER`: the switch stops and a person has to act. Silence or a lost link never leads to one. Built in T21.

**Why.** An advice is money that an issuer may hold, so giving one up needs a reason, and only the issuer can give it. A code other
than `00` or `94` says that it has read the advice and will not do it. Silence says nothing. Rejected:

- Counting attempts without an answer too. A silent issuer counts as up for its first 25 s, so a few outages could turn good advices
  into dead letters, which someone has to put back by hand.
- No cap. An advice that is refused for good is then never seen by anyone.
- A dead letter at once for codes that look final, such as `12`, `14` or `30`. A fault at the issuer can cause them too, and it
  may be repaired within the hour.

**Behaviour.**

- **`V6__dead_letters.sql`** adds the state `DEAD_LETTER` and the column `refusals` (`integer`, 0 at first, never above `attempts`).
  Advices from before start with 0.
  A dead letter has the code of its last refusal in `response_code`, never `00` or `94`.
- **The back-off is in the claim** (section 31), so it is committed before the send and needs no second statement. The column stays
  the lease too: the shortest pause is the lease of 30 s, and chance only makes a pause longer. An attempt with its commits takes
  28 s at most.

```sql
next_attempt_at = ? + make_interval(secs => least(? * power(2, least(s.attempts, 20)), ?) * ?)
-- now, 30, 1800, and a random factor from 1.0 to 1.25; attempts as it was before this claim
```

| Attempt | Pause after it | Time since the first attempt, without the random part |
| ------- | -------------- | ----------------------------------------------------- |
| 1       | 30 s           | 0                                                     |
| 2       | 1 min          | 30 s                                                  |
| 3       | 2 min          | 1.5 min                                               |
| 4       | 4 min          | 3.5 min                                               |
| 5       | 8 min          | 7.5 min                                               |
| 6       | 16 min         | 15.5 min                                              |
| 7       | 30 min         | 31.5 min                                              |
| 8, 9    | 30 min each    | about 1 h, 1.5 h                                      |
| 10      | 30 min         | about 2 h, or 2.5 h with the longest random parts     |

- **The random part** keeps advices that failed together from coming back together. Tests pass their own source for it.
- **What counts:**

| Result of an attempt                        | `attempts` | `refusals` | Then                                           |
| ------------------------------------------- | ---------- | ---------- | ---------------------------------------------- |
| `0430` with `00` or `94`                    | +1         | Same       | `DONE`                                         |
| `0430` with another code of section 10      | +1         | +1         | Again after the pause; the 10th: `DEAD_LETTER` |
| `0430` that is not valid (failure modes)    | +1         | Same       | Again after the pause, without an end          |
| No answer, link lost, not sent, STAN in use | +1         | Same       | Again after the pause, without an end          |
| The card can't be read                      | +1         | Same       | Again after the pause, without an end          |
| The switch dies after the claim             | +1         | Same       | Again after the pause, without an end          |
| The issuer is down (section 35)             | Same       | Same       | Not claimed                                    |

- **A refusal is one statement:** it locks the journal row first, as `finish` does, then changes the `saf` row and adds the history
  row `advice_refused` or `dead_letter`. It changes nothing unless the row is `PENDING` with the `attempts` of this claim. If the commit
  fails, the refusal may not be counted, and the issuer is asked once more. No row back means a lost race: the history gets a
  `lost_race` event.

```sql
WITH held AS (
  SELECT s.id FROM saf s JOIN journal j ON j.id = s.journal_id WHERE s.id = ? FOR UPDATE OF j),
refused AS (
  UPDATE saf s SET refusals = s.refusals + 1, updated_at = ?,
    state = CASE WHEN s.refusals + 1 >= ? THEN 'DEAD_LETTER' ELSE s.state END,
    response_code = CASE WHEN s.refusals + 1 >= ? THEN ? END
  FROM held WHERE s.id = held.id AND s.state = 'PENDING' AND s.attempts = ?
  RETURNING s.journal_id, s.state, s.refusals),
noted AS (
  INSERT INTO journal_event (journal_id, at, event, detail)
  SELECT journal_id, ?, CASE state WHEN 'DEAD_LETTER' THEN 'dead_letter' ELSE 'advice_refused' END,
    'refusal ' || refusals || ' with ' || ? FROM refused)
SELECT state, refusals FROM refused
```

- **The journal row does not change.** It stays `TIMED_OUT` or `REVERSING`, because that is still true: the money may be held.
  Rejected: a state of its own in the journal, which every statement there would have to know. The acquirer has its `68` or its
  `0410`, and later copies get the same answers as before.
- **What an operator sees:** `event=dead_letter` at `ERROR` with the issuer, the `saf` row, the journal row (`id`), the number of
  refusals and the last code, after the `event=advice_refused` that every refusal gets; the history of the authorization; the count
  as a metric (section 39), with an alert (section 40); and this list.

```sql
SELECT s.journal_id, s.issuer_id, s.refusals, s.response_code, s.updated_at,
  j.state, j.pan_masked, j.amount, j.currency
FROM saf s JOIN journal j ON j.id = s.journal_id
WHERE s.state = 'DEAD_LETTER' ORDER BY s.updated_at;
```

- **One worker for each issuer stays.** An advice took 10 s each only while an issuer was silent, and such an issuer is now down after
  25 s. More workers would need more places in flight and a rule for their number, for a case that has gone. Milestone 5 measures.
- **A database that is down** is one line and not one for each worker. The first claim that fails is an `ERROR`, as today. Until
  a claim succeeds again, those of all workers are `DEBUG`; then `event=claims_work_again` says how many failed. The sweep still logs
  its failure every 10 s, so the log shows that it goes on.

**Failure modes.**

- **An issuer that answers echoes and purchases but never an advice.** The advice is repeated every 30 to 37.5 min without an
  end, and never becomes a dead letter. Each attempt is a `WARNING` with its number. The age of the oldest advice is a metric
  (section 39), and T26 adds an alert on it.
- **A refusal with a code that the switch does not know,** such as `57`. Section 10 has 11 codes, and a response with any other is not
  valid (section 14). It is dropped with `event=invalid_response`, so the attempt ends as one without an answer: no refusal is
  counted, and the advice is repeated as in the case above. The age of the oldest advice shows this one too.
- **An issuer that refuses everything for over two hours,** for example with `96` while its own database is down. That is a real answer,
  so its advices become dead letters. Each needs a `requeue`.
- **A dead letter without its `ERROR` line.** If the last refusal commits but the reply is lost, or the switch dies right after it, the
  log has the last `event=advice_refused` and at most `event=journal_failed step=refuse_advice`. The row, the history and the list above are right. The metric of section 39 counts the
  rows, so it shows such a one too.
- **A late refusal of an earlier attempt** counts for the attempt that waits, because all have the same fields 7 and 11. It would have to
  be later than a whole pause. The worst end is a dead letter for an advice that was confirmed; a `requeue` gets a `00` or `94` then.
- **An advice waits after its fault is repaired,** up to 37.5 min. After an outage this is rare, as waiting for an issuer that is
  down counts no attempt.
- **A clock that jumped ahead and back** leaves an advice due late by as much. The back-off does not add to it. Named, not solved: it
  needs a clock that is wrong by minutes.
- **Other card keys** (section 22) stop an advice until the switch runs with the old ones, and up to 37.5 min longer. It is no
  dead letter: one start with wrong keys would make one of every advice.

**Tests.** `MigrationTest` (T21): each new constraint. `SafStoreTest` (T21): the pause after each attempt, with the smallest and the
largest random part, never below the lease; the 10th refusal and not the 9th; an attempt that is not the current one counts
nothing; the claim still uses `saf_due`; a dead letter is not claimed. `SafWorkerTest` (T21): each row of the table above; a dead
letter does not hold up the next advice; a code that the switch does not know counts no refusal (T23); one `ERROR` line for several workers without a database. `OutageTest` (T22): no dead letter
after an outage, and the queue drains to zero. Over 10 seeds on 16 CPUs and 10 on 2, with the issuer of section 29 and the load
still running, the queue was empty 1.1 to 3.6 s after the issuer came back from `refuse` or `hang-up` (3 to 12 advices waiting),
and 12.8 to 14.2 s after `silent` (55 to 61 advices). That is one worker at about one advice each 200 ms. These are figures of a
test, not load numbers.

**Open questions.** None.

## 37. `requeue`: putting a dead letter back

**Decision.** `switch requeue <id>` puts one dead letter back in the queue. It is a short run of the switch program that changes the
row in the database, and it is safe beside a running switch. Built in T21.

**Why.** After a repair at the issuer, someone has to say "try again", and that should leave a trace. Rejected: a port on the
switch for such commands, which is a new way in that needs a login; `UPDATE` by hand, which forgets the check of the state and the
history; putting dead letters back at each start, which hides them.

**Behaviour.**

- **`<id>`** is the `id` of the journal row, as in `event=dead_letter` and in the list of section 36. One for each run. It has at most 11
  digits. No journal gets that far, and a card number has 12 or more: one typed by mistake is refused before the database or its driver,
  which log values at their finest levels, can see it.
- **Who runs it:** whoever has `DB_URL`, `DB_USER` and `DB_PASSWORD`. The card keys are not needed, and there is no other login. The
  console only shows the command (milestone 7).
- **What it does** is one statement, which locks the journal row first. The advice is due at once. Its `refusals` start again at 0 and
  its `attempts` at 1, so the pauses start again too and the next message is still an `0421`. `1` and not `0`, because the
  issuer has seen this advice before. The history keeps the old numbers.

```sql
WITH held AS (
  SELECT s.id FROM saf s JOIN journal j ON j.id = s.journal_id WHERE j.id = ? FOR UPDATE OF j),
back AS (
  UPDATE saf s SET state = 'PENDING', attempts = 1, refusals = 0, response_code = NULL,
    next_attempt_at = ?, updated_at = ?
  FROM held WHERE s.id = held.id AND s.state = 'DEAD_LETTER'
  RETURNING s.journal_id, old.attempts, old.refusals, old.response_code)
INSERT INTO journal_event (journal_id, at, event, detail)
SELECT journal_id, ?, 'requeued', 'after ' || attempts || ' attempts and ' || refusals
  || ' refusals, the last with ' || response_code FROM back
```

- **Safe beside a running switch.** No worker holds a dead letter: it became one at the end of an attempt. The worker finds the
  row within 1 s if the issuer is up. If no switch runs, the next one sends it. Of two runs at once, one changes nothing.
  If the 10th refusal commits while the command waits for the journal row, its statement does not see it, so it runs a second time.
  If another run was first with that one, the command says what it left: `PENDING`, or `DONE` if the issuer was quick.
- **It never migrates.** It opens one connection with the limits of section 23, without the pool and without Flyway. A command that
  is newer than the running switch must not change the tables under it. If a column is missing, it ends with exit code 2.
- **Exit codes** as in section 16: `0` queued again; `1` not a dead letter, and it says what it found (`PENDING`, `DONE` or no
  advice); `2` wrong arguments, or the database can't be used. An unknown commit is `2`, with the advice to run it again.
  It is unknown unless the server itself reported the error and is not one that may be stopping (SQLStates
  `08`, `53`, `57P` and `58`).
- **The argument is not repeated** if it can't be read or finds no row, as it could be a card number (section 29).

**Failure modes.**

- **The issuer still refuses it.** After 10 more refusals, about two hours, it is a dead letter again.
- **Another clock.** The time of the command's machine says when the advice is due. If it is ahead of the switch's, the advice waits that
  much longer.
- **Many dead letters** need one run each. A loop over the list of section 36 does it. A command for a whole issuer is left out until
  someone needs it.

**Tests.** `RequeueTest` (T21): a dead letter is sent again as an `0421` by a switch that is running, and ends as `DONE`;
`PENDING`, `DONE` and an unknown id change nothing and give `1`; two at once; a history row; nothing is migrated in an empty
or an older database; an advice that becomes a dead letter while the command waits, and one that another run puts back first (T23); an unknown outcome; the argument is never printed. `SwitchMainTest` (T21): the arguments and the exit codes.

**Open questions.** None.

## 38. Load mode of the acquirer simulator

**Decision.** `acquirer-sim load` sends purchases on a fixed schedule over several connections, without waiting for the answers, and
measures each latency from the time the request was due, not from when it was sent. The figures go into an HdrHistogram.

**Why.** A generator that waits for an answer before it sends the next one slows down when the switch does, so a stall of a second
shows as one slow request. The requests that should have been sent in that second are what a real customer would have waited for.
This is called coordinated omission. Rejected: one thread for each request at its time, which needs no schedule but has no cap and
many writers on one socket; a tool such as JMeter or Gatling, which does not speak ISO 8583 with this framing; percentiles
computed by hand.

**Behaviour.**

- `acquirer-sim load --bin <bin> --connections <n> --tps <n> --duration-s <n> [--warmup-s 0] [--histogram-out <file>]
[--host 127.0.0.1] [--port 8583] [--cards 100] [--seed 1] [--amount 1000] [--timeout-ms 20000]`
- `--connections` is 1 to 64, as many as the switch takes. `--tps` is 1 to 100,000 over all connections. `--duration-s` is 1 to
  3,600 and `--warmup-s` 0 to 3,600. Cards, seed, amount, timeout and host are as for `authorize` (section 29).
- **Schedule.** The requests are numbered from 0 over all connections. Request `n` is due `n / tps` seconds after the start, and
  connection `c` of `C` sends `c`, `c + C` and so on. So the connections take turns and do not send at the same instant. A sender
  that is late sends at once. The schedule never moves.
- **Latency** is the time of the answer minus the time the request was due. The timeout counts from the send, since it is about the
  switch, not about the plan.
- **Numbers.** The retrieval reference is `n + 1`, as in `authorize`, so the issuer's random choices repeat. The trace numbers
  start from the clock and are counted over all connections, so none repeats within a second. Above 1,000 requests/s they are used faster
  than the milliseconds go by, so the next run can start among them. That does harm only if both runs send in the same second.
- **Warm-up.** The requests due in the first `--warmup-s` seconds are sent like the others. Of them the report gives only how many
  were planned and answered. `unmatched` alone counts the whole run, since such a message belongs to no request.
- **Cap.** At most 1,000 requests of a connection wait for an answer. At the cap the sender waits, and its requests go out late;
  their latency still counts from the plan. The switch takes 64 in hand on a connection and leaves the rest in the socket
  (section 27), so the cap is reached only if the switch is far behind.
- **End.** Nothing is sent later than the planned end plus the answer timeout; what is left is `not-sent`. The run ends when every
  sender has ended and nothing waits for an answer.
- **Threads.** For each connection a platform thread sends, and a virtual thread reads (lesson L14). The main thread looks every
  10 ms for answers that are too late and for a write that does not end.
- **Histogram.** Latencies are recorded in nanoseconds with three significant digits. `--histogram-out` writes one histogram of the
  measured part in HdrHistogram's log format, which `HistogramLogReader` and `HistogramLogProcessor` read. The file is opened,
  and so emptied, after the connections stand and before the first request. Its name, not its folders, may not hold 12 or more digits in a row, and the path is never printed.
- **Exit codes.** `0` every planned request got an answer, warm-up included, whatever its code; `1` one did not, or the file
  could not be written; `2` wrong arguments, no connection, or the file could not be opened.

```
connected 127.0.0.1:8583 over 8 connections
load: 500 requests/s for 60 s after 10 s of warm-up
warm-up: planned=5000 answered=5000
planned=30000 sent=30000 answered=30000 unmatched=0
no answer: timeout=0 connection-lost=0 not-sent=0
codes: 00=30000
reached 500.0 answers/s over 60.0 s
latency ms from the planned send time (30000 answered, 0 without an answer and not in these figures): p50=... p90=... p99=... p99.9=... max=...
send lag ms: p99=... max=...; longest write ms=...; requests that waited for a place: 0
load ok
```

The lines above show the form; the numbers are made up.

- **Reading it.** Only answered requests are in the percentiles, and the line says how many are not. `reached` is the answers divided
  by the measured time, printed beside it, which is longer than planned if answers went on coming after it: one late answer lengthens
  it too. `send lag` is the time the write began minus the due time. A request "waited for a place" if it was due before the cap let
  it go. Above 10 ms at the 99th percentile the report warns: the rate was not steady. If no request waited for a place and no write
  was long, the generator was late and not the switch.
- **A write that does not return** within 30 s closes its connection, as the switch does after 30 s without room on one
  (section 19). A lost connection is not opened again; its requests count as `connection-lost` and `not-sent`, and the others go on.

**Why HdrHistogram** (`org.hdrhistogram:HdrHistogram`, only in `acquirer-sim`). It keeps every value of a long run in a few hundred
kilobytes with a fixed relative error, so a percentile far in the tail is as good as the median, and it writes a format that other
tools read. The JDK has no histogram; keeping every value and sorting would grow with the run, and a fixed set of buckets written
here would have to be chosen before the latencies are known. Rejected: Micrometer, whose use is the metrics of the switch (T25).

**What limits a run besides the switch.**

- The cards of `issuer-sim` hold 1,000,000 each. With 100 cards and an amount of 1,000, 100,000 requests are approved and the rest get
  `51`. A long run takes `--amount 1`.
- An issuer takes 256 requests at once (section 25). With the 20 ms of `issuer-sim` that is about 12,800 a second; above it the
  switch answers `91`.
- The wait for PostgreSQL's log, 30 database connections (section 23) and the machine itself: `BENCHMARKS.md` has the figures.

**Failure modes.**

- **The generator and the switch share a machine.** It takes processor time from what it measures. A figure for the outside comes from
  the run of T33, with its machine written beside it.
- **A connection with nothing to send for 120 s** is closed by the switch. At 1 request a second over 64 connections each sends every
  64 s, so it can't happen within these limits.
- **An answer after its timeout** counts as `timeout`, and as `unmatched` if the timeout was already counted.
- **The process is stopped** with Ctrl+C: there is no report and the file is empty.

**Tests.** `LoadClientTest` (T24), against a fake switch: a switch that takes a second over one request shows that second in the
percentiles, with a time that the test moves; answers in another order, lost, unmatched; a connection that closes; the cap and the
last send; a write that does not end; numbering and warm-up; the histogram file, also one that opens and then can't be written (T35);
arguments and exit codes. `LoadEndToEndTest`
(T24): the real switch answers every planned request and has its row.

**Open questions.** None.

## 39. Metrics

**Decision.** The switch counts with Micrometer and serves the result as Prometheus text on `GET /metrics`, on the JDK's HTTP server,
on an address and port of its own (`--metrics-bind`, `--metrics-port`; loopback and 9464). The queue of reversal advices is counted
from the database, by a thread of its own at intervals. Built in T25; the four of an issuer in T37a.

**Why.** Milestone 5 measures the switch, and T26 puts alerts on it. Two states never end by themselves and show nowhere else: an
advice that is never answered, or refused with a code the switch does not know, never becomes a dead letter (section 36). Rejected:

- Counting the queue in memory. A restart would start it at 0, and `requeue` changes it from another process.
- Reading the queue when a scrape asks. A scrape would then wait for the database, and whoever can reach the port could add load to it.
- A log line for Prometheus to be made from, or our own text format. Histograms are easy to get wrong.
- The HTTP server on the acquirer port. That port speaks ISO 8583, and its limit on connections is for acquirers.

**Why Micrometer** (`io.micrometer:micrometer-registry-prometheus`, only in `switch`). It has counters and histograms that many
threads record into without a lock, and writes the format of Prometheus. The JDK has neither. HikariCP can publish its pool to it
directly. With it come the Prometheus client, `micrometer-core` and three small libraries of theirs.

**Behaviour.**

| Name (as scraped)                             | Labels            | What                                                                                                     |
| --------------------------------------------- | ----------------- | -------------------------------------------------------------------------------------------------------- |
| `switch_authorizations_seconds` (histogram)   | `rc`              | Each `0100` that reached a handler, by the code of its answer, `none` without one. Its count is the rate |
| `switch_in_flight`                            | `issuer`          | Places of the issuer taken by purchases now                                                              |
| `switch_issuer_up`                            | `issuer`          | 1 or 0, as `issuer_up` and `issuer_down` are logged (T37a, rules in section 46)                          |
| `switch_issuer_state_since_timestamp_seconds` | `issuer`          | When that last changed; the start of the switch before                                                   |
| `switch_issuer_last_heard_timestamp_seconds`  | `issuer`          | When a response last matched; `NaN` before the first                                                     |
| `switch_issuer_answer_seconds` (histogram)    | `issuer`          | From the send of a purchase to its answer                                                                |
| `switch_answer_timeouts_total`                | `issuer`, `kind`  | Sent, and no answer in time; `kind` is `authorization` or `reversal_advice`                              |
| `switch_reversal_advices`                     | `issuer`, `state` | Rows of `saf`; `state` is `pending` or `dead_letter`                                                     |
| `switch_reversal_advice_oldest_age_seconds`   | `issuer`          | Now less the `created_at` of the oldest `PENDING` advice; 0 with none                                    |
| `switch_advice_refusals_total`                | `issuer`          | Answers to an advice with a code other than `00` or `94`                                                 |
| `switch_queue_read_failures_total`            |                   | Reads of the queue that gave nothing                                                                     |
| `switch_connections_refused_total`            | `reason="cap"`    | Connections closed at once on the acquirer port                                                          |
| `hikaricp_connections_*`                      | `pool="journal"`  | HikariCP's own: in use, idle, waited for, timed out waiting, and how long taking one and using it took   |

- **The latency** starts when the handler has the message and ends when its answer is decided. It holds the database steps and the wait for
  the issuer, or for the first request if this is a copy. It does not hold the reader's checks, the wait for one of the 64 permits of a
  connection (section 27) or the outbound queue. A load run (section 38) sees those too. Its buckets end at 1, 2, 5, 10, 25, 50, 100,
  250 and 500 ms and at 1, 2.5, 5, 10, 15 and 25 s.
- **Not counted as an authorization:** what the reader thread answers by itself, such as a `30` for a message that is not valid, and an `0400`.
- **A label** is a response code, an issuer ID (the table allows `[A-Z0-9_]{1,20}`, at most 64 rows) or a fixed word. Nothing that a peer
  sends becomes a label, so no card number can, and the number of series is fixed at the start.
- **The message path** gains one timer around the handler, one around the wait for the issuer, and the time of each match: no database call and no lock of ours. The parts keep plain
  counters (`LongAdder`) and the registry reads them when it is scraped.
- **The queue** is read by the thread `metrics-queue`: one statement, 10 s after the last one ended, with a connection of the pool and the
  limits of section 23. `V7__index_open_advices.sql` adds `saf_open` on `(issuer_id, state, created_at)` for the rows that are not `DONE`,
  so the finished ones, which stay for good, are not read.
- **After a read that failed,** and before the first one, the values of the queue are `NaN`, not the old ones: an old 0 would look like a queue
  that is doing well. The first failure of an outage is a `WARNING` (`event=journal_failed step=read_queue`), the rest are `DEBUG`.
- **The age** is taken at the scrape from the time that was read, so it goes on growing between reads. It is of the advice, not of one
  attempt: after a `requeue` it is as old as the money has been held.
- **Every count but those of the queue starts at 0 with the process.** Prometheus expects that of a counter.
- **The endpoint** answers `GET /metrics` only: another path is `404`, another method `405`. There is no authentication, which is why it
  listens on the loopback address unless told otherwise. A port that is taken stops the start with exit code 2, as the acquirer port does.
- **Order.** It opens after the sweep and before the acquirer port, and closes after that port has drained, with the other parts.

| Limit (set on the JDK's server or its own)            | Value                                       | When it is hit               |
| ----------------------------------------------------- | ------------------------------------------- | ---------------------------- |
| Connections (`jdk.httpserver.maxConnections`)         | 16                                          | A new one is closed at once  |
| Time to send the request (`maxReqTime`)               | 5 s                                         | Closed, within a second more |
| A new connection that sends nothing (`clockTick` 1 s) | 5 s                                         | Closed, within a second more |
| Idle after an answer (the JDK's default)              | 30 s                                        | Closed, within a second more |
| Time to take the answer (`maxRspTime`)                | 10 s                                        | Closed, within a second more |
| Request headers                                       | 50, and 8 KiB                               | Refused                      |
| Threads                                               | 1 virtual thread for each request under way | Capped by the connections    |
| Pause between reads of the queue                      | 10 s                                        | The next read                |
| Stop: wait for the reader thread; for the requests    | 500 ms each                                 | Left behind, or `event=bug`  |

The JDK reads those properties once, when the first server of the process is made, so `MetricsServer` sets them before it makes one. A
`-D` on the command line wins.

**Failure modes.**

- **A caller that holds all 16 connections** keeps Prometheus out for as long as it goes on. The switch itself is not affected.
- **A database that is down** turns the queue's values into `NaN`. An alert on the age alone would then be silent, so T26 also needs one on
  the failed reads.
- **An issuer added to the table** while the switch runs has no series until a restart, as it has no link either (section 24).
- **The age follows the clock of the switch.** A clock set back gives 0 and not less than that.
- **A scrape at shutdown** may be cut off.

**Tests.** `MetricsTest` (T25), over HTTP against the whole switch with a scripted issuer: each value changes when the thing happens; the
age with a moved clock; dead letters after a restart; `NaN` when the table can't be read; the port taken; no card number in the text.
`MetricsServerTest`: paths and methods, a request that does not end, a caller that does not read, the cap, too many and too
large headers (T35), the port taken.
`AdviceQueueMonitorTest`, `SwitchMetricsTest`, `InFlightTest`; `SafStoreTest`: the statement, and that it uses `saf_open`.

**Open questions.** None.

## 40. Prometheus, the dashboard and the alerts

**Decision.** `docker compose up` starts Prometheus and Grafana with the rest (section 41). Prometheus scrapes the
switch every 5 s and evaluates four alert rules, Grafana shows one dashboard, and all of it is in `monitoring/`. No alert
is sent anywhere: it shows at `127.0.0.1:9090/alerts` and on the dashboard. Built in T26.

**Why.** Two states of the switch never end by themselves (section 39), and a person has to hear of them. Rejected:

- Alertmanager. There is nobody to send to from a laptop, and it would be one more thing to set up and to test.
- Grafana's own alerts. `promtool` can test Prometheus rules as files; a rule kept in Grafana has no such test.
- Alerts on log lines. There is no log store, and each state has a metric.
- A dashboard made by clicking. It would live in Grafana's database and not in the repository.

**Behaviour.**

| Alert                         | Fires when                                                                  | Why this threshold                                                        |
| ----------------------------- | --------------------------------------------------------------------------- | ------------------------------------------------------------------------- |
| `SwitchDeadLetter`            | `switch_reversal_advices{state="dead_letter"} > 0`, at once                 | One is money that only a person can settle (section 36)                   |
| `SwitchReversalAdviceOld`     | The oldest pending advice is older than 3600 s                              | A healthy one waits up to 37.5 min between attempts                       |
| `SwitchAdviceQueueUnreadable` | For 2 min: the age is `NaN`, or more than 5 reads failed in the last 10 min | A restart gives `NaN` for a moment; a database that flaps gives no `NaN`  |
| `SwitchNotScraped`            | `up{job="switch"} == 0` for 1 min                                           | A restart is over by then. Without a scrape the others have no fresh data |

- **`NaN` matches no `>`**, so while the queue can't be read the first two alerts are silent, and the third says so. Its test for `NaN`
  is `x != x`.
- **Each alert names what to do** in its `description`.
- **The dashboard** (`monitoring/grafana/dashboards/switch.json`) has the scrape, dead letters, the oldest advice, the firing alerts,
  authorizations by response code, latency (p50, p95, p99), purchases in flight, answer timeouts, the queue, its age, refusals and
  failed reads, the database pool, refused connections, which issuers are up, and the answer time of each (p50, p99). The four figures at the top are those of now, and one that can't be read shows `unknown`, not a number. It is changed in
  the file: Grafana can't save over it.
- **Versions.** Prometheus 3.13.7, the older line that still gets fixes, and Grafana 13.4.1, both pinned in `compose.yaml`.
- **Addresses.** Both ports are on 127.0.0.1 only. `prometheus.yml` scrapes the service `switch:9464`. For a switch that runs on the
  host, `PROMETHEUS_CONFIG=prometheus.host.yml` mounts the other file, which scrapes `host.docker.internal:9464`. With Docker Desktop
  on Windows this works while the switch listens on 127.0.0.1, so `--metrics-bind` stays as it is. Rejected: both targets in one file,
  as the one that is not running would keep `SwitchNotScraped` firing.
- **Password.** Grafana's `admin` takes it from `GRAFANA_ADMIN_PASSWORD`. Without one the container stops, as Grafana would else keep
  its default. It is not a required variable of the file, or `docker compose up` for the database alone would need it too.
- **Data.** Prometheus keeps its series in a volume for 15 days, its default. Grafana keeps nothing that is not in the repository, so a
  password set in the browser lasts until its container is made again.

**Failure modes.**

- **Any container on this machine can read the metrics,** loopback bind or not: Docker Desktop passes it through. They hold no card number.
- **On Linux** `host.docker.internal` is the gateway of the Docker network, which a switch on 127.0.0.1 does not hear. It needs
  `--metrics-bind` with that address, or the switch in its container. Not tried here.
- **A dead letter or an old advice is silent while the database is down** and fires again afterwards. `SwitchAdviceQueueUnreadable` is
  what stands for them meanwhile.
- **`SwitchAdviceQueueUnreadable` ends late,** up to 10 min after the database is back, as the failed reads stay in the window.
- **After a `requeue`** `SwitchReversalAdviceOld` fires until the issuer confirms, as the age is that of the advice (section 39).
- **A switch that is stopped on purpose** raises `SwitchNotScraped` for as long as Prometheus runs.
- **Prometheus or Docker down** means no alert at all, and nothing says so. Named, not solved.

**Tests.** `MonitoringTest` (T26): `promtool check config` and `promtool test rules` with the Prometheus of `compose.yaml`, on
`monitoring/alerts.test.yml`, where each alert fires on its series and is quiet just below; every `switch_` and `hikaricp_` name of the
rules and the dashboard is one a running switch serves; the scraped port of both files is the switch's default. Run by hand in T26 against the real
switch and simulators: the target up, all 13 panels with data under load, and each of the four alerts firing (the two on the queue's
rows set by hand in the database). `SafStoreTest`: the claim that a stop cuts off (section 31).

**Open questions.** None.

## 41. One `docker compose up`

**Decision.** `compose.yaml` starts the whole system: PostgreSQL, the switch, two issuers, Prometheus, Grafana and the
ops console. It builds the programs and the console from the source in a `Dockerfile`, so a clone needs Docker and nothing
else. Built in T31, the console added in T42.

**Why.** A reader of a public repository tries it only if that is one step. Rejected:

- Jib or another build plugin. It needs a JDK on the host, and a plain `Dockerfile` can be read by anyone.
- Published images. That needs a registry and a release, and the code shown would not be the code run.
- Keys made by a service at the first start and kept in a volume. It saves a step, but secrets then come from a third
  place beside the environment and `.env`, and removing the volume loses the key of every stored card number.
- A second migration tool, such as the Flyway image, to make the tables before the switch starts. `switch migrate`
  (section 23) is the same code the switch runs.

**Behaviour.**

From the root of a fresh clone, in PowerShell or a Linux shell:

```
docker run --rm -v "${PWD}:/repo" postgres:18.7-alpine3.24 sh /repo/demo/make-env.sh /repo/.env
docker compose up -d --wait
docker compose run --rm acquirer-sim authorize --host switch --bin 99000101
docker compose run --rm acquirer-sim authorize --host switch --bin 99000201
```

- **Settings.** The first line writes `.env` with new random test keys and passwords. It refuses a file that exists, and
  git ignores it. The environment wins over the file. Without `DB_USER` and `DB_PASSWORD` Compose stops and names the
  script; without the card keys the switch stops and names the variable; without `GRAFANA_ADMIN_PASSWORD` Grafana stops;
  without `CONSOLE_DB_PASSWORD` `console-user` stops, `admin` is not started and `up --wait` ends with an error, but the
  switch runs.
  Only the first two are required by the file itself, so that `docker compose up -d --wait postgres` needs no more.
- **Order.** `postgres` healthy, then `migrate` makes the tables, then `seed` runs `demo/routes.sql` and
  `demo/compose-hosts.sql` in one transaction, which points the two issuers at their services, then the switch starts and reads them.
  `console-user` runs `admin/db/console-reader.sql` beside `seed` (section 47).
  These three end with 0 and run again at each `up`, which changes nothing. `admin` starts after `console-user` has ended
  and Prometheus is ready.
- **Each service that ends is waited for,** as `up --wait` takes a container that has ended, also with 0, for a failure unless
  another service waits for its end (lesson L63). `admin` waits for `console-user`; the switch did until T42, without needing it.
- **Health.** The switch is healthy when it listens on 8583 and 9464, an issuer when it listens on its port, `admin` when it
  listens on 8080. No check opens a connection. A purchase right after `up` can still get `91` for the moment until the first echo of an
  issuer is answered.
- **Addresses.** Inside the network the switch, the issuers and `admin` listen on all addresses. The switch (8583, 9464),
  `admin` (8080), PostgreSQL (5433), Prometheus (9090) and Grafana (3000) are published on 127.0.0.1 only; the issuers
  are not published. There is no authentication on the switch or on the console.
- **The console's settings** are three: `CONSOLE_DB_URL`, `CONSOLE_DB_PASSWORD` and `PROMETHEUS_URL`. It gets no card key
  and not the owner's password, so that a fault in it can't read a card number (section 47).
- **Images.** One `Dockerfile` with a target for each program: one stage builds the Java programs with Gradle, one the
  console with Node, and the target `admin` takes its program from the first and the console's files from the second.
  Base images are pinned to a patch version. The programs run as user 10001. `.dockerignore` lets in the sources of the
  build and nothing else: no `node_modules` and not the browser test.
- **Stop.** `stop_grace_period` is 20 s, above the 14 s of section 15. Java is process 1, as the start script uses
  `exec`, so it gets the signal.
- **Out of memory.** The switch's image sets `-XX:+ExitOnOutOfMemoryError`, and Compose starts a failed switch again,
  5 times at most. A switch whose accept loop has died would look alive and take no one. Exiting loses nothing, as
  every state is committed before it is sent (section 21). On the host nothing changes, where a person sees the line.
  `admin` does the same (T43), with a heap of 256 MB: the JVM would take a quarter of the machine, and a console must not take the
  memory of the switch beside it. In use it was at about 160 MB for the whole process.
- **Traffic.** `acquirer-sim` is a service in the profile `tools`, so `up` leaves it out.
- **Outages.** `docker compose attach --sig-proxy=false issuer-b`, then type `refuse`, `hang-up`, `silent` or `up`
  (section 29). Ctrl+C then leaves the simulator running; without the option it would end it.
- **Switch on the host.** After a full `up`, first `docker compose stop switch issuer-a issuer-b`. The switch holds
  ports 8583 and 9464; the issuers hold none, and are only not needed. Start only `postgres` and, for monitoring, `grafana` with
  `PROMETHEUS_CONFIG=prometheus.host.yml` (section 40). Run `demo/routes.sql` again, which puts the issuer hosts back.
  An `admin` run on the host needs port 8080, so stop the one of Compose too.

**Failure modes.**

- **A volume from another `.env`** keeps the old database password, so `migrate` can't log in. `docker compose down -v`
  removes the volume with every row.
- **A `.env` from before T37a** has no `CONSOLE_DB_PASSWORD`, and the script does not change a file that exists. `up --wait` then ends with
  `set CONSOLE_DB_PASSWORD` in the log of `console-user`. Add the line by hand.
- **New card keys over an old volume** leave stored card numbers unreadable (section 22).
- **A port that is taken,** such as by a switch on the host, or 8080 by another program, stops `up` with Docker's message.
- **The issuers forget** their balances and requests when their containers are made again.
- **On Linux** the `.env` written by the script belongs to root, and every user of the machine can read it. It holds test keys only;
  `sudo chown "$USER" .env && chmod 600 .env` keeps it to yourself. The EC2 instance does this (section 42).

**Tests.** The CI job `e2e` (T42) builds every image from the source, starts the stack with new keys and runs the browser
test of section 45. `ComposeTest` in `admin` checks what Compose hands the console and that it is started again. By hand in T31, from a copy of the files a clone gets and with no volumes:
`up --wait` ended with every service healthy, a purchase at each issuer was approved, the journal held both, Grafana
showed them, `stop` ended the switch with exit code 143 in under 2 s, a second `up` worked, and a typed outage gave `91`
and then `00` again. PostgreSQL was published on 5434 there, as 5433 was taken. In T34 the
commands of `README.md` ran on a clone from GitHub, on 5433: about 40 s to the first approved purchase with the base images there, then
`silent` at issuer B gave `68` and `91`, and after `up` the reversal was confirmed. `SwitchMainTest` and `SwitchProgramTest`
cover `migrate`, `MonitoringTest` both Prometheus files, `DemoRoutesTest` (T35) that the two SQL files set the hosts and put them
back. That `make-env.sh` refuses a file that exists was tried by hand in T35. In T37a: `up --wait` from no
volumes ended with 0, and with 1 and the message without `CONSOLE_DB_PASSWORD`, while the switch started; `postgres` alone still needs only two variables.
In T42 both held again with `admin` in the stack, and the commands of `README.md` ran on a copy of the files a clone gets.

**Open questions.** None.

## 42. One EC2 instance for the benchmark

**Decision.** Terraform in `infra/` makes one `c7a.2xlarge` in `us-east-1` with a network of its own, SSH from one address
and a budget alert. On its first start it installs Docker, clones the public repository and runs the steps of section 41.
`terraform destroy` removes all of it. Built in T32 for the benchmark of T33.

**Why.** A figure that is quoted outside needs a machine anyone can rent and a setup anyone can repeat (section 38).
`c7a.2xlarge` has 8 vCPUs that are 8 real cores, as the laptop has, 16 GB of memory and no CPU credits that run out in the
middle of a run. Rejected:

- A `t3` or another burstable type. The figures would depend on the credits left.
- `c7i.2xlarge`, $0.357 an hour: its 8 vCPUs are 4 cores with 2 threads each.
- `ap-south-1`. It did not offer `c7a` when this was built. The whole run is on the instance, so the distance to it counts
  for nothing.
- Session Manager instead of SSH. It needs no open port, but a role, an instance profile and a plugin on the machine of
  whoever runs it.
- The default VPC. It may not be there, or not as it was made.
- Modules written for a web application and its database. They do not fit one machine, so these are plain resources.

**Behaviour.**

- **What is made:** a VPC with one subnet, an internet gateway and a route table; a security group; a key pair from a
  public key; the instance with an encrypted gp3 volume of 30 GiB; a budget. What Terraform itself makes and that takes
  a tag has `Project=card-authorization-switch`.
- **The way in** is port 22 from `my_ip_cidr`, which must be one address with `/32`. Grafana, Prometheus, the switch and
  PostgreSQL listen on 127.0.0.1 of the instance (section 41), and so does the console; an SSH tunnel reaches them. The
  output `tunnel` forwards the console (8080), Grafana and Prometheus. Everything may go out.
- **Settings** are in `terraform.tfvars`, which git ignores; `terraform.tfvars.example` shows the three that have no
  default. The private key, the state and saved plans are not in git either.
- **First start** (`user-data.sh.tftpl`, as root): the timer below, Docker from Docker's repository, the clone at
  `repo_ref` (`main`), `demo/make-env.sh` in a container, then `docker compose up -d --wait`. The keys are made on the
  instance and stay there. `.env` belongs to `ubuntu` with mode 600. The log is `/var/log/cloud-init-output.log`.
- **End by itself.** The first start writes a deadline `max_hours` (8) ahead, and a systemd timer looks at it every minute,
  also after a restart. Past it the machine powers off, and a power-off ends the instance and deletes its volume.
- **Metadata** needs a token (IMDSv2), and a hop limit of 1 keeps containers from it. The instance has no IAM role.
- **Image.** The newest Ubuntu 24.04 that Canonical names. A newer one does not replace a running instance.

From the repository root, after `aws configure`:

```
terraform -chdir=infra init
terraform -chdir=infra plan -out=bench.tfplan
terraform -chdir=infra apply bench.tfplan      # then delete infra/bench.tfplan
terraform -chdir=infra output
terraform -chdir=infra destroy
```

**Cost** on 2026-12-29, without tax:

| What                        | USD an hour |
| --------------------------- | ----------- |
| `c7a.2xlarge`, on demand    | 0.411       |
| Public IPv4 address         | 0.005       |
| gp3, 30 GiB at 0.08 a month | 0.003       |
| **While it runs**           | **0.42**    |

Left running to the deadline, 8 hours are about $3.35. The network, the key pair and the budget cost nothing. The
budget is $10 a month for the whole account, with a mail at $5 and at $10. It stops nothing, and AWS updates the cost only a
few times a day.

**What stays behind.** After `destroy`, nothing that this made in AWS. On your machine, in `infra/`: the state files, `terraform.tfvars`,
`.terraform/` and a saved plan, which holds the address and the mail in plain text; and the SSH key. git ignores all in
`infra/`. If the deadline ended the instance, the rest is still there until `destroy`.

**The first run** (T32, 2026-12-29) was the first of this stack on Linux: Ubuntu 24.04, kernel 7.0, Docker 29.10.2 and
Compose 5.8.1, the versions of the laptop. `compose.yaml` and `Dockerfile` needed no change. About 2 minutes after `apply`
every service was healthy, a purchase at each issuer was approved, and the journal held both. From outside only port 22
answered; Grafana and Prometheus answered through the tunnel, and Prometheus had the switch up. A container could not get a
metadata token. The disk then held 7 of 30 GiB, system and build cache included. Not tried there: `prometheus.host.yml` and a typed
outage.

With the deadline then set to the current time on the instance, the timer powered it off and AWS showed it `terminated` about a
minute later, its volume deleted. `destroy` removed the other 10 resources. For a while afterwards the tag search of AWS
still lists the instance, its volume and the two rules; asking for each by its ID shows that only the record of the
terminated instance is left, which AWS drops by itself.

**The benchmark** (T33, 2026-12-29) ran on this setup unchanged, at `main`: 2,000 requests/s with p99 under 50 ms and no refusals
(`BENCHMARKS.md`). The load generator ran as the `acquirer-sim` container on the Docker network, with a folder of the host mounted for
its histograms. A generator on the host would go through Docker's proxy for the port on 127.0.0.1.

**Failure modes.**

- **The instance restarts:** most services of `compose.yaml` have no restart policy, so run `docker compose up -d --wait`
  again. Not tried.
- **Ubuntu updates itself** on a timer, which can fall into a measured run. For the benchmark the timers and `unattended-upgrades`
  were stopped by hand (`BENCHMARKS.md`). The start script leaves them on, so that an instance kept for other work gets its updates.
- **Windows' own SSH refuses the key** (`bad permissions`) if another account or group can read the file, as a new file in
  `.ssh` may allow. `icacls <key> /inheritance:r /grant:r "$($env:USERNAME):(F)"` in PowerShell leaves it to you alone.
  Git's SSH does not check this.
- **Your address changes:** SSH no longer connects. Put the new one in `terraform.tfvars` and apply; only the rule changes. If the instance
  has ended meanwhile, `apply` makes a new one, which costs: use `destroy`.
- **The first start fails:** `cloud-init status --wait` ends with an error. The instance runs, and costs, until `destroy` or
  the deadline.
- **A change of the start script, `repo_ref` or `max_hours`** replaces the instance, with its journal and its keys.
- **The state file is lost:** Terraform knows nothing of what it made. Delete by hand what carries the `Project` tag, and the
  budget `card-switch-monthly`.
- **The disk is not a local one.** Commits wait for the log flush of PostgreSQL (section 23), so figures from here are those
  of gp3 at 3,000 IOPS and 125 MB/s.

**Tests.** `infra/tests/plan.tftest.hcl` (`terraform -chdir=infra test`, AWS mocked, not run by CI): SSH from the one address,
a range and `0.0.0.0/0` refused, a private key path refused, the instance ends on a shutdown, the deadline has `max_hours`; a lifetime,
a URL and a ref that the start script could not take as they are refused (T35); the tunnel forwards the console, and the files
hold one ingress rule (T42). The console on an instance was not tried: nothing was applied in T42.

**Open questions.** Whether CI should run `terraform validate` and these tests.

## 43. Scaling to 10 times the load

**Decision.** Nothing in this section is built. It says what breaks first on the way from 2,000 to 20,000 requests/s, and in
which order to change it: find the cause of the stalls, give each program a machine of its own, run several switches, then split
the database by acquirer. Both commits of a request stay.

**Why.** The start is measured: 2,000 requests/s with p99 38.5 ms and no refusals on one `c7a.2xlarge` that runs everything
(`BENCHMARKS.md`). The rest is arithmetic from that run and has not been tried. Rejected:

- `synchronous_commit=off`, or one commit for each request. A crash could then lose a state that a message already reflects
  (section 21). Speed bought there is paid for in money that no longer adds up.
- The idempotency key in a cache instead of the unique index. The key must be stored with the row or not at all; two stores can
  disagree after a crash.
- A message queue in front of the issuers. The acquirer waits for its answer, so a request that queues is a late one. Refusing with
  `91` at once is the better answer.
- Netty or NIO. The load came over 8 connections, and in the profile on the laptop the switch used about 6% of the processor (`BENCHMARKS.md`).

**Behaviour.** What 10 times the load needs, if every request costs what it costs now:

| What                             | At 2,000 requests/s                          | At 20,000              | Limit today                                 | Reached at about              |
| -------------------------------- | -------------------------------------------- | ---------------------- | ------------------------------------------- | ----------------------------- |
| Processor, everything on one box | About 30% of 8 cores (measured), so 2.4      | 24 cores               | 8                                           | 6,700 requests/s              |
| Database connections in use      | About 6: two steps of 1.4 ms (measured) each | 56                     | 30 (section 23)                             | 10,700                        |
| Places in flight for one issuer  | About 44: each is held for about 22 ms       | 440                    | 256 (section 25)                            | 11,600                        |
| Writes to the disk               | About 16 MB/s (20 measured at 2,500)         | 160 MB/s               | 125 MB/s on that volume                     | 15,600                        |
| Commits a second                 | 4,000                                        | 40,000                 | Not known; the disk does the flushes        | Not known                     |
| The switch's trace numbers       | Come round after 500 s                       | After 50 s             | Must be longer than the 10 s of an answer   | 100,000                       |
| Requests in hand                 | About 48                                     | 480 on all connections | 4,096: 64 on each of 64                     | 170,000                       |
| New `journal` rows a day         | 173 million, and two events for each         | 1.7 billion            | No partitions, nothing deleted (section 20) | A matter of days, not of rate |

These are averages, and averages are the kind side of it: on the instance `91` came in bursts from 2,250 requests/s on, far below every
rate in the last column. That is why the stalls come first.

The order of the work:

1. **Find the stalls.** On average the switch has room today. What limits it is short moments in which commits fall behind.
   The 256 places then fill in about 0.1 s at 2,000 requests/s, and `91` follows. At 20,000 it would take 2,560 places to bear the same
   0.1 s. More places without the cause only move the limit, and let more purchases end in `68` when an issuer goes silent (section 35).
2. **A machine for each program.** PostgreSQL gets its own, with a disk made for many small flushes and the log apart from the
   tables. This needs no code. Then measure again: the time of a flush decides the size of the pool, so 30 is not the answer there.
3. **Several switches on one database.** One database takes three switches by its connections (section 23), but section 34 says
   that two are not supported. These parts look only at their own process:

   | Part                                          | With a second switch                                                                             | Needs                                                             |
   | --------------------------------------------- | ------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------- |
   | Copies in flight, `RequestsInHand` (33)       | A copy that reaches the other switch finds `FORWARDED`, takes it as left over and times it out   | The owner of a row in the row, with a lease                       |
   | The sweep (34)                                | Can time out what the other one waits for, if that takes over 60 s                               | The same owner and lease                                          |
   | One connection for each issuer (24)           | Two connections, so the queue no longer keeps an `0420` behind its `0100`; only the 10 s do (31) | An advice goes out on the switch that sent the purchase, or later |
   | SAF claims (31), route changes (26)           | Work: `SKIP LOCKED` and `LISTEN/NOTIFY` do not care how many there are                           | Nothing                                                           |
   | The unique index and the compare-and-set (21) | Work: they are in the database                                                                   | Nothing                                                           |

   So with two switches the money would still add up, as every change is a compare-and-set. But good purchases would be turned into
   `68` and reversed, and that is why it is not supported.

4. **Split the database by acquirer.** The idempotency key starts with the acquirer ID, and an `0400` names the acquirer of its
   `0100`, so everything that must be unique or found together stays in one part. Each part has its own switches, trace
   numbers and SAF queue. An issuer tells the requests of two parts apart by field 32. What this does not solve is one very large acquirer.
5. **Partition `journal` by day,** on `transmitted_at`, so that old days are dropped and not deleted row by row. PostgreSQL wants the
   partition column in every unique index. The idempotency key has it. The primary key, the index on the issuer's trace number and
   the foreign keys of `journal_event`, `saf` and `reversal` do not, so all of them change. This is due by the number of rows and not by
   the rate, so it may come before step 3.

**Failure modes.**

- **The reversals fall behind.** One worker for each issuer sends one advice at a time. If an advice takes as long as a purchase, about
  24 ms, that is about 40 a second. A silent issuer can leave three times its places in advices (section 35): 768 today, gone in
  about 20 s, but 7,680 with 2,560 places, which take over 3 minutes. Then the worker needs several places.
- **All of it at once.** Each step changes what the next one should be. Steps 2 to 4 each need a benchmark before the next starts.

**Tests.** None, as nothing is built. The figures come from the EC2 entry of `BENCHMARKS.md`; the places are worked out from its times
(rate times time held).

**Open questions.** What causes the stalls (section 23). How many commits a second one PostgreSQL takes on a good disk.

## 44. What went wrong

**Decision.** The mistakes worth knowing are written down here with what they cost and what changed. All of them were made in this
repository.

**Why.** A design that lists only what worked hides how it was found. The rejected alternative was the list in
`.claude/knowledge/lessons.md` alone: it is complete, but written for the next task and not for a reader.

**Behaviour.**

In the switch:

- **The pool of 10 connections was a guess, and it was the bottleneck.** A request commits twice, and each commit waits for
  PostgreSQL's log to reach the disk. Commits that wait inside PostgreSQL share a flush; threads that wait for a connection can't. On the
  laptop at 900 requests/s, 30 connections in place of 10 took p99 from 325 to 58 ms and ended 5,577 refusals and 509 lost answers. The
  median hardly moved. At 600 requests/s there was no difference at all, so a gentler benchmark would have shown nothing.
- **The health check that load switched off.** An issuer was to count as down after three echoes without an answer, and an echo was sent
  when nothing had been _sent_ for 30 s. Under load something is sent all the time, so a silent issuer would never have been asked. It
  was found by reading the code before the design was written. Echoes now depend on what was _heard_ (section 35).
- **A limit that let go too early.** 64 messages in hand for each connection looked like a cap on the handlers. But a connection gave its
  place back when its socket closed, while its handlers ran on for up to 16 s. A peer that sent and reconnected had no limit. A
  reviewer found it; no test did. A connection now keeps its place until its work has ended (section 27).
- **A copy compared with the wrong request.** A copy was compared with the request being worked on. That one can itself be another
  purchase with a used trace number, and the true copy would have got `94`. Everyone now compares with what the row says (section 33).
- **"Rare" was 17 times in 20.** Two runs of `authorize` in the same second could use the same trace number. It was written down as a known
  limit, until somebody counted: with the documented commands 17 of 20 second runs were lost (section 29).
- **A password in the log.** The switch left a bad `DB_URL` out of its own message. The PostgreSQL driver had already logged it, with the password.
  The shape is now checked before the driver sees it (section 23).
- **A lost wakeup in the JDK on Windows.** A virtual thread that writes to a socket while another reads from it can stay parked for ever
  (JDK-8334574). That is why each writer is a platform thread (section 15).

In the tests, which were green for the wrong reason:

- **A test of 1,000 mixed endings did 32.** An early step closed the connection they all shared. It now counts what ran and checks the count.
- **A helper repaired the fault.** The test acquirer sends an `0400` when it gets no answer, as a real one does. So a switch that left
  purchases unanswered passed, because the balances were right in the end. The test now also checks that each purchase got one answer.
- **Two checks hid each other.** With either one removed, the test of both still passed. Each now has a case that only it can stop.
- **A counter that could not see its fault.** The issuer's count of requests seen twice goes by the switch's own trace number, and a request
  forwarded twice would get a new one. The test now looks for a retrieval reference number that was decided twice.
- **A build that ran nothing.** Gradle took the test results from its cache. For the record of a task the tests now run after a `clean` and
  without the build cache.
- **A test of a copy.** Each search of the console had a test that its plan uses an index, but the test had the SQL written out again. A
  change of the real statement would have passed. It now takes the statements on their way to the database (found by the last review).

What helped against these was to put the fault in on purpose and see the test fail. Races that showed only on Linux with two
processors, or only in CI, were the other half.

In the measurements:

- **The profiler left out most of the reads.** JDK 25 records at most 300 socket reads a second unless told otherwise, so the first profile
  showed 150 database reads a second where there were 1,200.
- **Refusals outside the report.** The load generator prints the codes of the measured part only. 442 answers `91` of a warm-up came to
  light by counting the rows of the journal. Every run is now checked against the journal.
- **A log line is not an outcome.** `event=issuer_unavailable` was logged 6,950 times for 6,649 answers `91`: the line comes before the
  refusal is stored, and some were never stored or sent.

**Failure modes.** What is still wrong, or not understood:

- **The stalls.** In some runs commits fall behind for up to a few seconds, on the laptop and in a shorter form on EC2. The places of the issuer
  run out and purchases get `91`. The cause was not found. It is what limits the figure of 2,000 requests/s.
- **A cold switch refuses work.** At 2,000 requests/s from its first second it answered 465 and 602 purchases with `91` in the first
  minute. The benchmark leaves that minute out and says so.
- **Two switches on one database** are not supported (sections 34 and 43).

**Tests.** The sections named above list the tests that came out of each mistake.

**Open questions.** The cause of the stalls.

## 45. The ops console: screens

**Decision.** A console in the browser with four screens shows what the switch is doing, what happened to one payment and what waits to
be sent. It only reads. It lives in `console/`: React and TypeScript, built by npm with Vite, no UI kit. Its base is built (T38): the routes, the
layout, the shared parts, the API client and the fakes. Screen 2 is built (T39), screens 3 and 4 too (T40), screen 1 with the stream (T41).

**Why.** Grafana (section 40) shows rates, but nobody can follow one payment there. Rejected:

- Links from Grafana to SQL. The trail of a payment is the point, and it needs a screen made for it.
- Buttons, such as one for `requeue`. A way to change money needs a login and a record of who did it. The console shows the command of
  section 37 instead.
- Angular or a UI kit. Four screens don't need a kit, and the parts that matter here, the trail and the live figures, are in none.

**Behaviour.**

```
1. Overview  /
┌ Card switch · ● live · UTC 14:02:31 ───────────────────────────────────┐
│ TPS 412 │ p99 18 ms │ In flight 23 │ Timeouts/min 0 │ SAF 0 │ Dead 0    │
├─────────────────────────────────────────┬──────────────────────────────┤
│ TPS, last 15 min                        │ ISSUER_A  ● up   p99 12 ms   │
│ p50 / p99, last 15 min                  │ ISSUER_B  ▲ down since 14:01 │
│                                         │           37 advices waiting │
└─────────────────────────────────────────┴──────────────────────────────┘

2. Transactions  /transactions  and  /transactions/:id
RRN [____] STAN [____] Last 4 [____] State [▾] Code [▾] From [____] To [____]
Time (UTC)    Card              Amount  Issuer    State      Code
14:01:07.120  990002******1234   25.00  ISSUER_B  REVERSED   68
                                              [‹ Newest]  [Older ›]
── detail ────────────────────────────────────────────────────────────────
14:01:07.120            0100 received, forwarded to ISSUER_B
14:01:17.131  +10.0 s   No answer (timeout): 68, reversal advice queued
14:03:02.480  +1m 45s   Advice confirmed after 3 attempts: REVERSED

3. Store-and-forward  /saf
Waiting 37 · oldest 2m 10s · dead letters 1        [Pending] [Dead letters]
Transaction  Issuer    Next MTI  Attempts  Refusals  Next attempt  Why
#1234567     ISSUER_B  0421      3         0         14:05:10      timeout
Dead letter: last code 96 · switch requeue 1234567 [copy]

4. Issuers  /issuers
ISSUER_B ▲ down since 14:01:12 │ last heard 48 s ago │ in flight 0
p99 (sparkline) │ timeouts 2.1 % │ 37 advices waiting
Outages, last 24 h:  14:01:12 → now (3m 20s)   09:10:02 → 09:11:40 (1m 38s)
```

- **Store-and-forward** takes the totals from `/api/issuers` and the rows from `/api/saf`, so for some seconds they can differ: the
  switch counts its queue for the metrics apart from the table. One issuer with a figure that is null makes its total a dash. The list is
  oldest first, so its pages are **Oldest** and **Newer**. The tab and the cursor are in the address.
- **Store-and-forward and Issuers are read again every 10 s,** not while the tab is hidden.
- **A failed read keeps what was read** on every screen, with the error and the time of the last read above it.
- **The address holds the search.** Filters, tab and cursor are in the URL, so a search can be reloaded and shared. A card number can't get
  there: the field takes 4 digits.
- **Newest and Older, no page numbers.** At 2,000 rows a second page 2 is another page a moment later, and a total needs a count of every row.
- **The search is checked before it is sent** (`console/src/transactions/search.ts`), against the same limits as `openapi.yaml`. A wrong
  value is not put into the address; one that came with the address is shown at its field, and nothing is searched. What is wrong is an
  `alert`, so that a screen reader says it. A `panLast4` of more
  than 4 characters is taken out of the address at once, without a new history entry. Times are typed as text, `YYYY-MM-DD HH:MM`, and
  read as UTC. Rejected: the browser's date field, which shows the format of its locale, names no zone and empties a value it can't read.
  Searching again, or Newest, reads the rows again, as new ones arrive all the time.
- **A transaction in `FORWARDED`, `TIMED_OUT` or `REVERSING` is read again every 5 s,** not while the tab is hidden. If such a read
  fails, what was read stays, with the error and the time of the last read above it.
- **The trail** is made from the rows of `journal_event`, with the time and the gap since the step before. Each kind of event has a sentence.
  An unknown kind is shown by its name, so a new one is not lost. The journal does not store when each `0420` or `0421` went out, so
  the trail gives their number and not their times. It also does not store that an answer was sent, only that it was decided; the
  words say "decided". An acquirer's `0400`s come from their own list and stand before the first event that is not older than
  them. After a `requeue` the number of attempts is one less than the column says, as section 37 starts it at 1.
- **Live figures** come from the stream of section 46, through one store (`console/src/live/`). The badge is in the header of the
  Overview: `live`, `reconnecting` while a lost, refused or silent connection is opened again, else `no data`. If no snapshot came
  for 12 s, the figures turn grey with the time of the last one. If there was none yet, the screen says so in place of "Loading". A figure that is null is a dash, never a 0. A switch that is `DOWN` or
  `UNKNOWN` is said in a sentence.
- **Only the Overview opens the stream,** and leaving it closes the stream and drops what was read, so no screen shows old figures as
  new. A hidden tab closes its stream too and opens it again when shown. That also keeps tabs from using up the browser's 6
  connections.
- **Connecting again.** The browser does it after a lost connection, but not after a refusal such as a `503`: then the store does,
  after 5 s, doubled up to 60 s. It also opens a stream anew that sent nothing for 12 s, as a proxy can keep one open after its
  server has gone. Each new stream starts with a `history`, which takes the place of the points in the browser. Known and left so
  (T43): a stream that opens while Prometheus can't be read gets an empty `history`. The charts then start empty and grow with each
  snapshot, and the 15 minutes come back only with the next connection.
- **At most 181 points** in each line. A snapshot within half a step of the newest point takes its place, and one from before it is
  left out, so no moment is there twice.
- **The stream's JSON is checked** in one place (`live/parse.ts`); what has not the shape of the API is ignored. A field that is
  added to `openapi.yaml` does not compile until it has its check.
- **Amber and red** have an icon and a word too, never colour alone. The limits are in one file, `live/limits.ts`, and each judges
  the number as it is shown, so 49.6 ms shows as `50 ms` and is a warning:

| Figure       | Amber              | Red                | Why                                                              |
| ------------ | ------------------ | ------------------ | ---------------------------------------------------------------- |
| p99          | 50 ms              | 1 s                | The target of `BENCHMARKS.md`; a tenth of the wait for an issuer |
| In flight    | 128 for one issuer | 230 for one issuer | Half and nine tenths of its 256 places (section 25)              |
| Timeouts/min | 1                  | 10                 | None is normal                                                   |
| SAF          | 1                  | Oldest is over 1 h | One is worth a look; the limit of the alert (section 40)         |
| Dead letters | none               | 1                  | A person has to act (section 36)                                 |
| Issuer       | `unknown`          | `down`             | Unknown is not up                                                |

- **Every screen** has a loading state, an empty state that says what is missing, and an error state with a button to try again. It works by
  keyboard, with visible focus, table headers and labelled inputs. Width 768 to 1280 px and more. Times are UTC and say so.
- **Amounts** are shown with the decimals of their currency from a short list; for a currency that is not in it, in minor units with a note.
- **A call gives up after 10 s,** twice the 5 s that `admin` gives a statement. A `503` and no answer are tried twice more; nothing else is.
- **An answer that is no `Problem`,** such as a `502` of the dev server when `admin` is not running, is shown as one with its status.

Libraries, each current in December 2026 and pinned by the lockfile. The whole set was resolved together by npm in T36:

| Library                                        | Version                       | Why                                                                                                               |
| ---------------------------------------------- | ----------------------------- | ----------------------------------------------------------------------------------------------------------------- |
| React, React DOM                               | 19.3.1                        | The point of the exercise                                                                                         |
| TypeScript                                     | 5.9.3                         | Not 7.1: `openapi-typescript` 7 asks for 5, `typescript-eslint` 8 for less than 6.1                               |
| Vite, `@vitejs/plugin-react`                   | 8.4.6, 6.4.0                  | Build and dev server                                                                                              |
| React Router                                   | 8.5.5                         | One route for each screen, and the search in the URL                                                              |
| TanStack Query                                 | 5.109.0                       | Cache, retry and loading states of the four `GET`s                                                                |
| `openapi-typescript`, `openapi-fetch`          | 7.13.0, 0.17.0                | Types and calls from `admin/openapi.yaml`, so the two sides can't drift apart                                     |
| uPlot                                          | 1.6.32                        | See below                                                                                                         |
| Vitest, Testing Library, jsdom, MSW            | 5.1.2, 16.3.3, 31.3.0, 3.0.13 | A screen is tested without the backend                                                                            |
| Playwright, `@axe-core/playwright`, `axe-core` | 1.66.1, 4.14.1, 4.x           | One run against the whole system; accessibility. `vitest-axe` is from 2022, so the tests call `axe-core` directly |
| ESLint, `typescript-eslint`, hooks plugin      | 10.17.0, 8.79.0, 7.1.1        | `eslint-plugin-jsx-a11y` stops at ESLint 9, so axe and queries by role cover that                                 |
| Prettier                                       | 3.10.3                        | Format                                                                                                            |
| Testing Library `dom`, `user-event`            | 10.4.2, 14.6.15               | `dom` is what `react` of Testing Library builds on; `user-event` types and tabs as a person does                  |
| `@eslint/js`; types of React and Node          | 10.0.1; 19.3.x, 26.6.12       | ESLint's own rules; types that the packages don't bring themselves                                                |

- **uPlot for the charts.** It draws lines over time, which is all that is needed, and takes plain arrays, which fit a buffer of fixed
  size. It adds 23 KB to the compressed page; Recharts 3.11.3 adds 124 KB (both measured with esbuild on top of React) and brings
  10 dependencies, uPlot none. Its price: it draws on a canvas, so it needs a small wrapper, and a screen reader sees nothing. Each chart
  therefore has a sentence with its present, lowest and highest value. The wrapper is `console/src/ui/Chart.tsx` (T40, T41): made
  once, at most 181 points, a gap for null, and the point under the pointer in text. The charts of the Overview have the time, in
  UTC, and the values beside them. A second line (p50 under p99) is dashed and in the second colour, with a legend, so colour is not
  alone. jsdom can't load uPlot, so the tests fake it. Its last release is from March 2025; if it is ever left behind,
  only the wrapper changes. Rejected too: our own SVG, as axes and time ticks are more work than they look.

**Failure modes.**

- **The browser's clock is wrong.** Ages are counted from the `at` of the answer and not from the browser's time.
- **Two rows with the same time** are kept apart by the id in the cursor.
- **A row changes while it is looked at.** The detail of a transaction that is not final is read again every 5 s.

**Tests.** In `console/` (T38): the client against MSW (a `400`, a `503` tried again, no answer, the time limit), the formats in a zone
that is not UTC, each shared part, `axe-core` and the keyboard on the layout, and the contrast of the colour tokens. CI also fails if the
committed types differ from what `openapi.yaml` gives. Each screen gets its own tests with MSW (T39 to T41); T39 has the trail for each way a
payment can go and the two screens in each state; T40 has screens 3 and 4 in each state and the chart wrapper; T41 has the Overview
with a fake `EventSource` and a clock that the test moves (live, lost, refused, silent, hidden, grey), the limits just below and at each, and
the check of the stream's JSON.

`console/e2e/` (T42) is the one test with nothing faked: Playwright drives a browser against the stack of section 41, which
must be running. It finds a purchase by its STAN and reads the trail. Then it types `silent` into issuer B, sends a purchase,
and waits for the Overview to say `down`, for the advice under Store-and-forward and the outage under Issuers; after `up` the
trail must end in `REVERSED`. On each screen axe finds nothing serious, in light and in dark, and the browser logs no error,
which is also how a refusal by the Content-Security-Policy shows. The test makes its own purchases and leaves the issuer up,
so it runs again on the same stack. It does not start the stack itself: a person has one running, and CI starts it in a step
of its own. CI keeps the trace of a failure.

**Open questions.** None.

## 46. The console's API: `admin`

**Decision.** `admin` is a Spring Boot program of its own. It answers five `GET`s, written down in `admin/openapi.yaml`, from the database
and from Prometheus. It also serves the built console, so there is one address. The four that are not the stream were built in T37b, the
stream in T41, the console's files in T42.

**Why.** The switch stays small (section 8), and a slow search can't hold up a payment's thread. Rejected:

- The API inside the switch. Whoever reaches it could add load to the process that answers acquirers.
- The browser asking Prometheus itself. It would need the query language in the page and a second address with no login.
- An OpenAPI file made from the code. The console is built against the file before a line of `admin` is changed, and a file that follows
  the code can't show that the code is wrong. The tests check each answer against it.
- A web server such as nginx for the console's files. It would be one more container, and one more place that can hold back a stream.

**Behaviour.**

| Request                      | From                 | Returns                                                                    |
| ---------------------------- | -------------------- | -------------------------------------------------------------------------- |
| `GET /api/transactions`      | Database             | Up to 100 rows, 50 unless asked, newest first, and the cursor of the older |
| `GET /api/transactions/{id}` | Database             | The row, its trail, its `0400`s and its advice                             |
| `GET /api/saf`               | Database             | Advices that are `PENDING` or `DEAD_LETTER`, oldest first                  |
| `GET /api/issuers`           | Prometheus, database | State, figures and the outages of 24 hours                                 |
| `GET /api/stream`            | Prometheus, database | Server-sent events: `history` once, then `snapshot` every 5 s              |

- **Every 5 s and not every 2 s,** as first planned: Prometheus scrapes every 5 s, so more would repeat old figures as new ones.
- **One reader for all streams.** One thread asks Prometheus and gives the same snapshot to each stream. It rests when there is none
  and keeps nothing, so the first stream after that gets figures read for it. A stream that opens within an interval gets a history
  read then, with the last snapshot: at most 5 s old.
- **Each stream writes on the thread of its own request,** a virtual one, so one that does not read holds up no other. Nothing queues
  up: a slow stream finds the newest snapshot, and the older ones are gone. Tomcat's write timeout, the connection timeout of 5 s,
  ends one that takes nothing. A stream that hears nothing from the reader for 30 s ends too. All end before the web server stops,
  which would else wait 30 s for them. Rejected: Spring's `SseEmitter`, whose `send` and `complete` share a lock, so that a
  stuck send can't be completed, and whose own time limit is one more thing to set; a queue for each stream, which only holds old
  figures.
- **The issuers of a snapshot** are those of the database, as in `/api/issuers`, so that each is named also while nothing is known
  of it. The reader waits 1 s at most for them and keeps the names of the last read: the switch reads them once, at its start.
- **The totals of a snapshot** are the sums of the issuers' values. One that is not known makes the sum null, also of an
  issuer that is in the database and new to the switch, which reads them at its start (T43). Each issuer has
  `inFlight` and `oldestPendingSeconds` too (T41): the limits of section 45 are for one issuer and for the oldest advice, which the
  first contract of T36 gave the stream no way to know.
- **History is 181 points,** 5 s apart, to the last full 5 s. A list whose query failed is empty.
- **Never a guess.** `NaN`, no series or no Prometheus gives null, and an issuer is then `UNKNOWN`. `up{job="switch"}` at 0 is a switch that
  is `DOWN`, and its issuers are `UNKNOWN`: nobody knows.
- **Card numbers.** Only `pan_masked` is read, and the database refuses the other card columns (section 47). `id` has at most 11 digits,
  as in section 37. An error names the parameter and never its value, and the access log has no query string, as someone will paste a card
  number into a field one day.
- **No login,** so it listens on 127.0.0.1:8080 unless told otherwise. It answers only for the hosts `localhost` and `127.0.0.1`: otherwise
  a page on the internet could point its own name at this address and read the journal. It sends no CORS headers.
- **The console's files** come from the folder of `--console`, which the image sets; without it only the API answers, as behind
  the dev server. They are read into memory at the start, so a request never reaches the disk and no address can lead out of
  the folder; more than 100 files or 10 MB stop the start. A file whose name holds Vite's hash is kept by the browser for a
  year (`immutable`), every other answer is `no-store`. An address that is no file gives `index.html`, as the console's router
  knows its screens. Under `/api/`, and for a missing file under `/assets/`, it is a `404`: a script that is gone must not
  come back as a page. Rejected: Spring's resource handler, which would need a resolver of our own for the fallback and
  another rule for each cache header.
- **Content-Security-Policy,** on every answer of the program's own (a request that Tomcat itself refuses gets none): `default-src 'none'`, and scripts, styles and calls, the stream too, from its
  own address. The only exception is `img-src data:` for the empty icon of `index.html`. No inline script or style is needed:
  uPlot and React set styles through the DOM's properties, which the policy does not stop. No page may frame it.
- **Settings.** `CONSOLE_DB_URL`, `CONSOLE_DB_PASSWORD` and `PROMETHEUS_URL` from the environment; `--bind`, `--port` and `--console` on the command line.
  The user is always `console_reader`. No variable of Spring's, such as `SERVER_ADDRESS`, changes these. It starts without the database, never
  migrates and never gets a card key.
- **Errors.** A wrong, unknown or repeated parameter is a `400`; an unknown one is not named, as its name is as much what was sent as a value
  is. A query the server can't read is a `400`, or a filter would be dropped and everything shown. Under `/api/`, `405` for any method but
  `GET` and `404` for another path. Outside it, a `GET` is answered by the console's files, and another method gets a `404`. A `HEAD` or an
  `OPTIONS` is a `405` at every address. The problem has no `instance`, which would repeat the path.
- **Log.** One line for each request: `event=request method=GET path=/api/transactions/{id} status=200 ms=3`, with the path as declared and
  never as sent; for one of the console's files it is `path=console`. An exception is logged by its class and SQL state, never its message. Spring's logger for unknown paths is off and Tomcat's
  log at `warn`: both repeat what was sent.
- **Without the metrics** the history of an issuer is empty and its outages are null. So are the outages if only the query of the 24 hours
  fails, and those of an issuer without one sample in them: an empty list would say that there was none. One request reads them at a time, and a failure is kept for the 15 s too, so that a
  slow Prometheus is not asked by every caller.
- **Always JSON,** whatever the caller says it accepts. There is no error page of Boot's. Spring's web logging stays at `info` whatever the
  environment asks: at debug it writes each path and query as sent.
- **Versions.** Spring Boot 4.2.1, with Java 25. It brings JUnit 6, HikariCP 7.1.0 and the PostgreSQL driver 42.7.15. `admin` tests with JUnit 6,
  as Spring's test support needs it; the other modules stay on 5 (section 6). `admin` depends on no module of ours, and none on it.

Where the live figures come from. `NEW` marks what the switch got for it in T37a:

| Figure                      | Expression, shortened                                                                            |
| --------------------------- | ------------------------------------------------------------------------------------------------ |
| TPS                         | `sum(rate(switch_authorizations_seconds_count[30s]))`                                            |
| p50, p99                    | `histogram_quantile(0.99, sum by (le) (rate(switch_authorizations_seconds_bucket[1m])))`         |
| In flight                   | `switch_in_flight`                                                                               |
| Timeouts a minute           | `increase(switch_answer_timeouts_total{kind="authorization"}[1m])`                               |
| Advices, dead letters, age  | `switch_reversal_advices`, `switch_reversal_advice_oldest_age_seconds`                           |
| Issuer up or down, outages  | `switch_issuer_up` NEW; outages from `min_over_time(switch_issuer_up[15s])` over 24 h, step 15 s |
| Since when                  | `switch_issuer_state_since_timestamp_seconds` NEW                                                |
| Last heard                  | `switch_issuer_last_heard_timestamp_seconds` NEW                                                 |
| p99 of an issuer            | `switch_issuer_answer_seconds_bucket` NEW                                                        |
| Timeouts of an issuer, in % | Timeouts over timeouts and answers (`switch_issuer_answer_seconds_count`), 5 min                 |

**The switch gained four metrics (T37a).** The plan was to leave the switch alone, but nothing outside it knows whether an issuer is up.
Rejected ways to work it out from what exists:

- From answers `91`. They have no issuer in the metrics, and an issuer nobody buys from gives none.
- From the journal. An idle issuer writes no rows, and one that is up and refuses looks the same as one that is down.
- From the log. There is no log store.
- A connection of `admin` to the issuer. That shows that `admin` reaches it, and section 35 says that an open connection says little.
- A table of outages that the switch writes. Section 35 decided against state in the database: it is wrong after a crash.

| Metric                                                | Rule                                                                                                       |
| ----------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| `switch_issuer_up{issuer}`                            | 1 or 0, as `issuer_up` and `issuer_down` are logged. 0 from the start                                      |
| `switch_issuer_state_since_timestamp_seconds{issuer}` | The time of that change. The link thread replaces both as one value, but a scrape reads it once for each   |
| `switch_issuer_last_heard_timestamp_seconds{issuer}`  | Of the last response that matched, also from an earlier connection. `NaN` before the first                 |
| `switch_issuer_answer_seconds{issuer}` (histogram)    | From the send of a purchase to its matching answer, with the buckets of section 39. A timeout is not in it |

The first three are read when Prometheus asks. On the path of a message are the last one, beside the timer of section 39, and the time of
each match: no lock and no database call. A scrape that falls into a change can show the new time beside the old state, or the other way
round, until the next one 5 s later. A fault of the link thread takes the issuer down too, as its connection closes.

| Limit                                   | Value                  | When it is hit                            |
| --------------------------------------- | ---------------------- | ----------------------------------------- |
| Rows on a page                          | 100                    | `400`                                     |
| Events of a trail; `0400`s              | 200; 20                | Cut, and the answer says so for the trail |
| Streams                                 | 20                     | `503`                                     |
| Connections to `admin`                  | 64                     | Wait in the system's queue                |
| Database connections                    | 5, 2 s wait for one    | `503`                                     |
| A statement                             | 5 s                    | `503`                                     |
| A call to Prometheus                    | 1 s connect, 2 s whole | Null figures                              |
| Outages of an issuer                    | 100 in 24 h            | The older ones left out, and it says so   |
| Outages read again                      | Every 15 s at most     | The answer of the last read               |
| A stream that doesn't take its snapshot | 5 s                    | Closed; the browser connects again        |
| A stream that gets nothing to send      | 30 s                   | Closed; the browser connects again        |
| The reader's wait for the issuer names  | 1 s                    | The names of the last read                |

**Failure modes.**

- **Prometheus is down.** Searches work, live figures are dashes, issuers are `UNKNOWN`. The database down: the other way round, and
  `/api/issuers` is a `503`, as the list of issuers comes from there.
- **An outage shorter than a scrape** (5 s) is not in the list. `since` still changes. The log has it (section 35).
- **The times of an outage are steps of 15 s,** so a start or an end can be up to about 30 s late, and a length off by as much.
  Measured in T40: an outage of 87 s was listed as 1 min 45 s. The screen says so; `since` and the log are exact.
- **The switch was down.** That time is a gap and not an outage of the issuer.
- **p99 is an estimate** between two buckets: 18 ms means somewhere from 10 to 25.
- **A `HEAD`** is refused before Spring sees it. Spring sends it to the `GET`, and the server drops the body of its answer: on
  the stream no write would reach the caller or fail, so each one would take a place for good (found by the reviews of T41).
  The other four answered it until T42. An `OPTIONS` Spring answers itself, with a `200`; it is refused in the same place (T43).
- **A read that ends with an `Error`** is logged like any other fault, and the one reader goes on. In Compose a lack of memory ends the
  process before that, and it starts again (section 41).
- **On EC2 the console was not tried.** The tunnel of section 42 forwards its port, and `terraform test` checks that line only.
- **A caller that left is noticed at a write,** and the first write after it leaves still succeeds. So its place is free at the second
  snapshot, up to 10 s later. 30 visits of the Overview in 2 s took all 20 places (measured in T41): the next ones got `503`, and the
  console had its stream again after its pause.
- **An outage shows within a scrape and a snapshot,** 5 s each, so about 10 s at the very worst and 5 s on average. Measured in T41
  under 300 requests/s, 10 outages of an issuer: shown 1.6 to 7.7 s after `issuer_down` in the log, the end 1.3 to 7.9 s after
  `issuer_up`. With `admin` stopped, the figures turned grey 12.0 s after the last snapshot, and were live again 18 s after its start,
  as the pause between the tries had grown.
- **`admin` stops while it serves the console itself** (tried in T42 in Compose): the stream closes at once, the badge says
  `reconnecting`, the figures turn grey, and a screen with a `GET` says that there is no answer. It was live again 11 s after
  the start. Behind the dev server's proxy the stream had stayed open (lesson L71).
- **A card number in the wrong field.** Fields 37 and 42 are shown as sent, and section 20 names what can't be told apart there.
- **Any program on this machine** can read the API. It holds masked numbers of test cards.

**Tests.** `openapi.yaml` passes two validators, and the types made from it compile (T36). `admin` (T37b): `AdminApiTest` against PostgreSQL
with the migrations of `switch` and the user of `console-reader.sql`, `IssuersTest` against a scripted Prometheus, `RequestTest` for the
cursor and settings, `LiveAdminTest` by hand against a running `admin` (`ADMIN_LIVE_URL`). Each answer is checked against the file by
`networknt/json-schema-validator`, which reads the JSON Schema 2020-12 of OpenAPI 3.1 and runs on the Jackson 3 that Boot 4 brings. The
tests close every object, as the file alone would let a leaked column pass. Rejected: `swagger-request-validator` 3.0.0, now only a new name
for `openapi-request-validator`, which brings Jackson 2, a parser of its own and a cache for what one schema check does.
The limits (T43): the pool of 5 and its 2 s, a start without the database, the 5 s of a statement with the user's own limit off, and that no
setting of Spring's changes them. The stream (T41): `LiveTest` for each figure against a scripted Prometheus, `StreamsTest` for the places, the one read for all,
the rest without a stream, a read that ends with an `Error` and a stream that hears nothing, and `StreamApiTest` over HTTP with the real program: the order of the events, each line against the file,
the 21st stream, a caller that does not read while another goes on, Prometheus gone and back, and the shutdown. The four
metrics (T37a): `IssuerLinkTest` through connect, silence, a new connection, a shutdown and faults of the link thread, with a clock that the test
moves; `InFlightTest` for what is timed and what is heard; `MetricsTest` over HTTP; an outage by hand in Compose. The console's files
(T42): `ConsoleFilesTest` over HTTP with the real program and a folder laid out as Vite's, for the cache headers, the fallback,
what is not found, the policy, `HEAD`, the host and the limits on the folder; the browser test of section 45 against the image. `LiveAdminTest` passed
against the `admin` of Compose in T42.

**Open questions.** None.

## 47. What the console reads, its indexes and its database user

**Decision.** Migration `V8` adds eight indexes for the console. `admin` logs in as `console_reader`, who can read the columns it needs and
no others, and change nothing. Built in T37a.

**Why.** Without an index a search reads the whole journal, in the database that payments wait for. With a user of its own, a
fault in `admin` can't change a row or read a card number. Rejected:

- An index for the terminal ID. It would be written twice for each payment, for a search that the time range nearly does. The filter is
  dropped.
- Full indexes on the state and the response code. Nearly all rows are approved, and the newest approved ones are found without an index.
  Partial ones leave them out, so an approved payment costs nothing there.
- A copy of the database for reading. That is the answer at a much higher load, not here.
- The user made by a migration. Users belong to the whole server and not to one database, a migration would need the right to make them, and
  a password would have to get into it.

**Behaviour.** Everything sorts by `(received_at, id)`, and the cursor is that pair. Tried in T36 on PostgreSQL 18.7 with 2 million rows in
`journal`, 4 million in `journal_event`, 200,000 in `reversal` and 106,000 in `saf`, nearly 100,000 of them `PENDING`, as `console_reader`:

| Search                      | Before `V8`                  | Index                                                                   | With it                         |
| --------------------------- | ---------------------------- | ----------------------------------------------------------------------- | ------------------------------- |
| Newest, and a time range    | Range: 1.3 million rows read | `journal_received (received_at, id)`                                    | Under 1 ms                      |
| RRN                         | Whole table                  | `journal_rrn (rrn)`                                                     | Under 1 ms                      |
| STAN                        | 0.4 ms                       | `journal_idempotency_key`, by a skip scan over the acquirers            | Under 1 ms                      |
| Last 4 digits               | 480,000 rows read            | `journal_last4 (right(pan_masked, 4), received_at, id)`                 | 1 ms                            |
| State                       | Rare ones: whole table       | `journal_state (state, received_at, id)`, not `APPROVED` or `FORWARDED` | Under 1 ms                      |
| State `FORWARDED`           | Not tried                    | `journal_unfinished` (section 34)                                       | Under 1 ms                      |
| State `APPROVED`, code `00` | Not tried                    | `journal_received`: the newest rows are nearly all approved             | Under 1 ms                      |
| Response code               | Rare ones: whole table       | `journal_code (response_code, received_at, id)`, not `00`               | Under 1 ms                      |
| State, last 4 and range     | Not tried                    | `journal_last4`; 41 rows read in vain                                   | 1.4 ms                          |
| One transaction             | Under 1 ms                   | `journal_pkey`, `saf_journal_key`                                       | Under 1 ms                      |
| Its trail                   | Whole table                  | `journal_event_journal (journal_id)`                                    | Under 1 ms                      |
| Its `0400`s                 | Whole table                  | `reversal_journal (journal_id)`                                         | Under 1 ms                      |
| Advices, 100,000 waiting    | Whole table, 39 ms           | `saf_waiting (state, created_at, id)`, not `DONE`                       | 5 ms                            |
| Dead letters                | 1.5 ms, sorted               | The same                                                                | 42 ms, the first read from disk |

- **The list of issuers** reads its table whole. It has at most 64 rows.
- **How many advices wait** comes from the metrics and not from a query: with 100,000 of them a count reads them all.
- **The statement repeats the condition of the partial index** where the planner can't see it: `state <> 'DONE'` beside `state = ?`.
- **`plan_cache_mode = force_custom_plan`** for this user. A plan made once for any state can't use an index that leaves some states out.

**What the indexes cost the switch.** Four of the eight are written for every payment: the trail's twice, the other three at the insert and again at the update,
as no update of a journal row was "heap-only" before either. Two statements for each payment, 8 clients, 9 s each, in a container on the laptop:

| Indexes            | Log records for a payment | Log bytes for a payment | Payments/s in the two runs |
| ------------------ | ------------------------- | ----------------------- | -------------------------- |
| As today           | 19.5 and 19.7             | 6,900 and 8,000         | 1,077 and 1,221            |
| With the console's | 27.6 and 27.7             | 11,500 and 12,200       | 890 and 1,138              |

The records are certain. The payments/s are not: the two runs of today's indexes are as far apart as the two rows. So T37a measured the
whole switch on the laptop, with and without `V8` (`BENCHMARKS.md`): 40% more records and about 35% more bytes in the log for a payment, 0.3 ms more at the
median, and p99 from 40.8 to 42.5 ms at 600 requests/s and from 43.7 to 47.8 ms at 700. So the target of 50 ms holds, with less room at 700. The
short stalls came with both builds. The 2,000 requests/s of EC2 were measured without these indexes, and it says so there.
`saf_waiting` was added after the trial above; it is written for an advice only.

**The user** is made by one file, `admin/db/console-reader.sql`, run by `psql` as the owner of the tables, after `migrate`: by the service
`console-user` in Compose and by the tests. It can run again, which also sets a new password. It reads the password from `CONSOLE_DB_PASSWORD`
itself, so that it is on no command line, and stops with a message if that is empty. The rest of it:

```sql
SELECT 'CREATE ROLE console_reader' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'console_reader') \gexec
ALTER ROLE console_reader LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
  CONNECTION LIMIT 10 PASSWORD :'password';
ALTER ROLE console_reader SET default_transaction_read_only = on;
ALTER ROLE console_reader SET statement_timeout = '5s';
ALTER ROLE console_reader SET lock_timeout = '2s';
ALTER ROLE console_reader SET plan_cache_mode = 'force_custom_plan';
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM console_reader;
REVOKE TEMPORARY ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT SELECT (id) ON issuer TO console_reader;
GRANT SELECT (id, acquirer_id, stan, transmitted_at, state, pan_masked, processing_code, amount, currency,
  local_time, local_date, rrn, terminal_id, merchant_id, issuer_id, issuer_stan, issuer_transmitted_at,
  response_code, auth_code, received_at, updated_at) ON journal TO console_reader;
GRANT SELECT ON journal_event, saf, reversal TO console_reader;
```

Tried in T36, run twice: reading `pan_ciphertext`, `pan_hash` or `issuer.host` is refused, and so are `SELECT *` on `journal` and a change to `saf`, also
after the session turned `default_transaction_read_only` off. The rights are what protects; the settings are only a second line,
as a session can change them. Temporary tables were found in T37a: everyone may make them unless the right is taken away.

**Failure modes.**

- **It can still make large objects,** as every user of PostgreSQL can, once the session has turned its read-only setting off. They take disk
  and touch no table. Named, not solved.
- **A second run takes back rights to tables,** not a role or a right to something else that someone gave by hand.
- **A new column** can't be read until it is granted. That is the safe side, and a test that reads every column of the API shows it.
- **Two filters that are each common but rarely together** can read many rows before one fits. The 5 s end it with a `503` that asks for a
  narrower search.
- **`V8` on a large journal** holds up writes while it builds the indexes: a migration runs in a transaction, where `CONCURRENTLY` can't. On 2
  million rows it is seconds, and the switch isn't running then, as it migrates before it opens its port (section 23).
- **A search takes the disk from payments.** At most 5 at a time, 5 s each.

**Tests.** By hand in T36, as above. `JournalPlanTest` in `admin`, as `console_reader` on 10,000 rows with a long queue: the plan of each search,
detail and list of advices that `Journal` sends, with its index and no sequential scan; only the short list of issuers is read whole. Until T43 it was a test of `switch` with the statements written out again, which would have
missed a change of the real ones. `ConsoleReaderTest` in `switch` (T37a): each refused read and write beside one that is allowed; the script twice and without a password.
`SafStoreTest`: the claim of section 31 still on `saf_due` and the read of section 39 on `saf_open`, beside the new `saf_waiting`.

**Open questions.** What the indexes cost at 2,000 requests/s and with a journal that no longer fits in memory. Whether to measure on EC2 again:
the user decides.

## 48. The settlement file

**Decision.** `switch settle --date <yyyy-mm-dd> --out <directory>` writes `settlement-<date>.csv`: the purchases approved
up to the end of that UTC day that were in no file yet, and the reversals of purchases that an earlier file held. Each movement
of money is in one file, once.

**Why.** A ledger needs movements, not states, and needs each of them once however often the command runs. So the database keeps
what has been put into a file, and a unique key enforces the "once". Rejected: a file worked out from the journal by date alone,
where a purchase reversed a day later silently drops out of a file that was made again, and a late commit can be in none;
a flag on `journal`, which would make this command write the rows the switch works on; a schedule inside the switch, which is
one more thing that can go wrong in the program that takes payments.

**Behaviour.** `V9__settlement.sql` adds `settlement` (the day and when it was made) and `settlement_item` (the day, the journal
id and `SALE` or `REVERSAL`), unique on the journal id and the kind.

- **A sale** is a row that is `APPROVED`, with `updated_at` before midnight UTC after the day, and no `SALE` item. `updated_at` of
  an approved row is the time of its approval. There is no lower bound, so a missed day or a late commit is in the next file.
- **A reversal** is a `SALE` item whose row is now `REVERSING` or `REVERSED` and that has no `REVERSAL` item. An `0400` counts from
  its commit (section 32), whether or not the issuer has confirmed. A purchase reversed before it was settled is in neither way.
- **One statement** makes the day and its items, so both are one commit and one view of the journal. It commits before the file
  is written (rule "persist before send"). A second run of the day adds nothing and writes the same bytes, so a lost file can be
  made again.
- **Refused,** with exit code 1: a day that has not ended; a day before the newest settled one that was not settled itself.
- **Two runs at once:** of one day, the second waits on the primary key and then only writes the file; of two days that pick the same
  rows, the unique key rolls one back as a whole, and it says to run it again. Two that pick nothing in common both commit.
- **No foreign key from `settlement_item` to `journal`.** Its check would lock each journal row until the whole day is committed,
  and the statement that finishes a reversal advice locks its row `FOR UPDATE` with a wait of 1 s (section 31). The ids are selected
  from `journal` by the statement that writes them, and no row of `journal` is deleted.
- **Exit codes:** 0 written, 1 refused, 2 failed. It never migrates, and needs no card keys: the file has the masked number only.

The file is CSV in UTF-8 with CRLF, quoted as in RFC 4180:

| Line                 | Fields after the first                                                                                                     |
| -------------------- | -------------------------------------------------------------------------------------------------------------------------- |
| `HEADER`             | Day, time the day was settled                                                                                              |
| `SALE` or `REVERSAL` | Journal id, acquirer id, STAN, transmitted at, issuer id, masked card, processing code, amount, currency, authorization code, RRN, merchant id, terminal id |
| `TOTAL`              | Issuer id, currency, count and sum of sales, count and sum of reversals                                                   |
| `TRAILER`            | Number of `SALE` and `REVERSAL` lines                                                                                      |

Sales come first, each kind by journal id. Amounts are minor units. The file is written beside its name and renamed, so a reader
finds the old one or the new one; a file without its `TRAILER` is not whole. A sum that no `long` holds stops the file.

**What it costs.** On 2 million rows on the laptop: 41 s for a first day of 2 million sales, file of 277 MB included, and 2 s for
10,000 new sales on top of 2 million settled ones. The second figure is the price of looking at all history, and it grows with the
journal, which nothing deletes (section 20). The limits are in section 19.

**Failure modes.**

- **A plan that never ends.** Written with `NOT EXISTS`, the statement ran for minutes on an empty `settlement_item`: the planner
  took the table for empty and read all of it once for each journal row, while the statement itself was filling it. That is every
  first day. It is written with `EXCEPT` and `INTERSECT`, which have no such plan.
- **A failed or unknown commit** writes no file. Running it again is safe either way.
- **A disk that hangs** while the file is written would keep a transaction open, which holds back vacuum and any later
  migration. The server ends that session after 60 s; the next run writes the file.
- **A first run of a large backlog** writes much log, and the switch's commits wait for the log flush (section 23). The figures
  above were measured with no switch running, so settle such a backlog at a quiet hour.
- **The file could not be written** after the commit: the day is settled, and the next run writes it.
- **Text from an acquirer** (merchant id, terminal id, RRN) is in the file as sent. A program that reads it as data is safe; a
  spreadsheet could take a leading `=` for a formula.

**Tests.** `SettlementStoreTest`: the states, the edge of the day, reversals, a second run, two runs at once, a failed statement,
and that no journal row is locked. `SettlementFileTest`: quoting, totals, overflow. `SettleCommandTest`: arguments, refusals,
same bytes again, no migration, no half file. `CardDataLeakTest` searches the file for card numbers.

**Open questions.** When to run it, and who fetches the file: whoever builds the ledger.
