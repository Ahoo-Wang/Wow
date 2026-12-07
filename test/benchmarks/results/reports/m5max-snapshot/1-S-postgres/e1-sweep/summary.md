# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 37,677.5/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 37,677.5/s at 1,024 clients, p99 49.4 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,148.9 | 0.84 | 1.67 | 34,466 | 0 | 0.14 | 0.04 | 1.70 / 1.85 | 3.5 | kafka 0.31, postgres 0.25 | 8.4 |  |
| 4 | 1,654.5 | 1.71 | 7.65 | 49,636 | 0 | 0.20 | 0.06 | 1.62 / 1.74 | 4.2 | postgres 0.44, kafka 0.31 | 8.1 |  |
| 16 | 3,868.0 | 3.18 | 11.52 | 116,041 | 0 | 0.43 | 0.09 | 1.64 / 1.82 | 5.6 | postgres 0.61, kafka 0.38 | 7.8 |  |
| 64 | 8,863.9 | 5.98 | 19.84 | 265,916 | 0 | 0.83 | 0.12 | 1.59 / 1.71 | 7.8 | postgres 0.79, kafka 0.42 | 7.3 |  |
| 256 | 23,597.8 | 10.49 | 19.97 | 707,933 | 0 | 2.05 | 0.26 | 1.61 / 1.74 | 11.8 | postgres 1.34, kafka 0.46 | 12.7 |  |
| 1,024 | 37,677.5 | 26.62 | 49.41 | 1,130,325 | 0 | 3.03 | 0.42 | 1.77 / 1.81 | 14.0 | postgres 1.75, kafka 0.44 | 17.4 |  |
| 4,096 | 36,409.0 | 110.59 | 202.75 | 1,092,269 | 0 | 2.70 | 0.37 | 1.61 / 1.73 | 13.9 | – | 22.5 |  |

Load averages before: 8.83 5.82 5.72; after: 23.43 12.23 8.29.
