Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Design index

Read this index, not the whole design file: it tells you which line range of `docs/design.md` to read
for the task at hand. Written by T01. Later design tasks (T06, T12, T18, T36) add their sections here,
with the same columns.

After any edit to `docs/design.md`, correct the line ranges here. To list the section starts:
`Select-String '^## ' docs/design.md`.

| #   | Section                              | Lines     | Read when                                                                                                  |
| --- | ------------------------------------ | --------- | ---------------------------------------------------------------------------------------------------------- |
| 1   | Scope and how to read this file      | 3-32      | Adding a section, or writing public text about the project                                                 |
| 2   | Language: Java 25                    | 34-58     | Build setup; time, money or preview-feature questions                                                      |
| 3   | TCP layer: plain blocking sockets    | 60-77     | Someone proposes Netty or NIO; milestone 5 profiling                                                       |
| 4   | ISO 8583 parser: our own             | 79-94     | Someone proposes a parser library                                                                          |
| 5   | Database: PostgreSQL 18, plain JDBC  | 96-115    | Why PostgreSQL and plain JDBC; details are in 20 to 23                                                     |
| 6   | Tests: JUnit 5, AssertJ              | 117-142   | Setting up tests, writing a random or fuzz test                                                            |
| 7   | Build: Gradle with four modules      | 144-180   | Any build file, CI or build tool change                                                                    |
| 8   | Spring Boot only in `admin`          | 182-197   | Adding a dependency; milestone 7                                                                           |
| 9   | Logging: `System.Logger`             | 199-241   | Writing any log line                                                                                       |
| 10  | Message subset                       | 243-290   | MTIs, response codes, who sends what, what each milestone answers                                          |
| 11  | Framing                              | 292-327   | `FrameReader`, `FrameWriter`                                                                               |
| 12  | Encoding, bitmaps and field formats  | 329-395   | `iso` encoder, decoder, bitmap, field rules; the golden frame                                              |
| 13  | Which fields each message carries    | 397-442   | Building or checking any message; the error-reply rule for `30` and `12`                                   |
| 14  | Reading a message, bad input         | 444-537   | Decoder results, order of checks, which fault gets which answer, fault count                               |
| 15  | Connections                          | 539-656   | Threads, queues, deadlines, watchdog, close and shutdown; T09a, T09b                                       |
| 16  | Echo and the milestone 1 demo        | 658-704   | `EchoClient`, the `acquirer-sim echo` command and its exit codes                                           |
| 17  | Card numbers: masking and test cards | 706-741   | Anything that holds, prints or generates a card number                                                     |
| 18  | Modules and public types             | 743-824   | Creating a class or package; module dependencies                                                           |
| 19  | Limits and timeouts                  | 826-986   | Adding or changing any limit, queue or timeout                                                             |
| 20  | Journal schema                       | 988-1077  | T07; any migration, table or column; T13, T15, T36                                                         |
| 21  | States of an authorization           | 1079-1168 | T07, T09b, T13; any state change, what is sent after which commit, failed commits                          |
| 22  | Card numbers at rest                 | 1170-1214 | T07; keys, encryption, HMAC, `.env.example`                                                                |
| 23  | Database access                      | 1216-1301 | T07; pool, time limits, new libraries of milestone 2, migrations at the start                              |
| 24  | Issuer links                         | 1303-1368 | T09a; connecting, what `send` reports, keep-alive echo, faults of an issuer; T20                           |
| 25  | Matching an answer                   | 1370-1426 | T09a; in-flight map, its cap, late and mismatched answers; T13                                             |
| 26  | Routing by card range                | 1428-1471 | T09b; route table, `LISTEN/NOTIFY`, `14` and `no_route`                                                    |
| 27  | Handling an authorization            | 1473-1554 | T09b; order of the steps, handler threads, half-close, shutdown order                                      |
| 28  | The year of field 7                  | 1556-1583 | T07, T14; the idempotency key                                                                              |
| 29  | Issuer simulator and demo            | 1585-1716 | T08, T10, T19, T22; `issuer-sim`, its outages, `authorize`, `TestCards.deck`, `compose.yaml`               |
| 30  | No usable answer: `68`               | 1718-1776 | T13; `TIMED_OUT`, `REVERSING`, `REVERSED`; `68` and `94` from an issuer; late answers                      |
| 31  | Reversal advice and the SAF worker   | 1778-1885 | T13, T20, T21; `saf`, claim and lease, `0420`/`0421`/`0430`, can an `0420` overtake its `0100`             |
| 32  | An acquirer's `0400`                 | 1887-1971 | T15; `reversal`, what each state does with an `0400`, an `0400` before its `0100`                          |
| 33  | Copies of a request                  | 1973-2035 | T14; a copy in flight, a copy after the end, a reused key with other content                               |
| 34  | Unfinished rows                      | 2037-2089 | T15; crash, failed commit, the sweep and its index                                                         |
| 35  | When an issuer is up or down         | 2091-2171 | T20, T22; proving echo, 25 s of silence, `91`, what SAF does meanwhile, pauses between connects            |
| 36  | Back-off and dead letters            | 2173-2298 | T21, T22, T25; pauses of an advice, what counts as a refusal, `DEAD_LETTER`, a database that is down       |
| 37  | `requeue`                            | 2300-2357 | T21; the command, its statement, exit codes                                                                |
| 38  | Load mode of the acquirer simulator  | 2359-2450 | T24, T27, T33; `acquirer-sim load`: schedule, coordinated omission, caps, report, histogram                |
| 39  | Metrics                              | 2452-2535 | T25 to T28; `/metrics`, names and labels, the endpoint's limits, the read of the advice queue              |
| 40  | Prometheus, dashboard, alerts        | 2537-2594 | T26, T31, T33; `monitoring/`, both Prometheus files, each alert and its threshold                          |
| 41  | One `docker compose up`              | 2596-2667 | T31, T32, T34; `Dockerfile`, `compose.yaml`, start order, settings and keys, `switch migrate`              |
| 42  | One EC2 instance for the benchmark   | 2669-2771 | T32, T33, T34; `infra/`, instance type, first start, cost, destroy, what stays behind                      |
| 43  | Scaling to 10 times the load         | 2773-2845 | T34, T35; what breaks first above 2,000 requests/s, a second switch, splitting or partitioning the journal |
| 44  | What went wrong                      | 2847-2910 | T34, T35; writing public text about mistakes, what is still not understood                                 |
| 45  | The ops console: screens             | 2912-3013 | T38 to T42; screens, limits for amber and red, libraries and versions, why uPlot                           |
| 46  | The console's API: `admin`           | 3015-3110 | T37a, T37b, T41; endpoints, Prometheus expressions, the four new metrics of the switch, limits             |
| 47  | What the console reads               | 3112-3199 | T37a, T37b; `V8` and its cost, each search with its index, the user `console_reader`                       |
