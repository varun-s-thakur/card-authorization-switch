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

## 2026-12-29 - profile: what grows the tail

**The bottleneck is the wait for PostgreSQL's log to reach the disk at each commit, and the pool of 10 connections turns it into a
queue.** Proposed fix: a larger pool (30 was tried).

Same machine, database and issuer as the baseline, on `af7d667` (the same code). Differences: JFR on, `track_wal_io_timing` and
`track_io_timing` on, a fresh volume, 40 to 60 s of warm-up after each start of the switch, then runs of 30 s after 5 s of their own
warm-up. Power plan Balanced, VS Code and Chrome open, about 2 GB RAM free. These rows compare with each other, not with the baseline.

### Results

| Run at 900 requests/s                       | p50 ms | p90 ms | p99 ms | p99.9 ms | Answers `91` |
| ------------------------------------------- | ------ | ------ | ------ | -------- | ------------ |
| As built, pool of 10: 1                     | 30.7   | 42.9   | 76.4   | 99.9     | 0            |
| 2                                           | 30.8   | 38.2   | 62.9   | 72.2     | 0            |
| 3                                           | 30.8   | 37.0   | 63.0   | 77.6     | 0            |
| Control, `fsync=off`: 1                     | 24.9   | 26.6   | 33.4   | 41.8     | 0            |
| 2                                           | 25.0   | 26.8   | 38.1   | 64.7     | 0            |
| Control, pool of 30: 1 (a stall, see below) | 30.9   | 47.8   | 378.5  | 459.0    | 234          |
| 2                                           | 30.4   | 33.1   | 46.9   | 69.8     | 0            |
| 3                                           | 30.6   | 33.7   | 43.5   | 73.6     | 0            |

As built, one run each: 600 requests/s gave p99 51.4 ms, 800 gave 55.7 ms. No run had a timeout. `fsync=off` can lose committed rows in a
crash. It was set on the throwaway database to find the cause and is not a fix.

### Evidence

- **What a request waits for.** It commits twice, before the send to the issuer and before the answer. JFR's socket reads show 4.2 ms
  at the median for each of the two statements at 900 requests/s, and 1.4 ms with `fsync=off`. That is the 6 ms between the medians.
- **What the database waits for.** At 900 requests/s, 74 to 78% of the samples of busy sessions were waiting for the log: about 60% for their
  turn (`WALWrite`), about 15% in the flush itself (`WalSync`). With `fsync=off` 2% waited for their turn.
- **Why it does not scale.** Only one flush runs at a time and takes 1.4 to 1.5 ms (`pg_stat_io`). Flushes fill about 32 of the 35 s of
  each run, at 600 requests/s as at 900. PostgreSQL copes by letting commits share one: 1.8 at 600 requests/s, 2.9 at 900.
- **Where the queue forms.** A step holds its connection for 3.9 ms, so 10 connections do about 2,500 steps a second, or 1,250 requests.
  At 900 requests/s about 7 of 10 are in use on average, and any slow moment uses up the rest: between 56 and 308 threads then waited
  for a connection, 2.7 to 17.7 ms on average over a run with its warm-up. With 30 connections runs 2 and 3 had no queue (0.06 ms).

### Not the cause

| Suspect               | At 900 requests/s                                                     |
| --------------------- | --------------------------------------------------------------------- |
| Garbage collection    | 12 to 14 pauses in a run, 15 to 36 ms in all, the longest 6.6 ms      |
| Processor             | The switch used about 6% of the machine, and as much with `fsync=off` |
| Allocation            | 56 to 104 MB/s, which the pauses above show to be harmless            |
| Locks of the switch   | No wait for a monitor and no pinned virtual thread of 1 ms or longer  |
| Writes to the sockets | A handful of 1 ms or longer in a run, the longest 9.3 ms              |

### Proposed fix (T29)

Raise the pool from 10 to about 30 connections. Commits then wait together in PostgreSQL, where they share a flush, and not in line for a
connection, where they can't. Both commits stay, and each still reaches the disk before the message it stands for goes out.
PostgreSQL allows 100 connections and a switch would take 31, so three switches would fit.
Rejected: `synchronous_commit=off`, which breaks that order; one commit for each request, for the same reason; several requests in one
transaction, which is more code and ties their failures together, and is worth a look only if the larger pool is not enough.

### Limits of this

- **Stalls stay.** For about 2 s the flushes fell behind, up to 243 threads waited even with 30 connections, and the issuer's 256
  places ran out: hence the 234 answers `91`. It also happened with 10 connections, in the warm-up of run 2 (308 waiting, 442 answers `91`).
  The cause was not found. A larger pool does not help against it.
- The gain is two good runs of three at one rate. 30 was the only other size tried. T30 has to measure it without JFR.
- The machine averaged about 63% processor use, of which the switch and PostgreSQL explain about 16%. The rest was not looked into.
- The flush time belongs to this disk behind Docker Desktop. Another machine will have another one.

### Repeating it

As for the baseline, with this in the environment of the switch. The first setting keeps the keys out of the recording, and
`throttle=off` is needed because JDK 25 otherwise records only a part of the socket reads:

```sh
JAVA_OPTS='-XX:StartFlightRecording:settings=profile,jdk.InitialEnvironmentVariable#enabled=false,jdk.SocketRead#threshold=1ms,jdk.SocketRead#throttle=off,filename=t28.jfr'
```

