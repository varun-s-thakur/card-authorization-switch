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

## 2026-12-29 - after the fix: pool of 10 against pool of 30

**The pool of 30 does not change the median. It shortens the tail above 600 requests/s, and at 900 requests/s it ends the refusals and
lost answers.** The highest steady rate with p99 under 50 ms goes from 600 to 700 requests/s, but only just: 49.3 ms at the median of
three runs, one of which had 105 ms.

| Item       | Value                                                                                                                                                                                                                  |
| ---------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Machine    | As the baseline                                                                                                                                                                                                        |
| Commit     | `24cf807`, working tree clean. The pool of 10 is a copy of it with only the default of the pool changed                                                                                                                |
| JVM        | As the baseline; no JFR                                                                                                                                                                                                |
| Database   | As the baseline; a fresh volume for every block                                                                                                                                                                        |
| Load       | As the baseline: 8 connections, one 60 s warm-up run, three measured runs of 60 s, `0100` purchases of amount 1                                                                                                        |
| Blocks     | A block is one switch: fresh volume, warm-up, three runs 10 s apart. Order: at 600 requests/s 10, 30, 30, 10; then 700: 10, 30; 800: 30, 10; 900: 10, 30                                                               |
| Conditions | Power plan Balanced. VS Code, Chrome and an idle Gradle daemon open; 1.1 to 1.6 GB RAM free at the start of a block. Metrics endpoint read twice in a block, after the warm-up and after the third run, never in a run |
| Target     | p99 under 50 ms, from the planned send time                                                                                                                                                                            |

### Before and after

Medians of the measured runs (six at 600 requests/s, three at the others). Errors are the sum over those runs: answers `91` and requests
without an answer. The wait for a connection is the mean over the three runs of a block.

| Requests/s | p50 ms, 10 / 30 | p99 ms, 10 / 30 | p99.9 ms, 10 / 30 | `91`, 10 / 30 | No answer, 10 / 30 | Wait for a connection, ms, 10 / 30 |
| ---------- | --------------- | --------------- | ----------------- | ------------- | ------------------ | ---------------------------------- |
| 600        | 28.7 / 28.8     | 39.0 / 38.0     | 63.1 / 63.7       | 0 / 0         | 0 / 0              | 0.09 and 0.07 / 0.01               |
| 700        | 29.2 / 29.2     | 94.8 / 49.3     | 164.0 / 85.4      | 0 / 0         | 0 / 0              | 1.61 / 0.19                        |
| 800        | 29.7 / 29.6     | 149.9 / 52.0    | 220.5 / 74.3      | 0 / 0         | 0 / 0              | 2.91 / 0.06                        |
| 900        | 31.2 / 29.9     | 325.1 / 57.9    | 454.3 / 82.4      | 5,577 / 0     | 509 / 0            | 27.49 / 0.14                       |

### Every measured run

p99 in ms. All runs reached their rate, but for the first run at 900 with 10 (891 answers/s), and every run sent its requests on time
(send lag p99 at most 2.5 ms, none waited for a place).

| Requests/s | Pool 10, p99 of each run                                | Pool 30, p99 of each run              |
| ---------- | ------------------------------------------------------- | ------------------------------------- |
| 600        | 39.1, 44.5, 38.7 and 43.7, 38.1, 38.8                   | 40.8, 38.1, 37.8 and 39.0, 37.9, 37.7 |
| 700        | 94.8, 51.4, 232.0                                       | 49.3, 105.2, 42.1                     |
| 800        | 143.4, 180.1, 149.9                                     | 46.0, 58.4, 52.0                      |
| 900        | 2,868.9 (5,378 `91`, 509 lost), 325.1 (199 `91`), 183.5 | 57.9, 69.5, 52.7                      |

### Reading, line by line

- **600 requests/s: no difference.** 10 connections are enough here: a request waits 0.1 ms or less for one on average. The baseline got
  45.9 ms with the same settings and the same pool, in an earlier session, and this one got 39.0 ms. So a difference of a few ms between two
  sessions says nothing, which is why both builds were measured again in one session.
- **700: the tail halves.** With 10 the wait for a connection rises to 1.6 ms on average and no run stays under 50 ms. With 30 two of the
  three do. The third (105 ms) is why 700 is a thin pass and not a safe one.
- **800: the queue is the whole difference.** With 10 all three runs are near 150 ms. With 30 they are 46 to 58 ms, so the target is missed
  by 2 ms at the median.
- **900: with 10 the switch refuses work.** In the first run the steps waited more than 1 s for a connection: 420 requests failed at the
  insert, got no answer and left no row, and 89 more failed after the send, got no answer and were reversed by the sweep
  (`journal_failed`, 509 in all, as `hikaricp_connections_timeout_total`). Answers `91` are the issuer's 256 places running out behind
  them. With 30 there are none.
