Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# Benchmark entry

One entry per measurement run set, appended to `BENCHMARKS.md` (from T27). A number without its machine,
settings and p99 is not quotable.

## <date> - <label: baseline | after <change>>

| Item       | Value                                                            |
| ---------- | ---------------------------------------------------------------- |
| Machine    | <CPU, cores, RAM, OS; EC2 instance type>                         |
| Commit     | <short hash> and whether the working tree was clean              |
| JVM        | <version, flags, heap>                                           |
| Database   | <PostgreSQL version, pool size, key settings; host port>         |
| Load       | <connections, target TPS, duration, warm-up length, message mix> |
| Conditions | <other apps closed? power plan, run count>                       |
| Target     | p99 under <ms>                                                   |

### Results

| Run        | Sustained TPS | p50 ms | p99 ms | p99.9 ms | Errors | Timeouts | Notes |
| ---------- | ------------- | ------ | ------ | -------- | ------ | -------- | ----- |
| 1          |               |        |        |          |        |          |       |
| 2          |               |        |        |          |        |          |       |
| 3          |               |        |        |          |        |          |       |
| **Median** |               |        |        |          |        |          |       |

Latency is measured from the **planned** send time (avoids coordinated omission). Errors are counted, not
dropped.

### Reading

What the numbers say, what limits them, what would be tried next. Laptop figures are for before/after
only; the figure quoted outside the repo comes from the EC2 run.
