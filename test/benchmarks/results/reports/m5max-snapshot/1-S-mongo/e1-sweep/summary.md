# 1-S-mongo/e1-sweep: E1 (uniform), 1 node(s) on mongo

Peak 14,022.2/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,022.2/s at 256 clients, p99 34.6 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 400.6 | 2.16 | 5.92 | 12,018 | 0 | 0.14 | 0.02 | 1.78 / 1.81 | 3.3 | mongo 0.36, kafka 0.28 | 11.9 |  |
| 4 | 1,252.8 | 2.51 | 8.16 | 37,583 | 0 | 0.18 | 0.05 | 1.70 / 1.79 | 3.6 | mongo 0.64, kafka 0.30 | 8.6 |  |
| 16 | 3,428.3 | 4.08 | 11.65 | 102,848 | 0 | 0.37 | 0.07 | 1.68 / 1.90 | 5.5 | mongo 0.91, kafka 0.30 | 10.3 |  |
| 64 | 7,375.6 | 7.71 | 21.50 | 221,268 | 0 | 0.66 | 0.09 | 1.61 / 1.69 | 6.2 | mongo 1.52, kafka 0.34 | 9.4 |  |
| 256 | 14,022.2 | 17.66 | 34.56 | 420,667 | 0 | 1.19 | 0.16 | 1.66 / 1.71 | 9.6 | mongo 3.21, kafka 0.40 | 11.2 |  |
| 1,024 | 10,454.2 | 85.50 | 337.92 | 313,626 | 0 | 0.70 | 0.12 | 1.66 / 1.70 | 13.3 | mongo 6.71, kafka 0.36 | 14.9 |  |
| 4,096 | 11,645.5 | 337.92 | 671.74 | 349,365 | 0 | 0.74 | 0.10 | 1.95 / 2.61 | 14.1 | – | 23.6 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 548.3 | 0.65 | 736.4 | 0.15 | 1,864 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 811.7 | 0.69 | 1,852.1 | 0.30 | 1,763 | – | 0.00 | 0.00 | 0.00 | 0.2 / 2 |
| 16 | 726.0 | 0.75 | 1,614.9 | 0.28 | 1,949 | – | 0.00 | 0.00 | 0.00 | 0.4 / 3 |
| 64 | 548.3 | 1.13 | 1,069.9 | 0.77 | 2,933 | – | 0.00 | 0.00 | 0.00 | 0.9 / 3 |
| 256 | 443.3 | 1.24 | 619.8 | 0.81 | 5,519 | – | 0.00 | 0.00 | 0.00 | 2.3 / 5 |
| 1,024 | 152.4 | 2.17 | 174.8 | 1.86 | 28,916 | – | 0.00 | 0.00 | 0.00 | 4.1 / 6 |

Load averages before: 13.40 12.22 11.27; after: 22.05 14.19 12.05.
