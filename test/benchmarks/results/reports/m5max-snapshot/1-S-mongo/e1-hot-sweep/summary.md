# 1-S-mongo/e1-hot-sweep: E1 (hot), 1 node(s) on mongo

Peak 10,332.7/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,332.7/s at 256 clients, p99 59.1 ms.
Failed more than 1% (not a peak): 4,096 clients: 19,223.4/s answered, failed 47.1% (514,265 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 443.4 | 1.70 | 5.98 | 13,303 | 0 | 0.16 | 0.01 | 0.49 / 0.80 | 1.9 | mongo 0.50, kafka 0.25 | 17.5 |  |
| 4 | 1,060.4 | 3.04 | 10.30 | 31,812 | 0 | 0.18 | 0.05 | 0.38 / 0.45 | 2.9 | mongo 0.68, kafka 0.25 | 4.4 |  |
| 16 | 2,845.6 | 4.83 | 14.46 | 85,369 | 0 | 0.33 | 0.06 | 0.40 / 0.48 | 3.5 | mongo 0.85, kafka 0.26 | 4.8 |  |
| 64 | 7,789.7 | 7.17 | 19.07 | 233,690 | 0 | 0.66 | 0.10 | 0.28 / 0.31 | 4.8 | mongo 1.41, kafka 0.32 | 10.2 |  |
| 256 | 10,332.7 | 27.14 | 59.13 | 309,980 | 0 | 0.92 | 0.13 | 0.27 / 0.29 | 8.0 | mongo 1.94, kafka 0.34 | 10.1 |  |
| 1,024 | 10,270.7 | 137.22 | 303.10 | 308,121 | 0 | 0.92 | 0.12 | 0.27 / 0.31 | 7.8 | mongo 2.25, kafka 0.37 | 12.3 |  |
| 4,096 | 19,223.4 | 94.21 | 1187.84 | 576,701 | 514,265 × http-429-wow.command.busy | 2.91 | 0.40 | 0.45 / 0.77 | 13.4 | – | 20.4 |  |

Load averages before: 19.43 12.99 11.21; after: 24.76 12.95 10.98.
