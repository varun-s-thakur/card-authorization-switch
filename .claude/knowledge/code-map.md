Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Code map

Each building task adds one line per main class it creates, and the gate's `knowledge` row checks the map is still correct.

Format: `module/path/Class.java` - what it does, in one line.

| Class                                                                 | What it does                                                                    |
| --------------------------------------------------------------------- | ------------------------------------------------------------------------------- |
| `build-logic/src/main/kotlin/cardswitch.java-conventions.gradle.kts`  | Build settings for all modules: JDK 25, lint, Error Prone, Spotless, test setup |
| `switch/src/main/java/cardswitch/server/SwitchMain.java`              | Switch entry point; stub until T04b                                             |
| `acquirer-sim/src/main/java/cardswitch/acquirer/AcquirerSimMain.java` | Acquirer simulator entry point; stub until T04b                                 |
| `issuer-sim/src/main/java/cardswitch/issuer/IssuerSimMain.java`       | Issuer simulator entry point; stub until T08                                    |
