# 3-N-postgres/e1-sweep: E1 (uniform), 3 node(s) on postgres

Peak 23,664.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 23,664.4/s at 1,024 clients, p99 94.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 24,344.1/s answered, failed 8.5% (67,421 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 775.5 | 1.10 | 2.99 | 23,264 | 0 | 0.12 | 0.21 | 0.47 / 0.49 | 2.6 | kafka 0.28, postgres 0.19 | 12.2 |  |
| 4 | 1,030.3 | 3.21 | 8.57 | 30,908 | 0 | 0.15 | 0.04 | 0.41 / 0.43 | 2.9 | postgres 0.34, kafka 0.33 | 8.2 |  |
| 16 | 3,920.0 | 3.55 | 9.66 | 117,600 | 0 | 0.59 | 0.16 | 0.29 / 0.34 | 8.9 | postgres 1.04, kafka 0.45 | 11.3 |  |
| 64 | 8,207.5 | 6.66 | 16.38 | 246,224 | 0 | 0.98 | 0.16 | 0.32 / 0.34 | 11.1 | postgres 1.32, kafka 0.48 | 17.4 |  |
| 256 | 17,611.2 | 14.27 | 24.96 | 528,335 | 0 | 1.62 | 0.26 | 0.40 / 0.52 | 14.8 | postgres 1.44, kafka 0.49 | 23.4 |  |
| 1,024 | 23,664.4 | 34.05 | 94.72 | 709,932 | 0 | 2.04 | 0.27 | 0.37 / 0.43 | 15.2 | postgres 1.44, kafka 0.45 | 35.4 |  |
| 4,096 | 24,344.1 | 79.36 | 471.04 | 730,323 | 67,421 × http-429-wow.command.busy | 2.22 | 0.28 | 0.88 / 1.87 | 14.7 | – | 46.4 |  |

Load averages before: 14.29 12.16 11.57; after: 40.08 22.86 15.89.
