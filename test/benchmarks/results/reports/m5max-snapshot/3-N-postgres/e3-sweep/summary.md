# 3-N-postgres/e3-sweep: E3 (uniform), 3 node(s) on postgres

Peak 8,003.1/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,971.3/s at 256 clients, p99 60.4 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,810.3/s answered, failed 6.2% (10,473 × 429 wow.command.busy, 3,030 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 404.1 | 2.38 | 4.86 | 12,123 | 0 | 0.14 | 0.04 | 0.36 / 0.39 | 3.2 | postgres 0.36, kafka 0.30 | 44.0 |  |
| 4 | 887.2 | 4.29 | 9.86 | 26,616 | 0 | 0.16 | 0.06 | 0.22 / 0.24 | 8.5 | postgres 0.89, kafka 0.43 | 27.4 |  |
| 16 | 1,756.1 | 8.57 | 18.18 | 52,684 | 0 | 0.33 | 0.07 | 0.31 / 0.32 | 9.3 | postgres 1.46, kafka 0.48 | 23.9 |  |
| 64 | 3,225.5 | 17.54 | 128.00 | 96,765 | 0 | 0.54 | 0.11 | 0.29 / 0.36 | 11.5 | postgres 1.47, kafka 0.48 | 27.7 |  |
| 256 | 6,971.3 | 36.09 | 60.41 | 209,140 | 0 | 0.92 | 0.15 | 0.31 / 0.33 | 14.5 | postgres 1.71, kafka 0.49 | 34.6 |  |
| 1,024 | 8,003.1 | 109.57 | 333.82 | 240,093 | 0 | 1.03 | 0.15 | 0.35 / 0.43 | 14.9 | postgres 1.80, kafka 0.47 | 39.9 |  |
| 4,096 | 6,810.3 | 323.58 | 2686.97 | 204,310 | 10,473 × http-429-wow.command.busy, 3,030 × http-504-wow.wait.timeout | 0.91 | 0.13 | 0.32 / 0.36 | 13.5 | – | 45.4 |  |

Load averages before: 51.20 27.07 17.15; after: 47.88 32.39 21.62.
