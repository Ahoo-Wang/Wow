# 3-N-postgres/e1-c1024: E1 (uniform), 3 node(s) on postgres

Result 19,476.6/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 19,476.6/s at 1,024 clients, p99 119.3 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1,024 | 19,476.6 | 39.42 | 119.30 | 1,168,598 | 0 | 1.88 | 0.27 | 0.55 / 0.75 | 15.2 | – | 42.6 |  |

Load averages before: 38.60 28.95 20.24; after: 40.74 31.79 22.06.
