# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 41,752.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 39,077.8/s at 4,096 clients, p99 184.3 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 256 | 23,255.8 | 9.86 | 55.04 | 697,674 | 0 | 2.05 | 0.27 | 0.07 / 0.10 | 9.3 | postgres 1.24, kafka 0.42 | 18.4 |  |
| 1,024 | 41,752.4 | 24.19 | 42.75 | 1,252,573 | 0 | 3.41 | 0.42 | 0.11 / 0.17 | 12.3 | postgres 1.71, kafka 0.39 | 26.6 |  |
| 4,096 | 39,077.8 | 103.42 | 184.32 | 1,172,333 | 0 | 2.89 | 0.38 | 0.10 / 0.12 | 13.0 | – | 30.0 |  |

Load averages before: 13.25 15.57 14.78; after: 29.97 20.97 17.01.
