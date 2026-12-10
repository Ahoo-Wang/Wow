# 1-S-postgres/e1-top: E1 (uniform), 1 node(s) on postgres

Peak 38,808.4/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 38,808.4/s at 4,096 clients, p99 189.4 ms.
Failed more than 1% (not a peak): 8,192 clients: 21,160.6/s answered, failed 3.5% (22,753 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 38,808.4 | 102.91 | 189.44 | 1,164,253 | 0 | 3.02 | 0.40 | 0.36 / 0.55 | 12.5 | postgres 1.78, kafka 0.39 | 18.9 |  |
| 8,192 | 21,160.6 | 378.88 | 487.42 | 634,819 | 22,753 × http-429-wow.command.busy | 2.13 | 0.16 | 0.26 / 0.30 | 9.5 | – | 20.0 |  |

Load averages before: 18.43 9.52 5.03; after: 15.93 11.18 6.13.
