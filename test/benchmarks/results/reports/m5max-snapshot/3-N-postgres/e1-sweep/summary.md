# 3-N-postgres/e1-sweep: E1 (uniform), 3 node(s) on postgres

Peak 21,417.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 21,417.7/s at 1,024 clients, p99 107.5 ms.
Failed more than 1% (not a peak): 4,096 clients: 22,038.9/s answered, failed 8.5% (61,296 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 818.3 | 1.08 | 3.01 | 24,548 | 0 | 0.11 | 0.15 | 1.63 / 1.69 | 3.6 | kafka 0.31, postgres 0.24 | 19.6 |  |
| 4 | 1,971.8 | 1.80 | 5.41 | 59,155 | 0 | 0.25 | 0.07 | 1.57 / 1.71 | 5.3 | postgres 0.63, kafka 0.41 | 12.7 |  |
| 16 | 4,247.4 | 3.49 | 8.45 | 127,422 | 0 | 0.66 | 0.15 | 1.67 / 1.73 | 11.6 | postgres 1.27, kafka 0.52 | 12.5 |  |
| 64 | 8,419.2 | 6.82 | 15.04 | 252,577 | 0 | 0.97 | 0.17 | 1.75 / 1.90 | 13.5 | postgres 1.38, kafka 0.52 | 25.6 |  |
| 256 | 15,307.5 | 16.32 | 29.82 | 459,225 | 0 | 1.45 | 0.24 | 1.74 / 1.79 | 15.1 | postgres 1.36, kafka 0.50 | 35.2 |  |
| 1,024 | 21,417.7 | 37.89 | 107.52 | 642,532 | 0 | 1.82 | 0.28 | 1.75 / 1.85 | 15.9 | postgres 1.34, kafka 0.46 | 43.9 |  |
| 4,096 | 22,038.9 | 87.55 | 520.19 | 661,166 | 61,296 × http-429-wow.command.busy | 1.96 | 0.26 | 1.67 / 1.80 | 14.8 | – | 55.4 |  |

Load averages before: 23.89 15.03 13.27; after: 59.68 30.68 19.80.
