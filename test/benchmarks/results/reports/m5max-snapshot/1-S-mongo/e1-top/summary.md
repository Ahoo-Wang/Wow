# 1-S-mongo/e1-top: E1 (uniform), 1 node(s) on mongo

Peak 27,597.1/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 27,597.1 | 139.26 | 356.35 | 827,913 | 0 | 1.96 | 0.25 | 0.33 / 0.38 | 12.3 | mongo 4.34, kafka 0.37 | 21.8 |  |
| 8,192 | 18,442.9 | 442.37 | 518.14 | 553,288 | 0 | 1.89 | 0.16 | 0.29 / 0.36 | 10.5 | – | 17.7 |  |

Load averages before: 22.22 13.40 10.30; after: 15.47 13.60 10.69.
