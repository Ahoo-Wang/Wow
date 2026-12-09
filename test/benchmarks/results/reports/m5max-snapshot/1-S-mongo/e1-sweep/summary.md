# 1-S-mongo/e1-sweep: E1 (uniform), 1 node(s) on mongo

Peak ≥ 28,406.1/s at 4,096 clients (its last step: a lower bound).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 27,929.6/s at 1,024 clients, p99 74.8 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 508.4 | 1.46 | 5.57 | 15,252 | 0 | 0.18 | 0.04 | 0.60 / 0.71 | 2.0 | mongo 0.33, kafka 0.26 | 13.8 |  |
| 4 | 1,555.3 | 1.94 | 6.82 | 46,659 | 0 | 0.23 | 0.06 | 0.37 / 0.40 | 3.2 | mongo 0.55, kafka 0.27 | 9.0 |  |
| 16 | 4,000.1 | 3.47 | 9.79 | 120,003 | 0 | 0.42 | 0.08 | 0.45 / 0.53 | 3.5 | mongo 0.77, kafka 0.30 | 7.7 |  |
| 64 | 8,744.3 | 6.66 | 16.51 | 262,328 | 0 | 0.74 | 0.09 | 0.36 / 0.45 | 5.1 | mongo 1.36, kafka 0.33 | 9.7 |  |
| 256 | 16,368.3 | 15.10 | 28.67 | 491,048 | 0 | 1.45 | 0.19 | 0.28 / 0.31 | 9.2 | mongo 2.86, kafka 0.38 | 12.4 |  |
| 1,024 | 27,929.6 | 35.07 | 74.75 | 837,887 | 0 | 2.10 | 0.29 | 0.49 / 0.95 | 12.5 | mongo 4.73, kafka 0.40 | 25.8 |  |
| 4,096 | 28,406.1 | 136.19 | 331.77 | 852,184 | 0 | 2.01 | 0.27 | 0.33 / 0.38 | 13.1 | – | 27.1 |  |

Load averages before: 17.18 13.14 9.38; after: 26.64 16.17 11.29.
