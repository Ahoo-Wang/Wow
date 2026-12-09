# 1-S-mongo/e3-sweep: E3 (uniform), 1 node(s) on mongo

Peak 9,145.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,442.0/s at 256 clients, p99 78.3 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,448.7/s answered, failed 74.1% (554,318 × 429 wow.command.busy, 501 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 219.8 | 4.16 | 8.89 | 6,594 | 0 | 0.13 | 0.03 | 0.40 / 0.44 | 2.1 | mongo 0.43, kafka 0.24 | 19.2 |  |
| 4 | 523.7 | 6.72 | 18.05 | 15,710 | 0 | 0.12 | 0.08 | 0.47 / 0.54 | 3.5 | mongo 0.70, kafka 0.27 | 13.2 |  |
| 16 | 1,579.8 | 9.41 | 20.99 | 47,395 | 0 | 0.22 | 0.05 | 0.48 / 0.50 | 3.8 | mongo 1.18, kafka 0.28 | 7.6 |  |
| 64 | 3,209.9 | 17.92 | 81.41 | 96,298 | 0 | 0.33 | 0.05 | 0.35 / 0.39 | 5.7 | mongo 1.93, kafka 0.31 | 10.7 |  |
| 256 | 6,442.0 | 37.89 | 78.33 | 193,259 | 0 | 0.65 | 0.09 | 0.44 / 0.51 | 8.8 | mongo 3.96, kafka 0.37 | 14.8 |  |
| 1,024 | 9,145.7 | 106.50 | 296.96 | 274,371 | 0 | 0.66 | 0.11 | 0.33 / 0.39 | 9.8 | mongo 4.51, kafka 0.39 | 18.7 |  |
| 4,096 | 6,448.7 | 372.74 | 6684.67 | 193,461 | 554,318 × http-429-wow.command.busy, 501 × http-504-wow.wait.timeout | 1.75 | 0.20 | 0.34 / 0.36 | 12.9 | – | 23.7 |  |

Load averages before: 23.41 18.05 12.51; after: 19.03 16.26 12.93.
