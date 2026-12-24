# Design: card authorization switch

## 1. Scope and how to read this file

**Decision.** This file records every design decision with its reason. It is written one milestone at a
time, before the code. Sections 2 to 9 cover the stack. Sections 10 to 19 cover milestone 1: the switch
and the acquirer simulator speak ISO 8583 over TCP and prove it with an `0800/0810` echo.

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

Later milestones add: the journal, routing and card encryption (milestone 2); timeouts, reversals and
duplicates (milestone 3); store-and-forward (milestone 4).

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

**Behaviour.** Nothing in milestone 1 touches a database. The schema, pool size and timeouts are designed
at the start of milestone 2.

**Failure modes.** Covered in the milestone 2 design.

**Tests.** From milestone 2, against `postgres:18-alpine` in Testcontainers.

**Open questions.** Schema, pool size, statement timeouts: decided in T06.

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

**Failure modes.** Socket buffers differ between Windows and Linux, so a test that relies on a write
blocking can pass on one and hang on the other. Such a test sets small buffers and keeps sending until
the write blocks.

**Tests.** Not applicable.

**Open questions.** JUnit 6 is available. The project stays on the newest 5.x for now; moving is a version
change in the catalog, and the user decides.

## 7. Build: Gradle with four modules

**Decision.** The Gradle wrapper (9.x), Kotlin DSL and a version catalog. Modules: `iso`, `switch`,
`issuer-sim`, `acquirer-sim`. Shared build settings live in one convention plugin in `build-logic`.

**Why.** The three programs share message code but run as separate processes, as they would in real life.
Rejected: Maven, which is more verbose for shared settings; a single module, which would let the switch
reach into simulator code.

**Behaviour.**

- Toolchain Java 25, `options.release = 25`, `-Xlint:all -Werror`.
- Versions live only in `gradle/libs.versions.toml`.
- The wrapper carries the distribution's SHA-256.
- `iso`, `switch`, `issuer-sim` and `acquirer-sim` have no Spring or web dependency.
- Build-time tools, both added in T02:
  - **Spotless** (plugin 8.12.0) with google-java-format 2.0.0, default style. One format, nothing to
    configure. `build` fails on a badly formatted Java file or an unused import, which `javac` does not warn
    about; `spotlessApply` fixes it. Spotless's changelog requires google-java-format 1.30.0 or newer on
    JDK 25.
  - **Error Prone** 2.54.0, through the `net.ltgt.errorprone` plugin: bug patterns the compiler accepts.
    Its own CI at that release runs on JDK 25.
- Line endings are LF on every system (`.gitattributes`); only `.bat` files are CRLF.
- The programs and the tests start with `-Duser.timezone=UTC`.
- The build never downloads a JDK: JDK 25 must be installed.
- CI runs `./gradlew build` and the hook tests on Linux, on every branch push and pull request.

**Failure modes.** A build tool lags behind the JDK and breaks the build. The tool is then left out and
the reason written here, instead of lowering the JDK.

**Tests.** The build itself, locally and in CI.

**Open questions.** None.

## 8. Spring Boot only in `admin`

**Decision.** Spring Boot appears only in the `admin` module (milestone 7), a separate process with a
read-only API.

**Why.** The message path stays small, starts fast and is easy to profile. Rejected: Spring in the switch,
which would add a container, proxies and its own thread pools to a program that has one job.

**Behaviour.** The four modules of milestone 1 use constructors for wiring and a `main` method that builds
the objects.

**Failure modes.** A dependency added to `iso` spreads to every module, so `iso` has none beyond the JDK.

**Tests.** None in milestone 1.

**Open questions.** None until milestone 7.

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
acceptable while only the loopback address is served; milestone 5 counts refusals in a metric.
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
| `0400` | Reversal request           | Acquirer to switch, switch to issuer | `0410`   |
| `0420` | Reversal advice            | Switch to issuer only                | `0430`   |
| `0421` | Reversal advice, repeated  | Switch to issuer only                | `0430`   |

An `0421` has the same content as its `0420`; only the MTI differs.

The switch's **acquirer port accepts these requests: `0800`, `0100`, `0400`.** Section 14 says what
happens to anything else.

| Code | Meaning                | Milestone 1 use                                                 |
| ---- | ---------------------- | --------------------------------------------------------------- |
| `00` | Approved, or echo OK   | Echo                                                            |
| `05` | Do not honour          | Not sent                                                        |
| `12` | Invalid transaction    | Request type not accepted on this port; field 70 is not `301`   |
| `14` | Invalid card number    | Not sent                                                        |
| `30` | Format error           | A field is malformed, missing or not allowed                    |
| `51` | Insufficient funds     | Not sent                                                        |
| `61` | Over the card's limit  | Not sent                                                        |
| `68` | Response received late | Not sent                                                        |
| `91` | Issuer unavailable     | Every valid `0100` and `0400`, because there are no issuers yet |
| `94` | Duplicate              | Not sent                                                        |
| `96` | System error           | Not sent                                                        |

