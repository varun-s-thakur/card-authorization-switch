Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# This machine

Scanned 2026-12-21; re-checked 2026-12-22 during S0 (differences marked **changed**).

**Hardware:** Windows 11 Home, AMD Ryzen 7 6800H (8 cores, 16 threads), 15.2 GB RAM (about 2.6 GB free
at the S0 check), C: 157 GB free, D: 899 GB free.

## Ready to use

| Tool | Version | Note |
|---|---|---|
| JDK | Oracle 25.0.5.1 LTS | `JAVA_HOME=C:\Program Files\Java\jdk-25.0.5.1` |
| Docker / Compose | 29.10.2 / 5.8.1 | Engine was **running** at the S0 check (**changed**; the first scan found it stopped). Check before any build from T07: tests use Testcontainers |
| Node / npm | 26.15.1 / 11.21.3 | Hooks now; React console in milestone 7. **pnpm is not installed** (**changed**): use npm |
| Git | 2.56.1 | |
| Terraform | 1.17.3 | |
| AWS CLI | 2.44.6 | Credentials not checked (**changed** version) |
| PowerShell / jq / Python | 7.7.1 / 1.8.2 / 3.15.3 | |
| JFR | ships with the JDK | The profiler for milestone 5 |
| Claude Code | 2.1.355 | VS Code extension in use |
| VS Code extensions | Java pack, Gradle, Claude Code, Terraform, Docker | IntelliJ IDEA Community 2024.1 is also installed |

## Fix or remember

| Finding | What to do | When |
|---|---|---|
| Gradle is not installed and there is no wrapper | T02 downloads the official Gradle zip to a temp folder, checks its SHA-256, runs `gradle wrapper` once, deletes the zip. After that only `.\gradlew.bat`. No global install. Java 25 needs Gradle 9.1.0 or newer (current stable at S0: 9.9.4) | T02 |
| GitHub CLI is not installed | `winget install GitHub.cli`, then `gh auth login` | Before the first PR (T05); PRs also work in the browser |
| OneDrive folder is `%USERPROFILE%\OneDrive` | Backup target for `.claude/plans`, `.claude/logs` and `private/`. **No OneDrive process was running at S0** (**changed**): start OneDrive so the copy syncs off the machine | Every gate |
| Local PostgreSQL | At S0 there was **no PostgreSQL service and nothing listening on 5432 or 5433**, and `C:\Program Files\PostgreSQL\18\bin` held no `psql.exe` (**changed**: it looks uninstalled). Rule unchanged: tests use Testcontainers; Compose maps PostgreSQL 18 to host port **5433**; never point the switch, tests or a benchmark at a service on 5432 | T07 onwards |
| `psql` is not on PATH | Use `docker exec <container> psql`, or install a client | When needed |
| `bash` typed into PowerShell starts WSL | WSL has only Docker's own distro. Use `.\gradlew.bat` in PowerShell, or Claude's Bash tool (Git Bash) | Always |
| Little free RAM (about 2.6 GB free) | Close IntelliJ, browsers and other containers before chaos or load tests | T16, T17, T22, T27, T30 |
| async-profiler has no Windows build | JFR locally; async-profiler only on the EC2 Linux box | T28, T33 |
| The laptop is noisy | Laptop numbers are only for before/after. The number quoted publicly comes from EC2 | T33 |
| Hook scripts run on Node, not PowerShell | An empty Node script starts in about 70 ms, an empty `pwsh` script in about 440 ms | Always |

**Not needed:** Netty, Kafka, k6, Maven, a second JDK, a global Gradle.
