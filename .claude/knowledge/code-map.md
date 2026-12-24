Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Code map

Each building task adds one line per main class it creates, and the gate's `knowledge` row checks the map is still correct.

Format: `module/path/Class.java` - what it does, in one line.

| Class                                                                         | What it does                                                                                                         |
| ----------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------- |
| `build-logic/src/main/kotlin/cardswitch.java-conventions.gradle.kts`          | Build settings for all modules: JDK 25, lint, Error Prone, Spotless, test setup                                      |
| `switch/src/main/java/cardswitch/server/SwitchMain.java`                      | Switch entry point: `--bind`, `--port`, log format, shutdown hook                                                    |
| `acquirer-sim/src/main/java/cardswitch/acquirer/AcquirerSimMain.java`         | Acquirer simulator: parses the `echo` command and returns the exit code                                              |
| `issuer-sim/src/main/java/cardswitch/issuer/IssuerSimMain.java`               | Issuer simulator program: options, exit codes, shutdown                                                              |
| `iso/src/main/java/cardswitch/iso/IsoCodec.java`                              | `encode(IsoMessage)` and `decode(byte[])`; the frame's length prefix is not part of it                               |
| `iso/src/main/java/cardswitch/iso/DecodeResult.java`                          | What `decode` returns: `Valid`, `Invalid` (violations) or `Unreadable` (structural fault)                            |
| `iso/src/main/java/cardswitch/iso/IsoMessage.java`                            | One immutable message and its builder; masked `toString()`                                                           |
| `iso/src/main/java/cardswitch/iso/Field.java`                                 | The 16 fields with their widths and formats                                                                          |
| `iso/src/main/java/cardswitch/iso/Mti.java`                                   | The 9 message types and which type answers which                                                                     |
| `iso/src/main/java/cardswitch/iso/ResponseCode.java`                          | The 11 values of field 39                                                                                            |
| `iso/src/main/java/cardswitch/iso/Pan.java`                                   | Card number that prints itself masked                                                                                |
| `iso/src/main/java/cardswitch/iso/Violation.java`                             | A field that is malformed, missing or not allowed                                                                    |
| `iso/src/main/java/cardswitch/iso/StructuralFault.java`                       | Why a message can't be split into fields                                                                             |
| `iso/src/main/java/cardswitch/iso/PresenceRules.java`                         | Package-private: the presence table and the error-reply rule, for both directions                                    |
| `iso/src/main/java/cardswitch/iso/Bitmap.java`                                | Package-private: bit numbers to bitmap bytes and back                                                                |
| `iso/src/main/java/cardswitch/iso/ContentRule.java`                           | Package-private: what the characters of each field may be                                                            |
| `iso/src/main/java/cardswitch/iso/Layout.java`                                | Package-private: zero-filled, space-filled or LLVAR                                                                  |
| `iso/src/main/java/cardswitch/iso/card/Luhn.java`                             | Luhn check digit                                                                                                     |
| `iso/src/main/java/cardswitch/iso/card/TestCards.java`                        | The only source of card numbers: BIN starting `99`; `deck` gives a seeded set                                        |
| `iso/src/testFixtures/java/cardswitch/iso/SampleMessages.java`                | Test fixtures: one valid message per type, for all modules                                                           |
| `iso/src/main/java/cardswitch/iso/frame/FrameReader.java`                     | Reads one frame at a time; idle wait and frame deadline become socket read timeouts                                  |
| `iso/src/main/java/cardswitch/iso/frame/FrameWriter.java`                     | Sends length and message in one write; refuses a length outside the limits                                           |
| `iso/src/main/java/cardswitch/iso/frame/FrameLimits.java`                     | Shortest and longest message and the time a whole frame may take                                                     |
| `iso/src/main/java/cardswitch/iso/frame/FrameException.java`                  | `BadLength`, `Truncated`, `Timeout` (idle or inside a frame)                                                         |
| `switch/src/main/java/cardswitch/server/AcquirerListener.java`                | Accept loop, connection cap, registry, shutdown; `open(config, handler)`                                             |
| `switch/src/main/java/cardswitch/server/Connection.java`                      | Reader and writer threads, outbound queue, `send` from any thread, fault count, both kinds of close                  |
| `switch/src/main/java/cardswitch/server/ConnectionThreads.java`               | Virtual threads for readers, platform threads for writers, and why                                                   |
| `switch/src/main/java/cardswitch/server/MessageHandler.java`                  | Takes a `DecodeResult`, returns an optional answer and its effect on the fault count                                 |
| `switch/src/main/java/cardswitch/server/WriteWatchdog.java`                   | One platform thread: write deadline and drain deadline                                                               |
| `switch/src/main/java/cardswitch/server/SwitchConfig.java`                    | Address, port, connection cap and the acquirer port's `ConnectionLimits`, with a builder                             |
| `switch/src/main/java/cardswitch/server/AcquirerHandler.java`                 | Acquirer port: which requests it accepts and, until T09b, the `91`                                                   |
| `switch/src/main/java/cardswitch/server/SwitchLogManager.java`                | Keeps the log handlers open until the switch has closed                                                              |
| `acquirer-sim/src/main/java/cardswitch/acquirer/EchoClient.java`              | Sends echoes one at a time and matches the answers                                                                   |
| `acquirer-sim/src/main/java/cardswitch/acquirer/StanCounter.java`             | STANs 000001 to 999999, then again from 000001                                                                       |
| `iso/src/testFixtures/java/cardswitch/iso/Wire.java`                          | Test fixtures: message bytes built by hand, for what the encoder refuses                                             |
| `switch/src/main/java/cardswitch/server/card/PanKeys.java`                    | The two card keys and their version, from the environment; never printed                                             |
| `switch/src/main/java/cardswitch/server/card/PanVault.java`                   | `protect` and `reveal`: AES-256-GCM bound to the row, HMAC for matching                                              |
| `switch/src/main/java/cardswitch/server/card/ProtectedPan.java`               | A card number as stored: masked, ciphertext, hash, key version                                                       |
| `switch/src/main/java/cardswitch/server/journal/Database.java`                | Migrates, opens the pool with its limits and durable commits; `connection()`                                         |
| `switch/src/main/java/cardswitch/server/journal/DatabaseConfig.java`          | `DB_URL`, `DB_USER`, `DB_PASSWORD` and the limits of design section 23, with a builder                               |
| `switch/src/main/java/cardswitch/server/journal/Journal.java`                 | The SQL of the journal: insert, compare-and-set change, add an event                                                 |
| `switch/src/main/java/cardswitch/server/journal/InsertResult.java`            | `Inserted`, `Duplicate`, `Failed`; `ChangeResult` beside it: `Changed`, `LostRace`, `Failed`                         |
| `switch/src/main/java/cardswitch/server/journal/JournalState.java`            | The four states and which change is allowed                                                                          |
| `switch/src/main/java/cardswitch/server/journal/Authorization.java`           | What the journal keeps of an `0100`                                                                                  |
| `switch/src/main/java/cardswitch/server/journal/IdempotencyKey.java`          | Acquirer ID (11 digits), STAN and time; also the text that binds a card number to its row                            |
| `switch/src/main/java/cardswitch/server/journal/TransmissionTime.java`        | Writes field 7, and gives a received one its year                                                                    |
| `switch/src/main/resources/db/migration/`                                     | Flyway migrations; never edited once committed                                                                       |
| `switch/src/integrationTest/java/cardswitch/server/journal/TestDatabase.java` | Test helper: one PostgreSQL 18 container, a new database for each class                                              |
| `switch/src/test/java/cardswitch/server/card/TestKeys.java`                   | Test helper: fresh random card keys                                                                                  |
| `issuer-sim/src/main/java/cardswitch/issuer/IssuerRules.java`                 | Response code and balance for one authorization, under the card's lock                                               |
| `issuer-sim/src/main/java/cardswitch/issuer/Decision.java`                    | `Approved` with its code, or `Declined`                                                                              |
| `issuer-sim/src/main/java/cardswitch/issuer/Chance.java`                      | Random choices from the seed and the RRN                                                                             |
| `issuer-sim/src/main/java/cardswitch/issuer/IssuerSim.java`                   | One issuer on one port: accept loop, connection cap, close                                                           |
| `issuer-sim/src/main/java/cardswitch/issuer/IssuerConnection.java`            | Virtual reader and a platform thread that sends answers when due                                                     |
| `issuer-sim/src/main/java/cardswitch/issuer/Responder.java`                   | From a decoded message to the answer and its delay                                                                   |
| `issuer-sim/src/main/java/cardswitch/issuer/IssuerSimConfig.java`             | Settings and limits, with a builder                                                                                  |
| `switch/src/main/java/cardswitch/server/ConnectionLimits.java`                | Limits of one connection, on either side; also the checks for times and counts                                       |
| `switch/src/main/java/cardswitch/server/MessageChecks.java`                   | Order of checks, echo and refusals, shared by both handlers; builds a reply                                          |
| `switch/src/main/java/cardswitch/server/IssuerLinks.java`                     | One link per issuer ID, with shared threads and watchdog; `open`, `get`, `close`                                     |
| `switch/src/main/java/cardswitch/server/IssuerLink.java`                      | Connects to one issuer again and again, sends the keep-alive echo; `tryAcquire()` gives a place                      |
| `switch/src/main/java/cardswitch/server/IssuerLinkConfig.java`                | Limits of the links: connect, pause, echo, places, connection limits                                                 |
| `switch/src/main/java/cardswitch/server/IssuerAddress.java`                   | Issuer ID, host and port                                                                                             |
| `switch/src/main/java/cardswitch/server/IssuerHandler.java`                   | What may arrive from an issuer: matches answers, answers echoes, refuses the rest                                    |
| `switch/src/main/java/cardswitch/server/InFlight.java`                        | The 256 places of an issuer, the waiting requests of one connection, matching; `Place.exchange`                      |
| `switch/src/main/java/cardswitch/server/IssuerReply.java`                     | How an exchange ended: `Answered`, `NotSent`, `StanInUse`, `NoAnswer`                                                |
| `switch/src/test/java/cardswitch/server/ScriptedIssuer.java`                  | Test helper: a server socket whose connections a test drives by hand; `Authorizations` beside it builds the messages |
