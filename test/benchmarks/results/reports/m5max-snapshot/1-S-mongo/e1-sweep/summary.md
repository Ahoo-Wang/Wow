# 1-S-mongo/e1-sweep: E1 (uniform), 1 node(s) on mongo

Peak ≥ 28,764.4/s at 4,096 clients (its last step: a lower bound).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 27,726.5/s at 1,024 clients, p99 91.1 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 490.8 | 1.47 | 5.70 | 14,723 | 0 | 0.18 | 0.04 | 0.48 / 0.53 | 2.2 | mongo 0.32, kafka 0.26 | 11.9 |  |
| 4 | 1,480.1 | 2.01 | 7.23 | 44,404 | 0 | 0.23 | 0.07 | 0.32 / 0.36 | 3.2 | mongo 0.53, kafka 0.26 | 7.7 |  |
| 16 | 3,881.8 | 3.55 | 10.49 | 116,454 | 0 | 0.39 | 0.08 | 0.46 / 0.53 | 3.4 | mongo 0.72, kafka 0.28 | 8.9 |  |
| 64 | 7,915.4 | 6.88 | 18.05 | 237,462 | 0 | 0.63 | 0.08 | 0.31 / 0.31 | 3.9 | mongo 1.20, kafka 0.31 | 10.0 |  |
| 256 | 16,498.3 | 14.91 | 30.21 | 494,949 | 0 | 1.45 | 0.18 | 0.34 / 0.45 | 8.9 | mongo 2.93, kafka 0.38 | 12.7 |  |
| 1,024 | 27,726.5 | 35.07 | 91.14 | 831,796 | 0 | 2.07 | 0.31 | 0.27 / 0.33 | 12.7 | mongo 4.74, kafka 0.40 | 13.8 |  |
| 4,096 | 28,764.4 | 136.19 | 309.25 | 862,933 | 0 | 2.01 | 0.30 | 0.29 / 0.32 | 13.8 | – | 20.2 |  |

Load averages before: 13.01 10.81 8.99; after: 22.22 13.40 10.30.
