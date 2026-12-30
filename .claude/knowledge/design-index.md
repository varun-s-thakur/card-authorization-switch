Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Design index

Read this index, not the whole design file: it tells you which line range of `docs/design.md` to read
for the task at hand. Written by T01. Later design tasks (T06, T12, T18, T36) add their sections here,
with the same columns.

After any edit to `docs/design.md`, correct the line ranges here. To list the section starts:
`Select-String '^## ' docs/design.md`.

| #   | Section                              | Lines     | Read when                                                                                            |
| --- | ------------------------------------ | --------- | ---------------------------------------------------------------------------------------------------- |
| 1   | Scope and how to read this file      | 3-31      | Adding a section, or writing public text about the project                                           |
| 2   | Language: Java 25                    | 33-57     | Build setup; time, money or preview-feature questions                                                |
| 3   | TCP layer: plain blocking sockets    | 59-76     | Someone proposes Netty or NIO; milestone 5 profiling                                                 |
| 4   | ISO 8583 parser: our own             | 78-93     | Someone proposes a parser library                                                                    |
| 5   | Database: PostgreSQL 18, plain JDBC  | 95-114    | Why PostgreSQL and plain JDBC; details are in 20 to 23                                               |
| 6   | Tests: JUnit 5, AssertJ              | 116-141   | Setting up tests, writing a random or fuzz test                                                      |
| 7   | Build: Gradle with four modules      | 143-179   | Any build file, CI or build tool change                                                              |
| 8   | Spring Boot only in `admin`          | 181-196   | Adding a dependency; milestone 7                                                                     |
| 9   | Logging: `System.Logger`             | 198-240   | Writing any log line                                                                                 |
| 10  | Message subset                       | 242-289   | MTIs, response codes, who sends what, what each milestone answers                                    |
| 11  | Framing                              | 291-326   | `FrameReader`, `FrameWriter`                                                                         |
| 12  | Encoding, bitmaps and field formats  | 328-394   | `iso` encoder, decoder, bitmap, field rules; the golden frame                                        |
| 13  | Which fields each message carries    | 396-441   | Building or checking any message; the error-reply rule for `30` and `12`                             |
| 14  | Reading a message, bad input         | 443-536   | Decoder results, order of checks, which fault gets which answer, fault count                         |
| 15  | Connections                          | 538-655   | Threads, queues, deadlines, watchdog, close and shutdown; T09a, T09b                                 |
| 16  | Echo and the milestone 1 demo        | 657-703   | `EchoClient`, the `acquirer-sim echo` command and its exit codes                                     |
| 17  | Card numbers: masking and test cards | 705-740   | Anything that holds, prints or generates a card number                                               |
| 18  | Modules and public types             | 742-823   | Creating a class or package; module dependencies                                                     |
| 19  | Limits and timeouts                  | 825-985   | Adding or changing any limit, queue or timeout                                                       |
| 20  | Journal schema                       | 987-1076  | T07; any migration, table or column; T13, T15, T36                                                   |
| 21  | States of an authorization           | 1078-1167 | T07, T09b, T13; any state change, what is sent after which commit, failed commits                    |
| 22  | Card numbers at rest                 | 1169-1213 | T07; keys, encryption, HMAC, `.env.example`                                                          |
| 23  | Database access                      | 1215-1300 | T07; pool, time limits, new libraries of milestone 2, migrations at the start                        |
| 24  | Issuer links                         | 1302-1367 | T09a; connecting, what `send` reports, keep-alive echo, faults of an issuer; T20                     |
| 25  | Matching an answer                   | 1369-1425 | T09a; in-flight map, its cap, late and mismatched answers; T13                                       |
| 26  | Routing by card range                | 1427-1470 | T09b; route table, `LISTEN/NOTIFY`, `14` and `no_route`                                              |
| 27  | Handling an authorization            | 1472-1553 | T09b; order of the steps, handler threads, half-close, shutdown order                                |
| 28  | The year of field 7                  | 1555-1582 | T07, T14; the idempotency key                                                                        |
| 29  | Issuer simulator and demo            | 1584-1715 | T08, T10, T19, T22; `issuer-sim`, its outages, `authorize`, `TestCards.deck`, `compose.yaml`         |
| 30  | No usable answer: `68`               | 1717-1775 | T13; `TIMED_OUT`, `REVERSING`, `REVERSED`; `68` and `94` from an issuer; late answers                |
| 31  | Reversal advice and the SAF worker   | 1777-1884 | T13, T20, T21; `saf`, claim and lease, `0420`/`0421`/`0430`, can an `0420` overtake its `0100`       |
| 32  | An acquirer's `0400`                 | 1886-1970 | T15; `reversal`, what each state does with an `0400`, an `0400` before its `0100`                    |
| 33  | Copies of a request                  | 1972-2034 | T14; a copy in flight, a copy after the end, a reused key with other content                         |
| 34  | Unfinished rows                      | 2036-2088 | T15; crash, failed commit, the sweep and its index                                                   |
| 35  | When an issuer is up or down         | 2090-2170 | T20, T22; proving echo, 25 s of silence, `91`, what SAF does meanwhile, pauses between connects      |
| 36  | Back-off and dead letters            | 2172-2297 | T21, T22, T25; pauses of an advice, what counts as a refusal, `DEAD_LETTER`, a database that is down |
| 37  | `requeue`                            | 2299-2356 | T21; the command, its statement, exit codes                                                          |
| 38  | Load mode of the acquirer simulator  | 2358-2447 | T24, T27, T33; `acquirer-sim load`: schedule, coordinated omission, caps, report, histogram          |
| 39  | Metrics                              | 2449-2531 | T25 to T28; `/metrics`, names and labels, the endpoint's limits, the read of the advice queue        |
| 40  | Prometheus, dashboard, alerts        | 2533-2590 | T26, T31, T33; `monitoring/`, both Prometheus files, each alert and its threshold                    |
| 41  | One `docker compose up`              | 2592-2659 | T31, T32, T34; `Dockerfile`, `compose.yaml`, start order, settings and keys, `switch migrate`        |
| 42  | One EC2 instance for the benchmark   | 2661-2762 | T32, T33, T34; `infra/`, instance type, first start, cost, destroy, what stays behind                |
