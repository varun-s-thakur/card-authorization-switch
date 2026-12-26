Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Design index

Read this index, not the whole design file: it tells you which line range of `docs/design.md` to read
for the task at hand. Written by T01. Later design tasks (T06, T12, T18, T36) add their sections here,
with the same columns.

After any edit to `docs/design.md`, correct the line ranges here. To list the section starts:
`Select-String '^## ' docs/design.md`.

| #   | Section                              | Lines     | Read when                                                                                      |
| --- | ------------------------------------ | --------- | ---------------------------------------------------------------------------------------------- |
| 1   | Scope and how to read this file      | 3-32      | Adding a section, or writing public text about the project                                     |
| 2   | Language: Java 25                    | 34-58     | Build setup; time, money or preview-feature questions                                          |
| 3   | TCP layer: plain blocking sockets    | 60-77     | Someone proposes Netty or NIO; milestone 5 profiling                                           |
| 4   | ISO 8583 parser: our own             | 79-94     | Someone proposes a parser library                                                              |
| 5   | Database: PostgreSQL 18, plain JDBC  | 96-115    | Why PostgreSQL and plain JDBC; details are in 20 to 23                                         |
| 6   | Tests: JUnit 5, AssertJ              | 117-142   | Setting up tests, writing a random or fuzz test                                                |
| 7   | Build: Gradle with four modules      | 144-180   | Any build file, CI or build tool change                                                        |
| 8   | Spring Boot only in `admin`          | 182-197   | Adding a dependency; milestone 7                                                               |
| 9   | Logging: `System.Logger`             | 199-241   | Writing any log line                                                                           |
| 10  | Message subset                       | 243-290   | MTIs, response codes, who sends what, what each milestone answers                              |
| 11  | Framing                              | 292-327   | `FrameReader`, `FrameWriter`                                                                   |
| 12  | Encoding, bitmaps and field formats  | 329-395   | `iso` encoder, decoder, bitmap, field rules; the golden frame                                  |
| 13  | Which fields each message carries    | 397-442   | Building or checking any message; the error-reply rule for `30` and `12`                       |
| 14  | Reading a message, bad input         | 444-537   | Decoder results, order of checks, which fault gets which answer, fault count                   |
| 15  | Connections                          | 539-656   | Threads, queues, deadlines, watchdog, close and shutdown; T09a, T09b                           |
| 16  | Echo and the milestone 1 demo        | 658-704   | `EchoClient`, the `acquirer-sim echo` command and its exit codes                               |
| 17  | Card numbers: masking and test cards | 706-741   | Anything that holds, prints or generates a card number                                         |
| 18  | Modules and public types             | 743-811   | Creating a class or package; module dependencies                                               |
| 19  | Limits and timeouts                  | 813-927   | Adding or changing any limit, queue or timeout                                                 |
| 20  | Journal schema                       | 929-1015  | T07; any migration, table or column; T13, T15, T36                                             |
| 21  | States of an authorization           | 1017-1106 | T07, T09b, T13; any state change, what is sent after which commit, failed commits              |
| 22  | Card numbers at rest                 | 1108-1152 | T07; keys, encryption, HMAC, `.env.example`                                                    |
| 23  | Database access                      | 1154-1227 | T07; pool, time limits, new libraries of milestone 2, migrations at the start                  |
| 24  | Issuer links                         | 1229-1294 | T09a; connecting, what `send` reports, keep-alive echo, faults of an issuer; T18               |
| 25  | Matching an answer                   | 1296-1352 | T09a; in-flight map, its cap, late and mismatched answers; T13                                 |
| 26  | Routing by card range                | 1354-1397 | T09b; route table, `LISTEN/NOTIFY`, `14` and `no_route`                                        |
| 27  | Handling an authorization            | 1399-1478 | T09b; order of the steps, handler threads, half-close, shutdown order                          |
| 28  | The year of field 7                  | 1480-1507 | T07, T14; the idempotency key                                                                  |
| 29  | Issuer simulator and demo            | 1509-1585 | T08, T10; `issuer-sim`, `authorize`, `TestCards.deck`, `compose.yaml`                          |
| 30  | No usable answer: `68`               | 1587-1645 | T13; `TIMED_OUT`, `REVERSING`, `REVERSED`; `68` and `94` from an issuer; late answers          |
| 31  | Reversal advice and the SAF worker   | 1647-1746 | T13, T18, T21; `saf`, claim and lease, `0420`/`0421`/`0430`, can an `0420` overtake its `0100` |
| 32  | An acquirer's `0400`                 | 1748-1825 | T15; `reversal`, what each state does with an `0400`, an `0400` before its `0100`              |
| 33  | Copies of a request                  | 1827-1888 | T14; a copy in flight, a copy after the end, a reused key with other content                   |
| 34  | Unfinished rows                      | 1890-1942 | T15; crash, failed commit, the sweep and its index                                             |
