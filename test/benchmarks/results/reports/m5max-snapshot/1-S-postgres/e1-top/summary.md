# 1-S-postgres/e1-top: E1 (uniform), 1 node(s) on postgres

Peak 37,471.8/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 37,471.8/s at 4,096 clients, p99 197.6 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 37,471.8 | 107.52 | 197.63 | 1,124,154 | 0 | 2.86 | 0.41 | 1.64 / 1.72 | 13.4 | postgres 1.89, kafka 0.42 | 25.2 |  |
| 8,192 | 20,565.5 | 397.31 | 477.18 | 616,966 | 2,952 × http-429-wow.command.busy | 2.09 | 0.20 | 1.57 / 1.66 | 10.0 | – | 24.8 |  |

Load averages before: 23.43 12.23 8.29; after: 23.65 14.95 9.70.
