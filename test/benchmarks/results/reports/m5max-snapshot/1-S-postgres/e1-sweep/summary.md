# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 39,220.2/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 39,220.2/s at 1,024 clients, p99 47.9 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,019.2 | 0.89 | 2.80 | 30,577 | 0 | 0.21 | 0.09 | 0.51 / 0.66 | 2.8 | kafka 0.28, postgres 0.20 | 8.3 |  |
| 4 | 2,148.5 | 1.61 | 6.50 | 64,456 | 0 | 0.24 | 0.08 | 0.29 / 0.38 | 3.7 | postgres 0.50, kafka 0.30 | 6.6 |  |
| 16 | 5,891.9 | 2.27 | 7.97 | 176,758 | 0 | 0.62 | 0.10 | 0.34 / 0.40 | 4.8 | postgres 0.77, kafka 0.37 | 7.9 |  |
| 64 | 9,328.7 | 5.73 | 17.92 | 279,862 | 0 | 0.88 | 0.13 | 0.25 / 0.26 | 6.9 | postgres 0.76, kafka 0.38 | 7.9 |  |
| 256 | 24,152.9 | 10.18 | 18.94 | 724,587 | 0 | 2.14 | 0.29 | 0.34 / 0.44 | 10.9 | postgres 1.36, kafka 0.42 | 8.3 |  |
| 1,024 | 39,220.2 | 25.47 | 47.87 | 1,176,606 | 0 | 3.34 | 0.42 | 0.50 / 1.02 | 13.0 | postgres 1.72, kafka 0.42 | 15.6 |  |
| 4,096 | 37,432.3 | 106.50 | 228.35 | 1,122,969 | 0 | 2.81 | 0.41 | 0.31 / 0.34 | 13.3 | – | 16.8 |  |

Load averages before: 9.54 3.20 2.02; after: 14.79 8.56 4.60.