- **What did not change.** The median: 29 to 31 ms, 20 ms of it the simulated issuer. A step still holds its connection for 3 to 4 ms,
  mostly the wait for PostgreSQL's log, and the number of flushes is about the same (117,000 with 30 and 110,000 with 10 at 900 requests/s).
  The fix takes away the queue in the switch, not the cost of a commit.

### Warm-ups and stalls

The warm-up is not measured, but its refusals count. A cold switch answered `91` in these warm-ups:

| Block                      | `91`  | No answer | Reversed |
| -------------------------- | ----- | --------- | -------- |
| 600, pool 10, second block | 2,171 | 73        | 20       |
| 700, pool 30               | 21    | 0         | 0        |
| 800, pool 10               | 684   | 0         | 0        |
| 900, pool 10               | 1,072 | 1         | 0        |
| 900, pool 30               | 296   | 0         | 0        |

So a cold switch can still refuse requests, with 30 connections too, and once at only 600 requests/s with 10. All other warm-ups had no
refusal; p99 of a warm-up was 83 to 500 ms outside the stall. Every row of the journal that is not `APPROVED` is in this table or in the
one above.

### Limits of this

- Three runs in a row on one switch are not independent: at 700 to 900 requests/s one rate has one block for each build. A second session
  could move 700 to either side of the target.
- The cause of the slow runs is still unknown (105 ms at 700 with 30; 232 ms at 700 and 2.9 s at 900 with 10).
- Laptop figures for before and after only. T33 measures on EC2.

Scripts, reports and histograms are in `.claude/logs/bench/T30/` on the machine that ran it (not tracked).

## 2026-12-29 - EC2 c7a.2xlarge: the figure for the outside

**Highest steady rate with p99 under 50 ms and no refusals: 2,000 requests/s** (p99 38.5 ms, the median of six runs of 60 s in two
blocks, 36.6 to 44.5 ms; all 720,000 requests approved). One AWS `c7a.2xlarge` ran everything: the load generator, the switch, the
simulated issuer and PostgreSQL.

**This is from before migration `V8`** (T37a), whose indexes for the ops console make each payment write more. The entry below measures that
on the laptop; it was not measured here.

| Item       | Value                                                                                                                                                                                                              |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Machine    | EC2 `c7a.2xlarge` in `us-east-1`: AMD EPYC 9R14, 8 vCPUs that are 8 cores, 16 GB RAM, no swap; Ubuntu 24.04.5, kernel 7.0.0-1021-aws; Docker 29.10.2, Compose 5.8.1                                                |
| Disk       | One gp3 volume of 30 GiB, 3,000 IOPS and 125 MB/s                                                                                                                                                                  |
| Commit     | `18d0b24`, working tree clean, built on the instance by `compose.yaml` (design 41)                                                                                                                                 |
| JVM        | Temurin 25.0.5.1 in the images; no flags but the switch's `-XX:+ExitOnOutOfMemoryError`, default heap                                                                                                              |
| Database   | PostgreSQL 18.7 (`postgres:18.7-alpine3.24`), defaults: `shared_buffers` 128MB, `max_wal_size` 1GB, `checkpoint_timeout` 300s, `fsync` and `synchronous_commit` on; switch pool 30; a fresh volume for every block |
| Load       | As the baseline: 8 connections, one 60 s warm-up run (not measured), three runs of 60 s, `0100` purchases of amount 1, 100 cards, seed 1. `acquirer-sim load` in its container, on the Docker network              |
| Issuer     | `issuer-sim` (ISSUER_A), latency 20 ms. ISSUER_B ran idle                                                                                                                                                          |
| Conditions | Prometheus and Grafana not running; metrics endpoint on, read twice in a block, not in a run. Ubuntu's apt timers and unattended upgrades stopped                                                                  |
| Target     | p99 under 50 ms, from the planned send time                                                                                                                                                                        |

### Results at 2,000 requests/s

| Run        | Sustained TPS | p50 ms | p99 ms | p99.9 ms | Errors | Timeouts | Notes        |
| ---------- | ------------- | ------ | ------ | -------- | ------ | -------- | ------------ |
| 1          | 1999.2        | 24.1   | 39.7   | 65.0     | 0      | 0        | first block  |
| 2          | 1999.2        | 24.1   | 44.5   | 100.5    | 0      | 0        |              |
| 3          | 1999.2        | 24.1   | 36.8   | 56.1     | 0      | 0        |              |
| 4          | 1999.2        | 24.1   | 36.6   | 58.4     | 0      | 0        | second block |
| 5          | 1999.2        | 24.1   | 37.3   | 59.1     | 0      | 0        |              |
| 6          | 1999.2        | 24.1   | 42.6   | 72.9     | 0      | 0        |              |
| **Median** | 1999.2        | 24.1   | 38.5   | 62.1     | 0      | 0        |              |

