# 3-N-mongo/e3-sweep: E3 (uniform), 3 node(s) on mongo

Peak 5,338.3/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 4,686.3/s at 256 clients, p99 93.2 ms.
Failed more than 1% (not a peak): 4,096 clients: 4,315.2/s answered, failed 5.1% (4,469 × 429 wow.command.busy, 2,441 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 180.5 | 5.44 | 9.86 | 5,414 | 0 | 0.09 | 0.03 | 0.55 / 0.72 | 2.8 | mongo 0.54, kafka 0.30 | 29.2 |  |
| 4 | 605.2 | 6.08 | 13.05 | 18,156 | 0 | 0.11 | 0.03 | 0.52 / 0.57 | 4.9 | mongo 1.27, kafka 0.37 | 17.8 |  |
| 16 | 1,386.3 | 10.94 | 21.89 | 41,590 | 0 | 0.24 | 0.07 | 0.49 / 0.71 | 9.6 | mongo 2.20, kafka 0.46 | 15.4 |  |
| 64 | 2,667.9 | 22.91 | 45.31 | 80,038 | 0 | 0.43 | 0.10 | 0.56 / 0.65 | 11.7 | mongo 3.40, kafka 0.54 | 21.1 |  |
| 256 | 4,686.3 | 53.50 | 93.18 | 140,590 | 0 | 0.60 | 0.13 | 0.67 / 0.71 | 14.1 | mongo 5.08, kafka 0.57 | 25.5 |  |
| 1,024 | 5,338.3 | 164.86 | 512.00 | 160,150 | 0 | 0.69 | 0.11 | 0.68 / 0.74 | 14.4 | mongo 5.30, kafka 0.53 | 30.5 |  |
| 4,096 | 4,315.2 | 407.55 | 7897.09 | 129,455 | 4,469 × http-429-wow.command.busy, 2,441 × http-504-wow.wait.timeout | 0.57 | 0.09 | 0.43 / 0.74 | 11.7 | – | 38.8 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 564.6 | 0.65 | 1,039.0 | 0.00 | 1,896 | – | 0.00 | 0.00 | 0.00 | 0.2 / 3 |
| 4 | 773.5 | 0.84 | 3,008.1 | 0.00 | 2,074 | – | 0.00 | 0.00 | 0.00 | 0.4 / 2 |
| 16 | 780.1 | 0.94 | 3,777.6 | 0.00 | 2,264 | – | 0.00 | 0.00 | 0.00 | 0.8 / 8 |
| 64 | 550.1 | 1.50 | 2,375.3 | 0.00 | 3,766 | – | 0.00 | 0.00 | 0.00 | 1.5 / 5 |
| 256 | 323.9 | 2.61 | 1,241.9 | 0.01 | 7,379 | – | 0.00 | 0.00 | 0.00 | 2.6 / 6 |
| 1,024 | 247.0 | 3.11 | 880.1 | 0.02 | 10,525 | – | 0.00 | 0.00 | 0.00 | 3.3 / 9 |
| 4,096 | 220.2 | 2.86 | 682.1 | 0.02 | 12,277 | – | 0.00 | 0.00 | 0.00 | 4.0 / 9 |

Load averages before: 36.34 27.52 23.29; after: 28.70 25.51 23.08.
