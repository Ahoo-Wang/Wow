# 3-N-postgres/e3-sweep: E3 (uniform), 3 node(s) on postgres

Peak 7,904.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,888.4/s at 256 clients, p99 62.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,673.9/s answered, failed 7.6% (16,314 × 429 wow.command.busy, 227 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 414.2 | 2.33 | 4.19 | 12,426 | 0 | 0.13 | 0.12 | 0.74 / 1.53 | 4.1 | kafka 0.30, postgres 0.30 | 34.5 |  |
| 4 | 921.6 | 4.13 | 10.43 | 27,647 | 0 | 0.16 | 0.04 | 0.27 / 0.29 | 6.1 | postgres 0.87, kafka 0.43 | 18.4 |  |
| 16 | 1,248.4 | 10.62 | 45.05 | 37,453 | 0 | 0.23 | 0.07 | 0.30 / 0.36 | 8.4 | postgres 1.14, kafka 0.45 | 18.5 |  |
| 64 | 3,294.8 | 17.41 | 97.79 | 98,844 | 0 | 0.57 | 0.10 | 0.36 / 0.38 | 10.6 | postgres 1.46, kafka 0.47 | 20.6 |  |
| 256 | 6,888.4 | 36.35 | 61.95 | 206,653 | 0 | 0.93 | 0.16 | 0.38 / 0.45 | 14.5 | postgres 1.68, kafka 0.51 | 35.9 |  |
| 1,024 | 7,904.7 | 112.13 | 356.35 | 237,141 | 0 | 1.02 | 0.15 | 0.45 / 0.50 | 15.4 | postgres 1.75, kafka 0.47 | 42.5 |  |
| 4,096 | 6,673.9 | 337.92 | 5013.50 | 200,216 | 16,314 × http-429-wow.command.busy, 227 × http-504-wow.wait.timeout | 0.92 | 0.13 | 0.70 / 1.17 | 14.7 | – | 53.0 |  |

Load averages before: 40.08 22.86 15.89; after: 50.43 31.28 20.78.
