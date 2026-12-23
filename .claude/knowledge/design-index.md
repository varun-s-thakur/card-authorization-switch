Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Design index

Read this index, not the whole design file: it tells you which line range of `docs/design.md` to read
for the task at hand. Written by T01. Later design tasks (T06, T12, T18, T36) add their sections here,
with the same columns.

After any edit to `docs/design.md`, correct the line ranges here. To list the section starts:
`Select-String '^## ' docs/design.md`.

| #   | Section                              | Lines   | Read when                                                                    |
| --- | ------------------------------------ | ------- | ---------------------------------------------------------------------------- |
| 1   | Scope and how to read this file      | 3-30    | Adding a section, or writing public text about the project                   |
| 2   | Language: Java 25                    | 32-55   | Build setup; time, money or preview-feature questions                        |
| 3   | TCP layer: plain blocking sockets    | 57-74   | Someone proposes Netty or NIO; milestone 5 profiling                         |
| 4   | ISO 8583 parser: our own             | 76-91   | Someone proposes a parser library                                            |
| 5   | Database: PostgreSQL 18, plain JDBC  | 93-112  | T06, T07, any database work                                                  |
| 6   | Tests: JUnit 5, AssertJ              | 114-136 | Setting up tests, writing a random or fuzz test                              |
| 7   | Build: Gradle with four modules      | 138-162 | Any build file, CI or build tool change                                      |
| 8   | Spring Boot only in `admin`          | 164-179 | Adding a dependency; milestone 7                                             |
| 9   | Logging: `System.Logger`             | 181-204 | Writing any log line                                                         |
| 10  | Message subset                       | 206-252 | MTIs, response codes, who sends what, what milestone 1 answers               |
| 11  | Framing                              | 254-289 | `FrameReader`, `FrameWriter`                                                 |
| 12  | Encoding, bitmaps and field formats  | 291-357 | `iso` encoder, decoder, bitmap, field rules; the golden frame                |
| 13  | Which fields each message carries    | 359-402 | Building or checking any message; the error-reply rule for `30` and `12`     |
| 14  | Reading a message, bad input         | 404-479 | Decoder results, order of checks, which fault gets which answer, fault count |
| 15  | Connections                          | 481-540 | Threads, queues, deadlines, watchdog, close and shutdown                     |
| 16  | Echo and the milestone 1 demo        | 542-580 | `EchoClient`, the `acquirer-sim echo` command and its exit codes             |
| 17  | Card numbers: masking and test cards | 582-613 | Anything that holds, prints or generates a card number                       |
| 18  | Modules and public types             | 615-648 | Creating a class or package; module dependencies                             |
| 19  | Limits and timeouts in milestone 1   | 650-685 | Adding or changing any limit, queue or timeout                               |
