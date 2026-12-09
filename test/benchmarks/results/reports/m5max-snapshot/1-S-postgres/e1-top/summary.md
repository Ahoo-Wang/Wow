# 1-S-postgres/e1-top: E1 (uniform), 1 node(s) on postgres

Peak 37,600.2/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): 8,192 clients: 20,884.9/s answered, failed 3.4% (22,255 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 37,600.2 | 105.47 | 215.04 | 1,128,007 | 0 | 2.98 | 0.43 | 0.37 / 0.50 | 12.8 | postgres 1.74, kafka 0.41 | 17.3 |  |
| 8,192 | 20,884.9 | 389.12 | 548.86 | 626,546 | 22,255 × http-429-wow.command.busy | 2.12 | 0.16 | 0.32 / 0.32 | 8.2 | – | 16.1 |  |

Load averages before: 14.79 8.56 4.60; after: 15.39 10.44 5.71.
