# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 41,460.5/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 40,849.3/s at 4,096 clients, p99 178.2 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 256 | 26,242.5 | 9.54 | 17.28 | 787,276 | 0 | 2.30 | 0.29 | 0.07 / 0.09 | 10.2 | postgres 1.22, kafka 0.41 | 14.6 |  |
| 1,024 | 41,460.5 | 24.19 | 45.82 | 1,243,815 | 0 | 3.41 | 0.43 | 0.08 / 0.15 | 13.4 | postgres 1.73, kafka 0.41 | 17.0 |  |
| 4,096 | 40,849.3 | 98.81 | 178.18 | 1,225,478 | 0 | 3.16 | 0.43 | 0.06 / 0.08 | 12.5 | – | 18.2 |  |

Load averages before: 14.75 15.76 14.39; after: 17.49 16.28 14.76.
