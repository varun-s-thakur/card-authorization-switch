Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Design index

Read this index, not the whole design file: it tells you which line range of `docs/design.md` to read
for the task at hand. Written by T01. Later design tasks (T06, T12, T18, T36) add their sections here,
with the same columns.

After any edit to `docs/design.md`, correct the line ranges here. To list the section starts:
`Select-String '^## ' docs/design.md`.

| #   | Section                              | Lines     | Read when                                                                         |
| --- | ------------------------------------ | --------- | --------------------------------------------------------------------------------- |
| 1   | Scope and how to read this file      | 3-31      | Adding a section, or writing public text about the project                        |
| 2   | Language: Java 25                    | 33-57     | Build setup; time, money or preview-feature questions                             |
| 3   | TCP layer: plain blocking sockets    | 59-76     | Someone proposes Netty or NIO; milestone 5 profiling                              |
| 4   | ISO 8583 parser: our own             | 78-93     | Someone proposes a parser library                                                 |
| 5   | Database: PostgreSQL 18, plain JDBC  | 95-114    | Why PostgreSQL and plain JDBC; details are in 20 to 23                            |
| 6   | Tests: JUnit 5, AssertJ              | 116-141   | Setting up tests, writing a random or fuzz test                                   |
| 7   | Build: Gradle with four modules      | 143-175   | Any build file, CI or build tool change                                           |
| 8   | Spring Boot only in `admin`          | 177-192   | Adding a dependency; milestone 7                                                  |
| 9   | Logging: `System.Logger`             | 194-236   | Writing any log line                                                              |
| 10  | Message subset                       | 238-284   | MTIs, response codes, who sends what, what each milestone answers                 |
| 11  | Framing                              | 286-321   | `FrameReader`, `FrameWriter`                                                      |
| 12  | Encoding, bitmaps and field formats  | 323-389   | `iso` encoder, decoder, bitmap, field rules; the golden frame                     |
| 13  | Which fields each message carries    | 391-436   | Building or checking any message; the error-reply rule for `30` and `12`          |
| 14  | Reading a message, bad input         | 438-526   | Decoder results, order of checks, which fault gets which answer, fault count      |
| 15  | Connections                          | 528-622   | Threads, queues, deadlines, watchdog, close and shutdown; T09a, T09b              |
| 16  | Echo and the milestone 1 demo        | 624-670   | `EchoClient`, the `acquirer-sim echo` command and its exit codes                  |
| 17  | Card numbers: masking and test cards | 672-707   | Anything that holds, prints or generates a card number                            |
| 18  | Modules and public types             | 709-760   | Creating a class or package; module dependencies                                  |
| 19  | Limits and timeouts                  | 762-834   | Adding or changing any limit, queue or timeout                                    |
| 20  | Journal schema                       | 836-916   | T07; any migration, table or column; T12, T36                                     |
| 21  | States of an authorization           | 918-1008  | T07, T09b, T12; any state change, what is sent after which commit, failed commits |
| 22  | Card numbers at rest                 | 1010-1054 | T07; keys, encryption, HMAC, `.env.example`                                       |
| 23  | Database access                      | 1056-1123 | T07; pool, time limits, new libraries of milestone 2, migrations at the start     |
| 24  | Issuer links                         | 1125-1171 | T09a; connecting, what `send` reports, keep-alive echo, faults of an issuer; T18  |
| 25  | Matching an answer                   | 1173-1220 | T09a; in-flight map, its cap, late and mismatched answers; T13                    |
| 26  | Routing by card range                | 1222-1260 | T09b; route table, `LISTEN/NOTIFY`, `14` and `no_route`                           |
| 27  | Handling an authorization            | 1262-1324 | T09b; order of the steps, handler threads, half-close, shutdown order             |
| 28  | The year of field 7                  | 1326-1353 | T07, T14; the idempotency key                                                     |
| 29  | Issuer simulator and demo            | 1355-1393 | T08, T10; `issuer-sim`, `authorize`, `TestCards.deck`, `compose.yaml`             |