### Every block

p99 in ms. Every run sent its requests on time (send lag p99 at most 0.3 ms, none waited for a place) and every request got an
answer. The journal had one row for each.

| Requests/s | Blocks | p99 of each run                        | Median p99 | `91` in the measured runs | `91` in the warm-ups |
| ---------- | ------ | -------------------------------------- | ---------- | ------------------------- | -------------------- |
| 2,000      | 2      | 39.7, 44.5, 36.8 and 36.6, 37.3, 42.6  | 38.5       | 0                         | 602 and 465          |
| 2,250      | 1      | 40.1, 50.3, 30.2                       | 40.1       | 310                       | 1,307                |
| 2,500      | 2      | 70.1, 93.2, 28.8 and 53.0, 52.1, 27.5  | 52.6       | 1,500                     | 1,886 and 1,949      |
| 3,000      | 2      | 45.7, 62.0, 31.8 and 43.2, 46.9, 268.7 | 46.3       | 2,741                     | 3,860 and 4,059      |

Before the blocks, single runs of 30 s after 10 s of warm-up, on two switches whose databases kept growing, gave p99 25 to 46 ms
from 600 to 2,500 requests/s, 43 ms at 3,000, 51 ms at 3,500, 576 ms at 4,000, 70 ms at 5,000 and 424 ms at 6,000, where 70,025 of
180,000 were refused. They only chose the rates above.

### Reading

- **The median does not move.** It is 24.1 to 24.4 ms from 1,000 to 3,000 requests/s, 20 ms of it the simulated issuer. On the laptop
  it was 29 ms.
- **The limit is short stalls, not a lack of processor or connections.** At 2,000 requests/s the machine was about 30% busy, and a step
  held a connection for 1.4 ms on average and waited 0.1 ms for it. Above that rate the issuer's 256 places (design 25) run out in bursts and the switch
  answers `91`. A run without a burst has p99 under 50 ms at every rate up to 3,000; a run with one can have 269 ms. The median of
  3,000 is under the target, but with 2,741 refusals in two blocks it is not called steady.
- **The cause of the stalls was not found.** The two bursts looked at, in one block at 2,500, fell in seconds where the disk wrote
  90 to 115 MB, against 20 MB/s on average; one of them was before the first checkpoint of that block.
- **A cold switch refuses work** in the warm-up at 2,000 requests/s and above. A figure that counted the first minute would be lower.
- **Compared with the laptop** (the entry above: 700 requests/s, only just) the same method gives 2,000. The two differ in processor,
  disk, operating system and in where the programs run, so this says nothing about any one of them.

### Scraping `/metrics` in a loop

The switch was held to two processors (`docker update --cpuset-cpus 0,1`, then a restart, so that the JVM saw two) at 1,000
requests/s. A loop on the other six read `/metrics` again as soon as it had an answer: about 150 reads a second, 1.6 ms each, all
`200`. Blocks in the order off, on, on, off; medians of six runs each.

| Scrape loop | p50 ms | p99 ms | p99.9 ms | p99 of each run                       |
| ----------- | ------ | ------ | -------- | ------------------------------------- |
| Off         | 24.1   | 26.1   | 47.6     | 26.7, 25.9, 26.0 and 26.3, 26.2, 25.8 |
| On          | 24.3   | 28.7   | 50.1     | 29.2, 28.2, 28.6 and 28.8, 28.1, 29.0 |

It costs about 2.6 ms at p99, at a rate of reads that is far above Prometheus's one every few seconds. No run was refused anything.
Not tried: two processors near their limit, or one processor.

### Repeating it

`terraform apply` as in design 42, then on the instance, in the clone:

```sh
sudo systemctl stop apt-daily.timer apt-daily-upgrade.timer unattended-upgrades.service
# for each block: a fresh volume and a new switch
docker compose down -v && docker compose up -d --wait switch
mkdir -p ~/bench && chmod 777 ~/bench   # the load generator writes as user 10001
# once as warm-up, then three times, 10 s apart
docker compose run --rm -T -v ~/bench:/out acquirer-sim load --host switch --bin 99000101 --connections 8 --tps 2000 \
  --duration-s 60 --amount 1 --histogram-out /out/run1.hlog
```

Reports, histograms, `vmstat` and switch logs, and the scripts that ran the blocks, are in `.claude/logs/bench/T33/` on the machine
that started the run (not tracked). The instance ran for 80 minutes, about $0.56 at the prices of design 42, and was destroyed.

### Limits of this

