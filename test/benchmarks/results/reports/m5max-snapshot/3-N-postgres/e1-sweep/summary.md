# 3-N-postgres/e1-sweep: E1 (uniform), 3 node(s) on postgres

Peak 23,721.9/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 23,721.9/s at 1,024 clients, p99 95.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 24,509.8/s answered, failed 8.5% (68,176 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 839.9 | 1.05 | 2.67 | 25,198 | 0 | 0.11 | 0.10 | 0.38 / 0.41 | 2.6 | kafka 0.29, postgres 0.23 | 15.1 |  |
| 4 | 2,184.8 | 1.74 | 4.16 | 65,544 | 0 | 0.28 | 0.10 | 0.26 / 0.33 | 6.4 | postgres 0.67, kafka 0.39 | 11.9 |  |
| 16 | 4,407.3 | 3.39 | 7.87 | 132,219 | 0 | 0.69 | 0.15 | 0.27 / 0.32 | 10.1 | postgres 1.34, kafka 0.47 | 11.9 |  |
| 64 | 8,970.9 | 6.40 | 14.08 | 269,126 | 0 | 1.06 | 0.17 | 0.30 / 0.33 | 13.1 | postgres 1.45, kafka 0.49 | 21.8 |  |
| 256 | 17,345.8 | 14.34 | 27.52 | 520,374 | 0 | 1.58 | 0.24 | 0.32 / 0.40 | 14.8 | postgres 1.42, kafka 0.47 | 26.6 |  |
| 1,024 | 23,721.9 | 33.79 | 95.74 | 711,658 | 0 | 2.03 | 0.28 | 0.43 / 0.69 | 15.4 | postgres 1.43, kafka 0.45 | 38.5 |  |
| 4,096 | 24,509.8 | 80.89 | 471.04 | 735,293 | 68,176 × http-429-wow.command.busy | 2.22 | 0.27 | 0.49 / 0.82 | 15.3 | – | 55.6 |  |

Load averages before: 17.72 12.86 11.07; after: 55.57 27.51 17.25.
