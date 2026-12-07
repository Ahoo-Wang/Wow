# 3-N-postgres/e3-sweep: E3 (uniform), 3 node(s) on postgres

Peak 7,221.8/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,180.0/s at 256 clients, p99 66.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,422.9/s answered, failed 8.2% (17,087 × 429 wow.command.busy, 148 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 173.2 | 4.70 | 16.06 | 5,197 | 0 | 0.09 | 0.03 | 1.66 / 1.77 | 2.9 | kafka 0.30, postgres 0.25 | 47.4 |  |
| 4 | 878.4 | 4.32 | 10.24 | 26,351 | 0 | 0.16 | 0.06 | 1.63 / 1.75 | 7.8 | postgres 0.88, kafka 0.45 | 30.5 |  |
| 16 | 1,415.3 | 9.73 | 23.93 | 42,459 | 0 | 0.27 | 0.08 | 1.63 / 1.70 | 10.5 | postgres 1.27, kafka 0.48 | 25.2 |  |
| 64 | 3,323.1 | 18.30 | 52.22 | 99,694 | 0 | 0.56 | 0.12 | 1.65 / 1.70 | 13.2 | postgres 1.48, kafka 0.52 | 24.4 |  |
| 256 | 6,180.0 | 40.19 | 66.05 | 185,400 | 0 | 0.85 | 0.16 | 1.81 / 1.86 | 15.1 | postgres 1.61, kafka 0.52 | 34.4 |  |
| 1,024 | 7,221.8 | 121.34 | 389.12 | 216,653 | 0 | 0.97 | 0.15 | 1.70 / 1.77 | 15.6 | postgres 1.64, kafka 0.48 | 42.9 |  |
| 4,096 | 6,422.9 | 385.02 | 6553.60 | 192,688 | 17,087 × http-429-wow.command.busy, 148 × http-504-wow.wait.timeout | 0.87 | 0.10 | 1.88 / 2.23 | 13.2 | – | 69.8 |  |

Load averages before: 59.68 30.68 19.80; after: 64.41 38.58 25.26.
