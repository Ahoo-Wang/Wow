# 1-S-postgres/e1-top: E1 (uniform), 1 node(s) on postgres

Peak 38,737.9/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 38,737.9/s at 4,096 clients, p99 188.4 ms.
Failed more than 1% (not a peak): 8,192 clients: 21,879.5/s answered, failed 3.2% (21,743 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 38,737.9 | 103.94 | 188.41 | 1,162,136 | 0 | 3.00 | 0.40 | 0.19 / 0.35 | 12.2 | postgres 1.95, kafka 0.40 | 16.7 |  |
| 8,192 | 21,879.5 | 370.69 | 503.81 | 656,384 | 21,743 × http-429-wow.command.busy | 2.12 | 0.14 | 0.06 / 0.10 | 8.7 | – | 16.6 |  |

Load averages before: 13.64 9.27 6.39; after: 14.46 10.97 7.34.
