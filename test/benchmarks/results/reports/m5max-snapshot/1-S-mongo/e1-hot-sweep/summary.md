# 1-S-mongo/e1-hot-sweep: E1 (hot), 1 node(s) on mongo

Peak 9,835.4/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 9,835.4/s at 256 clients, p99 65.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 18,741.9/s answered, failed 47.3% (503,703 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 413.1 | 1.90 | 5.92 | 12,393 | 0 | 0.16 | 0.01 | 0.57 / 0.94 | 1.9 | mongo 0.49, kafka 0.25 | 14.5 |  |
| 4 | 1,073.2 | 3.01 | 9.79 | 32,196 | 0 | 0.18 | 0.04 | 0.48 / 0.52 | 2.8 | mongo 0.64, kafka 0.26 | 4.2 |  |
| 16 | 3,400.1 | 4.13 | 12.03 | 102,003 | 0 | 0.39 | 0.07 | 0.40 / 0.42 | 4.2 | mongo 0.97, kafka 0.29 | 8.8 |  |
| 64 | 7,853.8 | 7.13 | 19.07 | 235,614 | 0 | 0.68 | 0.11 | 0.31 / 0.40 | 5.5 | mongo 1.46, kafka 0.32 | 12.0 |  |
| 256 | 9,835.4 | 28.41 | 65.02 | 295,062 | 0 | 0.88 | 0.12 | 0.31 / 0.36 | 6.4 | mongo 2.02, kafka 0.36 | 13.1 |  |
| 1,024 | 9,145.9 | 154.62 | 358.40 | 274,378 | 0 | 0.82 | 0.13 | 0.28 / 0.31 | 6.6 | mongo 2.14, kafka 0.36 | 13.2 |  |
| 4,096 | 18,741.9 | 94.72 | 1040.38 | 562,256 | 503,703 × http-429-wow.command.busy | 2.82 | 0.36 | 0.30 / 0.33 | 13.2 | – | 19.4 |  |

Load averages before: 17.82 14.59 12.82; after: 18.04 12.31 11.59.
