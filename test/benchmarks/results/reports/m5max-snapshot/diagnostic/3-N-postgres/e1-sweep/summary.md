# 3-N-postgres/e1-sweep: E1 (uniform), 3 node(s) on postgres

Peak 23,268.2/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 23,268.2/s at 1,024 clients, p99 99.8 ms.
Failed more than 1% (not a peak): 4,096 clients: 24,489.1/s answered, failed 8.5% (68,381 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 781.1 | 1.12 | 2.93 | 23,433 | 0 | 0.12 | 0.13 | 0.43 / 0.53 | 2.6 | kafka 0.29, postgres 0.21 | 10.6 |  |
| 4 | 1,493.5 | 2.02 | 6.91 | 44,805 | 0 | 0.21 | 0.08 | 0.32 / 0.35 | 4.8 | postgres 0.49, kafka 0.35 | 8.0 |  |
| 16 | 3,042.9 | 4.45 | 13.57 | 91,286 | 0 | 0.45 | 0.10 | 0.30 / 0.34 | 7.0 | postgres 0.91, kafka 0.43 | 7.6 |  |
| 64 | 7,815.8 | 6.72 | 20.22 | 234,473 | 0 | 0.91 | 0.15 | 0.31 / 0.34 | 10.5 | postgres 1.28, kafka 0.46 | 12.6 |  |
| 256 | 17,189.4 | 14.46 | 27.65 | 515,682 | 0 | 1.60 | 0.24 | 0.46 / 0.60 | 14.3 | postgres 1.42, kafka 0.49 | 19.7 |  |
| 1,024 | 23,268.2 | 34.30 | 99.84 | 698,045 | 0 | 2.02 | 0.29 | 0.48 / 0.70 | 15.6 | postgres 1.43, kafka 0.44 | 38.4 |  |
| 4,096 | 24,489.1 | 81.41 | 464.89 | 734,673 | 68,381 × http-429-wow.command.busy | 2.24 | 0.27 | 0.40 / 0.47 | 15.1 | – | 48.4 |  |

Load averages before: 12.85 11.88 15.19; after: 45.77 23.69 18.70.
