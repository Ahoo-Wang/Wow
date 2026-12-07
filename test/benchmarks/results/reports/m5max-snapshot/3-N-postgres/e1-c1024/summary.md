# 3-N-postgres/e1-c1024: E1 (uniform), 3 node(s) on postgres

Result 20,435.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 20,435.7/s at 1,024 clients, p99 115.7 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1,024 | 20,435.7 | 38.91 | 115.71 | 1,226,139 | 0 | 1.77 | 0.26 | 1.74 / 1.80 | 15.6 | – | 62.8 |  |

Load averages before: 64.41 38.58 25.26; after: 58.32 42.44 27.85.
