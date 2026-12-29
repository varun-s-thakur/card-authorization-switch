# Benchmarks

Laptop figures are for before and after comparisons only. They are not the figure for the outside, which comes from the EC2 run.

## 2026-12-29 - baseline

**Highest steady rate with p99 under 50 ms: 600 requests/s** (median p99 45.9 ms, three runs of 60 s, no errors).

| Item       | Value                                                                                                                                                                                                         |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Machine    | AMD Ryzen 7 6800H (8 cores, 16 threads), 15.2 GB RAM, Windows 11 Home, on AC power                                                                                                                            |
| Commit     | `f8d9df7`, working tree clean                                                                                                                                                                                 |
| JVM        | Oracle 25.0.5.1 LTS for the switch, issuer and load generator; no flags, default heap                                                                                                                         |
| Database   | PostgreSQL 18.7 (`postgres:18-alpine`) in Docker Desktop 29.10.2, host port 5433, defaults (`shared_buffers` 128MB, `fsync` and `synchronous_commit` on); switch pool as built (10 connections); fresh volume |
| Load       | 8 connections, 600 requests/s, 60 s a run, one 60 s warm-up run (discarded), `0100` purchases of amount 1, 100 cards, seed 1                                                                                  |
| Issuer     | One `issuer-sim` (ISSUER_A), default latency 20 ms. ISSUER_B has a route but was not running                                                                                                                  |
| Conditions | Power plan Balanced. VS Code, its Java process and Chrome were open; about 1.3 GB RAM free. Prometheus and Grafana not running; metrics endpoint on, not scraped                                              |
| Target     | p99 under 50 ms, from the planned send time                                                                                                                                                                   |

### Results

| Run        | Sustained TPS | p50 ms | p99 ms | p99.9 ms | Errors | Timeouts | Notes |
| ---------- | ------------- | ------ | ------ | -------- | ------ | -------- | ----- |
| 1          | 599.7         | 29.0   | 49.2   | 79.6     | 0      | 0        |       |
| 2          | 599.8         | 28.9   | 45.9   | 101.4    | 0      | 0        |       |
| 3          | 599.7         | 29.0   | 41.2   | 62.2     | 0      | 0        |       |
| **Median** | 599.7         | 29.0   | 45.9   | 79.6     | 0      | 0        |       |

Every run: 36,000 planned, sent and answered, all `00`, send lag p99 about 2 ms, no request waited for a place. The warm-up run, on a
cold switch, had p99 241.3 ms.

### Repeating it

From the repository root, Git Bash, with `DB_URL=jdbc:postgresql://127.0.0.1:5433/cardswitch`, `DB_USER`, `DB_PASSWORD`,
`PAN_ENCRYPTION_KEY`, `PAN_HMAC_KEY` and `PAN_KEY_VERSION` set (throwaway values).

```sh
./gradlew.bat build installDist
docker compose -p t27bench up -d --wait postgres          # its own volume; `down -v` with the same -p before and after
./switch/build/install/switch/bin/switch                  # once, to make the tables; then stop it
docker exec -i t27bench-postgres-1 psql -U "$DB_USER" -d cardswitch < demo/routes.sql
./switch/build/install/switch/bin/switch                  # leave running
./issuer-sim/build/install/issuer-sim/bin/issuer-sim --port 9001 --bin 99000101   # leave running
# once as warm-up, then three times, 10 s apart
./acquirer-sim/build/install/acquirer-sim/bin/acquirer-sim load --bin 99000101 --connections 8 --tps 600 \
  --duration-s 60 --amount 1 --histogram-out .claude/logs/bench/T27/run1.hlog
```

Reports, histograms and switch logs are in `.claude/logs/bench/T27/` on the machine that ran it (not tracked).

### Finding the rate

One run each, on a database that kept growing, 30 s after 10 s of warm-up unless said:

| Requests/s | p99 ms      | Note                                       |
| ---------- | ----------- | ------------------------------------------ |
| 100        | 50.6        | First run after the start (30 s warm-up)   |
| 250        | 36.2        |                                            |
| 300 / 400  | 38.1 / 39.9 |                                            |
| 500        | 39.2        | An earlier, colder run gave 141.7          |
| 600        | 41.4        |                                            |
| 650        | 57.2        | 60 s                                       |
| 700        | 55.0        |                                            |
| 800        | 129.9       |                                            |
| 900        | 185.2       |                                            |
| 1000       | 349.2       | 336 answers `91`                           |
| 2000       | 16047       | 39,474 answers `91`, 1 timeout; sends late |

### Reading

The median is about 29 ms, of which 20 ms is the issuer's delay, and stays there up to 700 requests/s while the tail grows. The margin
at 600 is small: run 1 was 0.8 ms under the target. 650 and 700 missed it by a few ms in single runs, so the limit is somewhere near
600 to 700 on this machine. What limits it was not measured; T28 profiles. In the overload run the switch also logged one
`journal_failed` on an insert (`SQLTransientConnectionException`), which points at the wait for a pool connection.
