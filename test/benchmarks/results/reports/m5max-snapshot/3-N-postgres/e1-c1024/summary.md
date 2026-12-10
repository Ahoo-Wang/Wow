# 3-N-postgres/e1-c1024: E1 (uniform), 3 node(s) on postgres

Result 22,140.0/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 22,140.0/s at 1,024 clients, p99 106.0 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1,024 | 22,140.0 | 34.56 | 105.98 | 1,328,399 | 0 | 1.90 | 0.29 | 0.32 / 0.38 | 15.5 | – | 44.2 |  |

Load averages before: 47.88 32.39 21.62; after: 39.00 33.01 22.85.
