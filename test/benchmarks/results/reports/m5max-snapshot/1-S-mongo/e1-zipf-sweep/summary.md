# 1-S-mongo/e1-zipf-sweep: E1 (zipf), 1 node(s) on mongo

Peak 15,803.6/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,561.2/s at 256 clients, p99 41.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 18,201.0/s answered, failed 14.6% (93,598 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 484.5 | 1.53 | 5.60 | 14,534 | 0 | 0.19 | 0.14 | 0.49 / 0.62 | 1.9 | mongo 0.33, kafka 0.23 | 15.9 |  |
| 4 | 1,404.0 | 2.16 | 7.55 | 42,119 | 0 | 0.23 | 0.12 | 0.38 / 0.46 | 3.1 | mongo 0.59, kafka 0.28 | 10.3 |  |
| 16 | 3,544.5 | 3.92 | 11.71 | 106,334 | 0 | 0.40 | 0.08 | 0.44 / 0.48 | 4.3 | mongo 0.82, kafka 0.28 | 10.2 |  |
| 64 | 8,049.9 | 7.04 | 19.58 | 241,497 | 0 | 0.70 | 0.10 | 0.36 / 0.41 | 5.4 | mongo 1.37, kafka 0.32 | 13.8 |  |
| 256 | 14,561.2 | 15.87 | 40.96 | 436,837 | 0 | 1.29 | 0.17 | 0.37 / 0.46 | 8.1 | mongo 2.52, kafka 0.39 | 13.2 |  |
| 1,024 | 15,803.6 | 18.94 | 409.60 | 474,109 | 0 | 1.38 | 0.18 | 0.44 / 0.61 | 8.8 | mongo 3.10, kafka 0.38 | 13.4 |  |
| 4,096 | 18,201.0 | 59.65 | 1761.28 | 546,030 | 93,598 × http-429-wow.command.busy | 1.49 | 0.21 | 0.33 / 0.34 | 14.1 | – | 19.4 |  |

Load averages before: 19.03 16.26 12.93; after: 17.82 14.59 12.82.
