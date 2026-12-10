# 3-N-mongo/e3-sweep: E3 (uniform), 3 node(s) on mongo

Peak 6,186.8/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 5,518.5/s at 256 clients, p99 89.1 ms.
Failed more than 1% (not a peak): 4,096 clients: 5,696.9/s answered, failed 4.0% (5,383 × 429 wow.command.busy, 1,672 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 156.3 | 5.92 | 12.10 | 4,690 | 0 | 0.09 | 0.03 | 0.41 / 0.46 | 2.6 | mongo 0.38, kafka 0.25 | 39.5 |  |
| 4 | 663.3 | 5.60 | 12.41 | 19,900 | 0 | 0.12 | 0.10 | 0.26 / 0.29 | 4.7 | mongo 1.31, kafka 0.36 | 24.1 |  |
| 16 | 1,467.1 | 9.92 | 22.27 | 44,014 | 0 | 0.24 | 0.06 | 0.43 / 0.76 | 8.5 | mongo 2.26, kafka 0.42 | 15.5 |  |
| 64 | 3,197.6 | 19.45 | 37.12 | 95,928 | 0 | 0.50 | 0.10 | 0.47 / 0.59 | 12.1 | mongo 3.37, kafka 0.49 | 24.5 |  |
| 256 | 5,518.5 | 44.80 | 89.09 | 165,554 | 0 | 0.66 | 0.11 | 0.38 / 0.60 | 14.2 | mongo 4.64, kafka 0.47 | 35.6 |  |
| 1,024 | 6,186.8 | 135.17 | 471.04 | 185,605 | 0 | 0.66 | 0.10 | 0.28 / 0.36 | 14.8 | mongo 4.93, kafka 0.45 | 45.2 |  |
| 4,096 | 5,696.9 | 303.10 | 7405.57 | 170,908 | 5,383 × http-429-wow.command.busy, 1,672 × http-504-wow.wait.timeout | 0.66 | 0.09 | 0.18 / 0.34 | 14.3 | – | 44.1 |  |

Load averages before: 50.18 32.77 25.86; after: 40.94 32.50 26.96.
