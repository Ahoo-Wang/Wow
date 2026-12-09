# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 40,793.0/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 38,888.5/s at 4,096 clients, p99 198.7 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,046.0 | 0.80 | 2.90 | 31,379 | 0 | 0.14 | 0.04 | 0.07 / 0.08 | 1.6 | kafka 0.27, postgres 0.21 | 7.7 |  |
| 4 | 1,979.9 | 1.61 | 7.26 | 59,398 | 0 | 0.21 | 0.07 | 0.08 / 0.12 | 3.7 | postgres 0.49, kafka 0.29 | 6.7 |  |
| 16 | 6,470.7 | 2.19 | 5.76 | 194,121 | 0 | 0.65 | 0.14 | 0.09 / 0.11 | 6.0 | postgres 0.82, kafka 0.35 | 5.8 |  |
| 64 | 9,781.5 | 5.25 | 16.89 | 293,444 | 0 | 0.88 | 0.12 | 0.11 / 0.14 | 5.7 | postgres 0.88, kafka 0.39 | 8.0 |  |
| 256 | 24,107.7 | 9.86 | 20.48 | 723,230 | 0 | 2.08 | 0.25 | 0.07 / 0.11 | 9.1 | postgres 1.31, kafka 0.41 | 11.6 |  |
| 1,024 | 40,793.0 | 24.57 | 44.80 | 1,223,790 | 0 | 3.30 | 0.45 | 0.21 / 0.40 | 13.1 | postgres 1.77, kafka 0.40 | 16.6 |  |
| 4,096 | 38,888.5 | 103.42 | 198.66 | 1,166,654 | 0 | 2.86 | 0.41 | 0.64 / 1.78 | 13.5 | – | 17.6 |  |

Load averages before: 8.87 5.25 4.56; after: 13.64 9.27 6.39.