Answering `91` is the honest placeholder: the request never left the switch, so there is nothing to
reverse. No state changes, so nothing has to be stored before the reply goes out.

**Failure modes.** Someone reads the `91` as a real outage. The switch logs `event=no_route` with it.

**Tests.** `IsoCodecRoundTripTest` (T03) covers every MTI; `AcquirerHandlerTest` (T04b) covers the codes
sent in milestone 1.

**Open questions.** Routing replaces the fixed `91` in T09.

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
| 2     | Card number (PAN)         | n..19, LLVAR | 12 to 19 digits. The Luhn check is not a format rule: the switch does it in milestone 2 and answers `14`                                                           |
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
one (the idempotency key) must infer it, and the 31 December to 1 January case belongs to that design.

**Tests.** `BitmapTest`, `FieldFormatTest`, `IsoCodecRoundTripTest` (T03).

**Open questions.** How the year is inferred: T06 and T12.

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

| Effect      | Outcomes                                                                                                                  |
| ----------- | ------------------------------------------------------------------------------------------------------------------------- |
| Adds 1      | An unreadable message dropped; a `30` sent; a `12` sent, for either reason; an invalid response dropped                   |
| Resets to 0 | Any other answer to a request (`00` and `91` in milestone 1); a valid response that matches its request                   |
| No change   | A valid response that matches nothing. A late answer is normal from milestone 3 and says nothing about the peer's quality |

Faults that close the connection at once never reach the count. If the 10th fault has an answer, that
answer is queued first and the connection then closes in the orderly way described in section 15.

**Events of the handler.** At `WARNING`: `unreadable_message` (fault, field, offset, length),
`request_refused` (`rc`, with the reason or the violations), `invalid_response` (violations),
`unmatched_response`, and `no_route` for each `91`. At `DEBUG`: `echo`. A violation is printed as field
number and kind. The STAN is added when it passed its format rule.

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
answer and the order of checks in `AcquirerHandlerTest` (T04b).

**Open questions.** Whether the issuer side uses the same limit of 10: T06.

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
  that closes the listener; the main thread only waits for that. The hook is registered before the port
  opens, and waits up to 5 s for a start that is still under way.
- **Reading.** The reader reads a frame, decodes it and calls a `MessageHandler` with the connection's id,
  which returns an optional answer and its effect on the fault count (add, reset, none). In milestone 1 the
  handler runs on the reader thread, because it never blocks.
- **Read timeouts.** The first byte of a frame may take 120 s (idle timeout); then the connection closes.
  The rest of the frame shares one 5 s deadline. Before **each** read the time left becomes the socket
  timeout:
  - round it **up** to whole milliseconds, so it is at least 1 ms;
  - if the time left is zero or negative, throw the timeout **without reading**.
- **Writing.** The outbound queue holds 64 frames. Adding never waits: if the queue is full, the peer isn't
  reading, and the connection closes with `event=outbound_full`. A wake-up entry (below) does not count
  towards the 64. The writer waits on the queue for at most
  1 s at a time. A close also puts an empty wake-up entry in the queue, so the writer notices at once.
- **Write deadline.** Before each write the writer registers a task with the `write-watchdog`, one platform
  thread. If the write hasn't returned after 5 s, the task closes the socket and the write fails. The
  writer cancels the task when the write returns.
- **Orderly close** (after the 10th fault, and at shutdown). Handle no new message, but finish the one in
  hand and queue its answer; let the writer empty the queue; signal the end of output (`shutdownOutput`);
  discard what the peer still sends until it closes; then close. The socket closes when both the writer is
  done and the peer has closed, in either order. A bad frame during the drain is discarded like other
  input. All of it within one 5 s drain deadline, which the watchdog thread also keeps, after which the
  socket is closed anyway. So the watchdog holds at most two tasks for a connection.
- **Any other close** closes the socket at once. That makes both threads fail out of their socket calls.
  Cleaning up happens once: remove the connection from the registry and release its permit.
- **Shutdown.** Stop accepting, close every connection in the orderly way at the same time, then stop the
  watchdog. One deadline, the drain timeout and 1 s, covers the wait for the accept loop and for the
  connections' threads.
- `TCP_NODELAY` is on: frames are small and should not wait for each other.

**Failure modes.**

- **`setSoTimeout(0)` means wait for ever.** Converting the last 0.9 ms of a deadline to milliseconds by
  truncation gives 0, and the deadline becomes an endless read. Hence the rounding up, and the check
  before reading.
- **A lost last answer.** Closing a socket that still has unread input makes TCP send a reset, which drops
  what is still in the send buffer. The orderly close discards that input first.
- **A peer that stops sending but still reads** (half-close) is treated as a disconnect: answers not yet
  written are dropped.
- **A leaked permit.** A connection that ends without releasing its permit lowers the cap for good. The
  release runs exactly once, whichever thread ends first.
- **A watchdog that fires late,** after its write returned, would close a healthy connection. The writer
  cancels the task as soon as the write returns, and the task closes the socket only if that same write is
  still running.
