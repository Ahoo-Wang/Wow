# 1-S-postgres/e1-zipf-sweep: E1 (zipf), 1 node(s) on postgres

Peak 18,145.0/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,069.0/s at 256 clients, p99 31.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 23,392.1/s answered, failed 14.8% (121,758 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,057.3 | 0.89 | 1.79 | 31,718 | 0 | 0.16 | 0.05 | 0.40 / 0.60 | 2.7 | kafka 0.26, postgres 0.25 | 11.4 |  |
| 4 | 2,087.0 | 1.70 | 6.14 | 62,609 | 0 | 0.22 | 0.07 | 0.22 / 0.27 | 3.4 | postgres 0.57, kafka 0.30 | 8.5 |  |
| 16 | 5,077.3 | 2.53 | 8.96 | 152,318 | 0 | 0.56 | 0.09 | 0.22 / 0.29 | 4.7 | postgres 0.83, kafka 0.36 | 7.4 |  |
| 64 | 10,794.8 | 4.99 | 14.91 | 323,845 | 0 | 1.05 | 0.16 | 0.29 / 0.34 | 8.2 | postgres 1.15, kafka 0.40 | 8.6 |  |
| 256 | 18,069.0 | 12.10 | 31.74 | 542,070 | 0 | 1.66 | 0.19 | 0.26 / 0.31 | 9.9 | postgres 1.66, kafka 0.41 | 10.8 |  |
| 1,024 | 18,145.0 | 14.78 | 333.82 | 544,351 | 0 | 1.64 | 0.16 | 0.26 / 0.31 | 9.4 | postgres 2.02, kafka 0.42 | 11.5 |  |
| 4,096 | 23,392.1 | 43.01 | 1613.82 | 701,763 | 121,758 × http-429-wow.command.busy | 2.10 | 0.22 | 0.28 / 0.31 | 12.4 | – | 20.0 |  |

Load averages before: 12.40 11.52 7.63; after: 20.25 12.91 9.02.
