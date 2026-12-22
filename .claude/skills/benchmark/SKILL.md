---
name: benchmark
description: Run a load benchmark of the switch the careful way (warm-up, repeated runs, recorded machine and settings, errors counted) and record the result in BENCHMARKS.md. Use for the baseline and after-fix measurements, never for casual timing.
---

Model to use: Sonnet 5.5 | Effort to use: low | Mode: MANUAL

# benchmark

A number without its machine, settings and p99 is not quotable. Laptop numbers are only for before/after
comparisons; the figure used outside the repo comes from the EC2 run.

## Before the run

1. Same commit for a before/after pair; the working tree is clean. Record the commit hash.
2. Close IntelliJ, browsers and other containers (only about 2.6 GB RAM is free). Power plan: high
   performance. Note anything still running.
3. Start the stack on the benchmark ports (PostgreSQL 18 on host port **5433**, never the service on
   5432). Use the same JVM flags and pool size as the other run of the pair.
4. Set the target: highest steady TPS with p99 under the target latency (for example 50 ms).

## Run

1. Warm up first (at least 60 s at load); discard it.
2. Three runs or more, same settings. The load generator sends on a fixed schedule and measures from the
   **planned** send time (no coordinated omission). Output is an HdrHistogram.
3. Count errors and timeouts; a run with unexplained errors is not valid.
4. Record the median of the runs and the spread.

## Record

Append an entry from `.claude/templates/benchmark-entry.md` to `BENCHMARKS.md`: machine, commit, JVM,
database, load, conditions, per-run table, and one paragraph reading the result. For a fix, keep the
before and after entries side by side with identical settings.

## Do not

- Do not compare runs from different machines or settings.
- Do not quote a TPS without the p99, the machine and the settings.
- Do not run this on EC2 without the Terraform plan and cost check from T32.
