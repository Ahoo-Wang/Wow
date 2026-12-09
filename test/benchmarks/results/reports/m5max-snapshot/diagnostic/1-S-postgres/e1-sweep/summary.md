# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 39,400.0/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 39,400.0/s at 1,024 clients, p99 45.1 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,019.0 | 0.84 | 2.94 | 30,570 | 0 | 0.15 | 0.04 | 1.32 / 2.83 | 2.5 | kafka 0.28, postgres 0.22 | 8.2 |  |
| 4 | 1,925.1 | 1.61 | 7.20 | 57,752 | 0 | 0.22 | 0.08 | 0.33 / 0.42 | 3.5 | postgres 0.47, kafka 0.30 | 8.7 |  |
| 16 | 6,174.5 | 2.24 | 6.69 | 185,236 | 0 | 0.65 | 0.10 | 0.27 / 0.28 | 4.8 | postgres 0.81, kafka 0.37 | 10.8 |  |
| 64 | 8,980.6 | 5.89 | 19.20 | 269,419 | 0 | 0.85 | 0.12 | 0.27 / 0.29 | 5.6 | postgres 0.79, kafka 0.38 | 10.6 |  |
| 256 | 23,422.4 | 10.24 | 22.27 | 702,673 | 0 | 2.06 | 0.27 | 0.29 / 0.33 | 9.4 | postgres 1.32, kafka 0.43 | 16.4 |  |
| 1,024 | 39,400.0 | 25.34 | 45.05 | 1,181,999 | 0 | 3.33 | 0.41 | 0.32 / 0.35 | 13.4 | postgres 1.71, kafka 0.42 | 21.8 |  |
| 4,096 | 38,757.2 | 102.91 | 205.82 | 1,162,717 | 0 | 2.99 | 0.39 | 0.32 / 0.36 | 13.0 | – | 25.7 |  |

Load averages before: 9.26 12.88 19.20; after: 25.64 16.33 18.56.