- **Too little time to stop.** The close takes 7 s at most: 6 s for the threads and 1 s for the watchdog.
  A start still under way adds up to 5 s. It takes that long only if a peer doesn't close its end. Windows
  ends a program about 5 s after its console window is closed, so the last lines can then be missing;
  Ctrl+C has no such limit. No state depends on the close. A container needs a stop timeout above 12 s,
  and Docker's default is 10 s: T31 sets it.
- **No memory left in `accept`.** Only an `IOException` from `accept` is tried again. An
  `OutOfMemoryError` there ends the accept loop while the process goes on; the JVM prints its stack trace.
  T31 decides whether the JVM should exit instead.
- **A slow handler** would stop the reader. Milestone 2 has handlers that wait for an issuer, so T06 must
  move them off the reader thread.
- **The same stall elsewhere.** Any code that reads and writes one socket at once, such as the issuer links
  of milestone 2 or a simulator, needs one of the two on a platform thread.

**Tests.** `FrameReaderTest` (T04a) for the read deadline, with a time source it controls. `ConnectionTest`,
`AcquirerListenerTest`, `ShutdownTest`, `WriteWatchdogTest` (T04a). `ConnectionTest` checks that the writer
is not a virtual thread, because the stall itself shows only on Windows and only sometimes.

**Open questions.** Which threads run the handlers, and how many at a time: T06. Whether a peer that
half-closes should still get its answers: T06. Whether the writer can be virtual again on a newer JDK.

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
can't block. A mode that sends without waiting
(load, milestone 5) will need one.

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

**Open questions.** Encryption at rest and the matching hash: T06.

## 18. Modules and public types

**Decision.** `iso` is a library that needs only the JDK. The three programs depend on it and not on each
other. The base package is `cardswitch`.

**Why.** Framing is part of the wire format and all three programs need it, so it lives in `iso`. `switch`
is a Java keyword and can't be a package name, so that module uses `cardswitch.server`. Rejected: a
separate module for framing, which would hold a few small classes; Java module descriptors
(`module-info.java`), because package-private classes hide enough.

**Behaviour.**

| Module         | Package                | Public types in milestone 1                                                                                                              |
| -------------- | ---------------------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| `iso`          | `cardswitch.iso`       | `Mti`, `Field`, `ResponseCode`, `IsoMessage` and its builder, `IsoCodec`, `DecodeResult`, `Violation`, `StructuralFault`, `Pan`          |
| `iso`          | `cardswitch.iso.frame` | `FrameReader`, `FrameWriter`, `FrameLimits`, `FrameException` and its subtypes                                                           |
| `iso`          | `cardswitch.iso.card`  | `Luhn`, `TestCards`                                                                                                                      |
| `switch`       | `cardswitch.server`    | `SwitchMain`, `SwitchConfig`, `AcquirerListener`, `MessageHandler`, `AcquirerHandler`, `SwitchLogManager`                                  |
| `acquirer-sim` | `cardswitch.acquirer`  | `AcquirerSimMain`                                                                                                                        |
| `issuer-sim`   | `cardswitch.issuer`    | `IssuerSimMain`: a stub that prints "not implemented yet" and exits with 2, until T08                                                    |

- `Bitmap`, the field formats and `PresenceRules` are package-private in `cardswitch.iso`.
- Types in the program modules are public only where a test or `main` in another package needs them.
- `IsoMessage` can't be changed once built. Its builder checks each field's format and refuses a field set
  twice. It does **not** check presence, because `Invalid` carries incomplete messages. `IsoCodec.encode`
  does, and throws if a message breaks section 13: sending one is a bug in our code, not bad input.
- `iso` also has test fixtures, used by the tests of other modules: `SampleMessages`, one valid message per
  MTI, and `Wire`, which builds bytes that the encoder refuses to.
- The one use of a program module by another is in tests: `acquirer-sim` uses `switch` (section 16).

**Failure modes.** A simulator that shares the switch's message code also shares its mistakes, so two of
our programs agreeing proves little. The golden frame in section 12 is the independent check.

**Tests.** The build fails if a module uses another it doesn't declare.

**Open questions.** None.

## 19. Limits and timeouts in milestone 1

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
| Echo client: connect                     | 3 s         | Exit code 2                                              | 16      |
| Echo client: wait for an answer          | 5 s         | Exit code 1                                              | 16      |
| Echo client: echoes in one run           | 1,000,000   | Exit code 2                                              | 16      |

The values are fields of `FrameLimits` and `SwitchConfig`, with these defaults, so tests can use small
ones. The last three waits of the shutdown and the echo client's three are constants or option limits.
`SwitchConfig` refuses a time below 1 ms, which would become a socket timeout of 0, or above 1 day, and a
count of 0. In milestone 1 only the address and port can be set on the switch's command line.

`accept` is the one call without a timeout: it waits until a connection comes or shutdown closes the
listener.

**Failure modes.** The idle timeout must be longer than the time between a peer's echoes, or a healthy
quiet link closes. No peer sends periodic echoes yet; milestone 4 sets that interval well under 120 s.

**Tests.** Each limit is tested where its section says.

**Open questions.** All values are first estimates. Milestone 5 measures.
