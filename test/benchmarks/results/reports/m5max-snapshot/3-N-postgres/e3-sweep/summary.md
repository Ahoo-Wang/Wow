# 3-N-postgres/e3-sweep: E3 (uniform), 3 node(s) on postgres

Peak 8,116.2/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 7,111.7/s at 256 clients, p99 61.2 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,999.9/s answered, failed 7.1% (14,812 × 429 wow.command.busy, 1,177 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 302.3 | 2.48 | 8.03 | 9,070 | 0 | 0.15 | 0.07 | 0.55 / 1.01 | 2.1 | postgres 0.32, kafka 0.29 | 42.5 |  |
| 4 | 590.3 | 4.96 | 16.77 | 17,708 | 0 | 0.11 | 0.03 | 0.12 / 0.15 | 3.9 | postgres 0.69, kafka 0.39 | 25.8 |  |
| 16 | 1,215.5 | 10.81 | 169.98 | 36,466 | 0 | 0.22 | 0.08 | 0.14 / 0.19 | 9.8 | postgres 1.02, kafka 0.43 | 20.9 |  |
| 64 | 3,593.5 | 16.51 | 36.35 | 107,805 | 0 | 0.61 | 0.11 | 0.12 / 0.15 | 12.5 | postgres 1.56, kafka 0.49 | 23.1 |  |
| 256 | 7,111.7 | 35.33 | 61.18 | 213,350 | 0 | 0.93 | 0.14 | 0.12 / 0.15 | 14.6 | postgres 1.73, kafka 0.49 | 35.6 |  |
| 1,024 | 8,116.2 | 105.47 | 374.78 | 243,485 | 0 | 1.00 | 0.15 | 0.12 / 0.14 | 15.2 | postgres 1.74, kafka 0.46 | 38.5 |  |
| 4,096 | 6,999.9 | 321.54 | 6225.92 | 209,997 | 14,812 × http-429-wow.command.busy, 1,177 × http-504-wow.wait.timeout | 0.93 | 0.10 | 0.11 / 0.12 | 11.7 | – | 46.7 |  |

Load averages before: 49.41 25.00 15.96; after: 42.81 29.98 20.04.
