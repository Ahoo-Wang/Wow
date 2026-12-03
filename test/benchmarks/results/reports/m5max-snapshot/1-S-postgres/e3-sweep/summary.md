# 1-S-postgres/e3-sweep: E3 (uniform), 1 node(s) on postgres

Peak 9,253.6/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,699.7/s at 256 clients, p99 49.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,185.8/s answered, failed 65.5% (349,415 × 429 wow.command.busy, 2,557 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 518.4 | 1.81 | 4.64 | 15,552 | 0 | 0.12 | 0.05 | 0.60 / 0.71 | 2.9 | postgres 0.37, kafka 0.30 | 17.9 |  |
| 4 | 1,019.6 | 3.60 | 11.26 | 30,589 | 0 | 0.14 | 0.04 | 0.43 / 0.54 | 3.9 | postgres 0.68, kafka 0.33 | 11.3 |  |
| 16 | 1,591.9 | 8.26 | 27.52 | 47,757 | 0 | 0.22 | 0.05 | 0.41 / 0.52 | 4.3 | postgres 0.59, kafka 0.34 | 9.8 |  |
| 64 | 5,236.5 | 11.33 | 25.21 | 157,096 | 0 | 0.64 | 0.09 | 0.60 / 0.62 | 7.2 | postgres 1.26, kafka 0.42 | 11.4 |  |
| 256 | 8,699.7 | 27.01 | 49.66 | 260,991 | 0 | 0.91 | 0.09 | 0.56 / 0.67 | 6.3 | postgres 1.45, kafka 0.39 | 14.8 |  |
| 1,024 | 9,253.6 | 84.99 | 700.41 | 277,608 | 0 | 0.73 | 0.10 | 0.43 / 0.62 | 6.9 | postgres 1.48, kafka 0.39 | 17.0 |  |
| 4,096 | 6,185.8 | 319.49 | 3932.16 | 185,574 | 349,415 × http-429-wow.command.busy, 2,557 × http-504-wow.wait.timeout | 1.44 | 0.23 | 0.40 / 0.56 | 10.9 | – | 15.9 |  |

Load averages before: 19.89 13.20 7.04; after: 12.89 12.45 8.30.
