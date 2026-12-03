# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 35,786.9/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 34,316.4/s at 4,096 clients, p99 199.7 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 547.4 | 1.40 | 4.16 | 16,422 | 0 | 0.06 | 0.02 | 0.64 / 0.72 | 1.6 | kafka 0.28, postgres 0.18 | 6.3 |  |
| 4 | 2,251.3 | 1.61 | 5.79 | 67,540 | 0 | 0.25 | 0.04 | 0.59 / 0.97 | 3.4 | postgres 0.50, kafka 0.33 | 7.6 |  |
| 16 | 6,250.8 | 2.29 | 6.14 | 187,525 | 0 | 0.70 | 0.14 | 0.53 / 0.58 | 6.7 | postgres 0.82, kafka 0.38 | 8.3 |  |
| 64 | 10,920.0 | 5.05 | 13.76 | 327,600 | 0 | 1.08 | 0.15 | 0.37 / 0.57 | 7.0 | postgres 0.95, kafka 0.42 | 12.2 |  |
| 256 | 23,200.1 | 10.75 | 19.33 | 696,002 | 0 | 2.20 | 0.29 | 0.48 / 0.51 | 10.7 | postgres 1.47, kafka 0.49 | 14.3 |  |
| 1,024 | 35,786.9 | 27.90 | 53.76 | 1,073,606 | 0 | 3.14 | 0.38 | 0.58 / 0.66 | 13.3 | postgres 1.83, kafka 0.46 | 20.0 |  |
| 4,096 | 34,316.4 | 117.76 | 199.68 | 1,029,492 | 0 | 2.71 | 0.38 | 0.60 / 0.62 | 12.5 | – | 18.9 |  |

Load averages before: 5.99 3.40 2.07; after: 15.98 10.37 5.49.
