# 3-N-postgres/e1-c1024: E1 (uniform), 3 node(s) on postgres

Result 23,253.3/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 23,253.3/s at 1,024 clients, p99 102.9 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1,024 | 23,253.3 | 33.28 | 102.91 | 1,395,198 | 0 | 1.96 | 0.25 | 0.27 / 0.82 | 13.9 | – | 63.2 |  |

Load averages before: 42.81 29.98 20.04; after: 63.39 38.58 24.14.
