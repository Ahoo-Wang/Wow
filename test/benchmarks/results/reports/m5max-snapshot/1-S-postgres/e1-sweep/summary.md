# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 40,240.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 40,240.4/s at 1,024 clients, p99 44.0 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 989.7 | 0.87 | 3.01 | 29,690 | 0 | 0.15 | 0.05 | 0.44 / 0.57 | 2.7 | kafka 0.28, postgres 0.22 | 7.1 |  |
| 4 | 2,333.9 | 1.61 | 4.80 | 70,018 | 0 | 0.25 | 0.09 | 0.23 / 0.28 | 4.1 | postgres 0.54, kafka 0.31 | 5.5 |  |
| 16 | 6,208.7 | 2.24 | 6.82 | 186,260 | 0 | 0.67 | 0.10 | 0.26 / 0.29 | 5.0 | postgres 0.83, kafka 0.38 | 8.0 |  |
| 64 | 9,172.9 | 5.82 | 18.18 | 275,186 | 0 | 0.86 | 0.12 | 0.21 / 0.24 | 5.4 | postgres 0.80, kafka 0.38 | 11.2 |  |
| 256 | 24,554.3 | 10.05 | 19.20 | 736,628 | 0 | 2.14 | 0.28 | 0.26 / 0.30 | 9.8 | postgres 1.35, kafka 0.42 | 10.5 |  |
| 1,024 | 40,240.4 | 24.96 | 44.03 | 1,207,213 | 0 | 3.35 | 0.41 | 0.30 / 0.39 | 13.4 | postgres 1.73, kafka 0.41 | 13.9 |  |
| 4,096 | 38,691.8 | 103.42 | 210.94 | 1,160,753 | 0 | 2.89 | 0.41 | 0.32 / 0.38 | 14.0 | – | 19.0 |  |

Load averages before: 7.39 3.08 2.07; after: 18.43 9.52 5.03.
