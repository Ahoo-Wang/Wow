# 1-S-postgres/e3-sweep: E3 (uniform), 1 node(s) on postgres

Peak 8,837.8/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,436.3/s at 256 clients, p99 69.1 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,222.6/s answered, failed 69.4% (422,730 × 429 wow.command.busy, 488 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 521.2 | 1.82 | 3.97 | 15,636 | 0 | 0.12 | 0.02 | 0.15 / 0.33 | 2.7 | postgres 0.37, kafka 0.28 | 12.5 |  |
| 4 | 814.2 | 3.65 | 17.28 | 24,426 | 0 | 0.10 | 0.03 | 0.91 / 2.59 | 3.0 | postgres 0.56, kafka 0.32 | 8.8 |  |
| 16 | 1,798.3 | 6.91 | 22.78 | 53,948 | 0 | 0.24 | 0.03 | 0.24 / 0.46 | 2.8 | postgres 0.63, kafka 0.32 | 7.6 |  |
| 64 | 4,884.8 | 11.58 | 30.59 | 146,545 | 0 | 0.55 | 0.09 | 0.11 / 0.18 | 6.0 | postgres 1.18, kafka 0.40 | 8.6 |  |
| 256 | 8,436.3 | 26.88 | 69.12 | 253,090 | 0 | 0.82 | 0.12 | 0.12 / 0.14 | 7.2 | postgres 1.45, kafka 0.36 | 7.9 |  |
| 1,024 | 8,837.8 | 85.50 | 757.76 | 265,135 | 0 | 0.68 | 0.04 | 0.11 / 0.14 | 3.8 | postgres 1.45, kafka 0.37 | 11.4 |  |
| 4,096 | 6,222.6 | 288.77 | 7503.87 | 186,677 | 422,730 × http-429-wow.command.busy, 488 × http-504-wow.wait.timeout | 1.56 | 0.12 | 0.13 / 0.17 | 8.2 | – | 9.3 |  |

Load averages before: 14.46 10.97 7.34; after: 9.82 9.23 7.45.
