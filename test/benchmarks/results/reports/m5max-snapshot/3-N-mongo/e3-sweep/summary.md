# 3-N-mongo/e3-sweep: E3 (uniform), 3 node(s) on mongo

Peak 6,216.8/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 5,427.9/s at 256 clients, p99 87.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 5,473.6/s answered, failed 5.5% (7,182 × 429 wow.command.busy, 2,286 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 156.6 | 5.82 | 12.41 | 4,697 | 0 | 0.09 | 0.02 | 0.42 / 0.52 | 2.6 | mongo 0.47, kafka 0.26 | 38.1 |  |
| 4 | 659.2 | 5.60 | 12.29 | 19,775 | 0 | 0.12 | 0.05 | 0.29 / 0.35 | 6.4 | mongo 1.37, kafka 0.37 | 23.3 |  |
| 16 | 1,504.4 | 9.73 | 20.61 | 45,131 | 0 | 0.26 | 0.06 | 0.39 / 0.43 | 8.5 | mongo 2.35, kafka 0.44 | 13.2 |  |
| 64 | 3,046.0 | 20.35 | 38.40 | 91,381 | 0 | 0.47 | 0.10 | 0.34 / 0.37 | 12.1 | mongo 3.40, kafka 0.49 | 16.8 |  |
| 256 | 5,427.9 | 45.57 | 87.04 | 162,836 | 0 | 0.63 | 0.12 | 0.35 / 0.43 | 14.7 | mongo 4.70, kafka 0.46 | 17.9 |  |
| 1,024 | 6,216.8 | 137.22 | 458.75 | 186,504 | 0 | 0.69 | 0.11 | 0.36 / 0.40 | 14.8 | mongo 4.92, kafka 0.46 | 29.0 |  |
| 4,096 | 5,473.6 | 428.03 | 6127.61 | 164,208 | 7,182 × http-429-wow.command.busy, 2,286 × http-504-wow.wait.timeout | 0.66 | 0.11 | 0.37 / 0.43 | 15.0 | – | 41.7 |  |

Load averages before: 48.70 32.14 25.30; after: 39.21 28.06 24.53.
