# 3-N-mongo/e1-c1024: E1 (uniform), 3 node(s) on mongo

Result 17,688.3/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 17,688.3/s at 1,024 clients, p99 169.0 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1,024 | 17,688.3 | 43.01 | 168.96 | 1,061,297 | 0 | 1.37 | 0.24 | 0.54 / 1.00 | 15.2 | – | 47.0 |  |

Load averages before: 36.31 27.64 24.41; after: 40.11 31.05 26.00.