- One session on one instance. 2,000 rests on two blocks, and 2,250 has only one, so the limit could be a little to either side.
- A run is 60 s on a fresh database. What happens over hours, or with a large journal, was not measured.
- The load generator, the issuer and the database share the machine with the switch.
- The disk is a network volume with its provisioned defaults; another volume would give another figure.

## 2026-12-30 - before and after the console's indexes (migration V8)

**With `V8` a payment writes 40% more records to PostgreSQL's log. The median answer takes about 0.3 ms longer, and p99 rises by 2 to 4 ms at the
median: 42.5 ms at 600 requests/s and 47.8 ms at 700, so both still hold the target.** Runs with a stall were more frequent with `V8` (4 of 12
against 2 of 12), but they happen with both builds, and this is too few runs to say that the indexes make them more likely.

| Item       | Value                                                                                                                                                                                                       |
| ---------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Machine    | As the baseline                                                                                                                                                                                             |
| Commit     | `d172c41` with the changes of T37a, not committed yet. "Before" is a copy of the same source without `V8__index_console_searches.sql`, so both have the new metrics                                         |
| JVM        | As the baseline                                                                                                                                                                                             |
| Database   | PostgreSQL 18.7 (`postgres:18.7-alpine3.24`), otherwise as the baseline; switch pool 30; a fresh volume for every block                                                                                     |
| Load       | As the baseline: 8 connections, one 60 s warm-up run, three measured runs of 60 s, `0100` purchases of amount 1                                                                                             |
| Blocks     | A block is one switch: fresh volume, warm-up, three runs 10 s apart. Order: before, after, after, before at 600 requests/s, then the same at 700                                                            |
| Conditions | Power plan Balanced. VS Code, Chrome, Edge and two idle Gradle daemons open; 0.8 to 1.3 GB RAM free at the start of a block. Metrics endpoint read twice in a block, not in a run. No console was searching |
| Target     | p99 under 50 ms, from the planned send time                                                                                                                                                                 |

### Before and after

Medians of six runs. `91` is the sum over the six; every request got an answer.

| Requests/s | p50 ms, before / after | p99 ms, before / after | p99.9 ms, before / after | `91`, before / after | Log records for a payment | Log bytes for a payment |
| ---------- | ---------------------- | ---------------------- | ------------------------ | -------------------- | ------------------------- | ----------------------- |
| 600        | 28.9 / 29.2            | 40.8 / 42.5            | 71.9 / 73.3              | 7 / 0                | 20.6 / 28.9               | 1,920 / 2,620           |
| 700        | 29.2 / 29.5            | 43.7 / 47.8            | 72.0 / 85.4              | 0 / 352              | 20.7 / 29.0               | 1,930 / 2,600           |

### Every measured run

p99 in ms, the two blocks of each build in the order they ran. All runs reached their rate and sent on time (send lag p99 at most 2.3 ms).

| Requests/s | Before `V8`                                     | After `V8`                                         |
| ---------- | ----------------------------------------------- | -------------------------------------------------- |
| 600        | 40.4, 41.6, 343.4 (7 `91`) and 41.1, 39.3, 40.0 | 81.7, 42.4, 107.2 and 42.3, 41.1, 42.6             |
| 700        | 185.6, 43.1, 43.8 and 42.9, 43.5, 46.7          | 41.5, 127.1, 41.3 and 48.1, 47.4, 476.8 (352 `91`) |

### Reading

- **The records are certain.** They are the same in both blocks of a build to within 0.2%, and agree with the trial of design section 47 (19.6 and 27.7).
- **The median is small but steady:** the middle run of each of the four blocks with `V8` is 0.1 to 0.5 ms above those of the blocks without it at the same rate.
- **p99 at the median is close to the noise.** The baseline and T30 differed by 7 ms with the same build in two sessions. At 700 the margin to the
  target is now 2 ms.
- **The stalls decide the tail, as before.** A run with one has a p99 of 82 to 477 ms, a run without one 39 to 48. The `91`s are the issuer's 256 places
  running out for a moment: 7 within 0.04 s before `V8`, 352 over 3 s near the end of a run after it. Their cause is still not known.
- **Warm-ups** refused 0, 101, 0, 0 requests at 600 and 0, 0, 31, 80 at 700, in the order of the blocks: with both builds.

### Limits of this

- Six runs for each cell, in one session. A difference in how often stalls happen would need many more.
- The journal was empty at the start and had at most 170,000 rows at the end. With millions of rows the indexes no longer fit in memory, and that was not measured.
- 700 requests/s is far below what the EC2 machine does. The cost at 2,000 is not known.
- Laptop figures for before and after only.

Scripts, reports and histograms are in `.claude/logs/bench/T37a/` on the machine that ran it (not tracked).
