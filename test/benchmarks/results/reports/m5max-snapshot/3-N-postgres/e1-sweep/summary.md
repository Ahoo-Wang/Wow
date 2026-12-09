# 3-N-postgres/e1-sweep: E1 (uniform), 3 node(s) on postgres

Peak 24,635.2/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 24,635.2/s at 1,024 clients, p99 93.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 25,176.9/s answered, failed 8.3% (68,773 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 789.8 | 1.10 | 2.98 | 23,693 | 0 | 0.11 | 0.04 | 0.12 / 0.14 | 2.4 | kafka 0.28, postgres 0.21 | 13.5 |  |
| 4 | 1,183.1 | 2.86 | 7.58 | 35,492 | 0 | 0.17 | 0.05 | 0.11 / 0.12 | 2.5 | postgres 0.43, kafka 0.33 | 9.3 |  |
| 16 | 3,548.0 | 3.85 | 10.81 | 106,439 | 0 | 0.52 | 0.15 | 0.19 / 0.44 | 9.0 | postgres 1.09, kafka 0.45 | 9.3 |  |
| 64 | 8,774.6 | 6.37 | 14.85 | 263,237 | 0 | 1.02 | 0.16 | 0.15 / 0.20 | 11.7 | postgres 1.38, kafka 0.48 | 15.0 |  |
| 256 | 17,819.8 | 14.02 | 26.37 | 534,595 | 0 | 1.61 | 0.26 | 0.18 / 0.27 | 14.7 | postgres 1.41, kafka 0.46 | 28.1 |  |
| 1,024 | 24,635.2 | 32.13 | 93.69 | 739,055 | 0 | 2.05 | 0.28 | 0.13 / 0.15 | 15.3 | postgres 1.45, kafka 0.44 | 37.6 |  |
| 4,096 | 25,176.9 | 80.38 | 458.75 | 755,306 | 68,773 × http-429-wow.command.busy | 2.27 | 0.28 | 0.53 / 1.17 | 15.2 | – | 48.7 |  |

Load averages before: 15.40 10.75 10.28; after: 49.41 25.00 15.96.
