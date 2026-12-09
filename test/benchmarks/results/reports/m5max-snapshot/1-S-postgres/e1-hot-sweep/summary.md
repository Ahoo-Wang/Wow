# 1-S-postgres/e1-hot-sweep: E1 (hot), 1 node(s) on postgres

Peak 10,971.7/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,971.7/s at 256 clients, p99 134.1 ms.
Failed more than 1% (not a peak): 4,096 clients: 20,710.3/s answered, failed 47.7% (566,876 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,020.5 | 0.89 | 2.25 | 30,614 | 0 | 0.15 | 0.02 | 0.51 / 0.71 | 2.0 | postgres 0.32, kafka 0.28 | 14.8 |  |
| 4 | 1,948.8 | 1.80 | 5.76 | 58,464 | 0 | 0.20 | 0.06 | 0.33 / 0.36 | 2.9 | postgres 0.66, kafka 0.32 | 4.9 |  |
| 16 | 3,865.3 | 3.39 | 13.89 | 115,959 | 0 | 0.43 | 0.08 | 0.32 / 0.47 | 3.8 | postgres 0.83, kafka 0.32 | 4.4 |  |
| 64 | 10,503.4 | 5.57 | 14.08 | 315,101 | 0 | 1.06 | 0.15 | 0.28 / 0.31 | 8.5 | postgres 1.32, kafka 0.39 | 8.2 |  |
| 256 | 10,971.7 | 25.09 | 134.14 | 329,151 | 0 | 1.09 | 0.17 | 0.29 / 0.33 | 9.0 | postgres 1.46, kafka 0.39 | 12.5 |  |
| 1,024 | 9,334.1 | 132.09 | 454.65 | 280,022 | 0 | 0.91 | 0.12 | 0.28 / 0.32 | 6.3 | postgres 1.25, kafka 0.37 | 19.9 |  |
| 4,096 | 20,710.3 | 92.67 | 1671.17 | 621,308 | 566,876 × http-429-wow.command.busy | 3.21 | 0.44 | 0.32 / 0.38 | 12.7 | – | 28.9 |  |

Load averages before: 16.66 10.60 7.54; after: 26.60 13.74 9.35.
