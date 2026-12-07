# 1-S-postgres/e3-sweep: E3 (uniform), 1 node(s) on postgres

Peak 9,491.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,651.8/s at 256 clients, p99 47.4 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,321.5/s answered, failed 68.8% (417,117 × 429 wow.command.busy, 770 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 196.0 | 4.38 | 11.84 | 5,879 | 0 | 0.12 | 0.04 | 1.76 / 1.99 | 3.3 | kafka 0.29, postgres 0.27 | 19.6 |  |
| 4 | 883.7 | 3.84 | 13.63 | 26,511 | 0 | 0.13 | 0.05 | 1.48 / 1.59 | 4.8 | postgres 0.64, kafka 0.35 | 13.1 |  |
| 16 | 2,145.7 | 6.21 | 18.56 | 64,372 | 0 | 0.29 | 0.07 | 1.62 / 1.69 | 6.2 | postgres 0.83, kafka 0.39 | 15.4 |  |
| 64 | 4,218.2 | 12.67 | 77.82 | 126,547 | 0 | 0.51 | 0.08 | 1.59 / 1.65 | 7.5 | postgres 1.09, kafka 0.42 | 15.4 |  |
| 256 | 8,651.8 | 28.54 | 47.36 | 259,554 | 0 | 0.86 | 0.12 | 1.61 / 1.62 | 8.8 | postgres 1.53, kafka 0.40 | 17.0 |  |
| 1,024 | 9,491.7 | 88.58 | 589.82 | 284,750 | 0 | 0.71 | 0.11 | 1.68 / 1.72 | 8.4 | postgres 1.58, kafka 0.41 | 21.3 |  |
| 4,096 | 6,321.5 | 307.20 | 6160.38 | 189,646 | 417,117 × http-429-wow.command.busy, 770 × http-504-wow.wait.timeout | 1.52 | 0.26 | 1.76 / 1.94 | 12.2 | – | 21.8 |  |

Load averages before: 23.65 14.95 9.70; after: 21.40 16.43 11.59.
