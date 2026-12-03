# 1-S-postgres/e1-top: E1 (uniform), 1 node(s) on postgres

Peak 34,334.8/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): 8,192 clients: 21,831.6/s answered, failed 1.8% (12,150 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 34,334.8 | 116.22 | 217.09 | 1,030,044 | 0 | 2.84 | 0.33 | 0.51 / 0.61 | 10.9 | postgres 1.96, kafka 0.48 | 21.1 |  |
| 8,192 | 21,831.6 | 372.74 | 471.04 | 654,949 | 12,150 × http-429-wow.command.busy | 2.23 | 0.21 | 0.47 / 0.58 | 9.0 | – | 22.6 |  |

Load averages before: 15.98 10.37 5.49; after: 19.89 13.20 7.04.