The recordings, samples and scripts are in `.claude/logs/bench/T28/` on the machine that ran it (not tracked).

## 2026-12-29 - choosing the pool size

**The pool goes from 10 to 30 connections.** It is the smallest of the sizes tried that had no real queue for a connection at 900 requests/s,
except in one run with a stall. This is not the measurement after the fix: T30 does that with the settings of the baseline.

| Item       | Value                                                                                                                                      |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------------------ |
| Machine    | As the baseline                                                                                                                            |
| Commit     | `e310a9b`, built four times with only the default of the pool changed                                                                      |
| JVM        | As the baseline; no JFR                                                                                                                    |
| Database   | As the baseline, on a fresh volume that kept growing over the runs; `track_wal_io_timing` on                                               |
| Load       | 8 connections, 900 requests/s, 30 s measured after 30 s of warm-up, `0100` purchases of amount 1                                           |
| Runs       | Switch and issuer started anew for each. Rounds: 10, 20, 30, 40; 40, 30, 20, 10; 20, 40, 10, 30; then 30, 20 and 20, 30 to tell them apart |
| Conditions | Power plan Balanced, VS Code and Chrome open, about 2.8 GB RAM free at the start; metrics read about once a second                         |

### Results

| Pool | Round | p50 ms | p99 ms | p99.9 ms | Mean wait for a connection, ms | Most threads seen waiting | Answers `91` |
| ---- | ----- | ------ | ------ | -------- | ------------------------------ | ------------------------- | ------------ |
| 10   | 1     | 32.9   | 207.9  | 257.8    | 9.07                           | 131                       | 0            |
| 10   | 2     | 30.8   | 200.0  | 238.8    | 3.75                           | 137                       | 0            |
| 10   | 3     | 110.0  | 630.7  | 782.2    | 66.49                          | 447                       | 1,609        |
| 20   | 1     | 30.9   | 53.1   | 65.3     | 0.10                           | 0                         | 0            |
| 20   | 2     | 31.3   | 58.8   | 94.9     | 0.23                           | 6                         | 0            |
| 20   | 3     | 31.1   | 43.5   | 51.6     | 0.03                           | 0                         | 0            |
| 20   | 4     | 31.4   | 61.7   | 116.4    | 0.31                           | 7                         | 0            |
| 20   | 5     | 31.2   | 129.5  | 173.4    | 1.51                           | 58                        | 0            |
| 30   | 1     | 30.8   | 57.5   | 82.0     | 0.10                           | 0                         | 0            |
| 30   | 2     | 30.7   | 48.3   | 74.2     | 0.04                           | 16                        | 0            |
| 30   | 3     | 31.5   | 49.4   | 82.6     | 0.06                           | 11                        | 0            |
| 30   | 4     | 30.7   | 52.5   | 67.0     | 0.04                           | 0                         | 0            |
| 30   | 5     | 32.2   | 736.1  | 799.0    | 28.94                          | 438                       | 1,659        |
| 40   | 1     | 31.0   | 49.2   | 78.9     | 0.04                           | 0                         | 0            |
| 40   | 2     | 49.5   | 716.7  | 931.7    | 18.56                          | 364                       | 1,022        |
| 40   | 3     | 30.5   | 60.1   | 111.0    | 0.09                           | 7                         | 0            |

Every run sent its 27,000 requests on time, but for round 2 with 40 connections (sends up to 135 ms late in its stall). All got an answer but
one, a timeout in that same run.

### Reading

- **10 is too few.** A step holds its connection for 4 to 5 ms and 900 requests/s need 1,800 steps a second. The samples show 8 to 11
  connections in use on average, with every size. Threads waited in half of the samples or more. In round 3 the queue came back again and again for most of the run.
- **20 is enough on average, not for a slow moment.** The mean wait was 0.2 to 1.5 ms in three of its five runs, and at most 0.1 ms with 30
  in the runs without a stall. In round 5 a second with 9.2 ms a step left 58 threads waiting; with 30 connections a second with 8.9 ms a
  step left none. Short queues are not gone with 30 either: 16 and 11 threads were seen once each in rounds 2 and 3.
- **40 adds nothing over 30** and would take 41 of PostgreSQL's 100 connections for each switch.
- **The stalls are still there.** One run with 30 and one with 40 had one, where steps took 20 to 30 ms for a few seconds and the 256 places
  at the issuer ran out. None of the five runs with 20 did, in the measured part. That is too few runs to say whether the size matters for them.
  Without the runs with a stall the choice rests on four runs with 30 and two with 40.

### Limits of this

- p99 at 900 requests/s stays around 50 ms and is above it in 2 of the 4 good runs with 30, so 900 is not a new steady rate under the target.
- The runs with 10 are worse than in the profile above (63 to 76 ms). The start of each run differs; why it matters that much was not looked into.
- A cold switch that gets 900 requests/s from its first second refused 78 to 1,783 of them with `91` in the warm-up, with every size.
- In 4 of the 16 runs, 11 steps in all waited more than 1 s for a connection and gave up (`journal_failed`), 10 of them in the warm-up. Nine
  were a first step, so nothing was sent. Two came after the send, and the sweep reversed them.

Scripts, reports and samples are in `.claude/logs/bench/T29/` on the machine that ran it (not tracked).
