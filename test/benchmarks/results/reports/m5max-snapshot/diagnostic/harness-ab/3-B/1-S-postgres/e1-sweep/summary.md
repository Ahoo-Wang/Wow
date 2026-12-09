# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 41,510.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 39,136.1/s at 4,096 clients, p99 177.2 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 256 | 25,346.5 | 9.73 | 17.66 | 760,395 | 0 | 2.20 | 0.29 | 0.05 / 0.06 | 10.0 | postgres 1.22, kafka 0.42 | 14.1 |  |
| 1,024 | 41,510.4 | 24.06 | 43.26 | 1,245,313 | 0 | 3.38 | 0.45 | 0.07 / 0.08 | 13.8 | postgres 1.73, kafka 0.41 | 16.4 |  |
| 4,096 | 39,136.1 | 102.40 | 177.15 | 1,174,084 | 0 | 2.90 | 0.42 | 0.07 / 0.09 | 13.8 | – | 24.6 |  |

Load averages before: 11.60 14.69 14.25; after: 24.62 17.60 15.40.
