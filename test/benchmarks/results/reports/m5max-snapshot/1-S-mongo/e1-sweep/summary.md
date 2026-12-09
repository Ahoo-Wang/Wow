# 1-S-mongo/e1-sweep: E1 (uniform), 1 node(s) on mongo

Peak 14,709.1/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,709.1/s at 256 clients, p99 31.5 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 465.0 | 1.72 | 4.93 | 13,950 | 0 | 0.16 | 0.05 | 0.14 / 0.15 | 1.5 | mongo 0.36, kafka 0.24 | 10.6 |  |
| 4 | 1,395.3 | 2.24 | 7.42 | 41,859 | 0 | 0.22 | 0.05 | 0.14 / 0.18 | 2.3 | mongo 0.58, kafka 0.26 | 7.5 |  |
| 16 | 3,796.9 | 3.66 | 9.98 | 113,907 | 0 | 0.36 | 0.08 | 0.09 / 0.14 | 3.6 | mongo 0.81, kafka 0.27 | 10.2 |  |
| 64 | 7,739.3 | 7.07 | 18.56 | 232,180 | 0 | 0.58 | 0.08 | 0.10 / 0.17 | 3.9 | mongo 1.41, kafka 0.28 | 9.4 |  |
| 256 | 14,709.1 | 16.77 | 31.49 | 441,272 | 0 | 1.30 | 0.16 | 0.07 / 0.09 | 8.6 | mongo 3.39, kafka 0.36 | 8.8 |  |
| 1,024 | 11,084.3 | 81.92 | 329.73 | 332,530 | 0 | 0.75 | 0.12 | 0.08 / 0.14 | 12.7 | mongo 6.79, kafka 0.32 | 16.1 |  |
| 4,096 | 12,488.0 | 317.44 | 634.88 | 374,640 | 0 | 0.78 | 0.12 | 0.10 / 0.18 | 13.6 | – | 21.4 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 664.8 | 0.60 | 850.1 | 0.16 | 1,598 | – | 0.00 | 0.00 | 0.00 | 0.0 / 1 |
| 4 | 900.4 | 0.57 | 2,074.7 | 0.15 | 1,539 | – | 0.00 | 0.00 | 0.00 | 0.3 / 2 |
| 16 | 797.3 | 0.74 | 1,781.3 | 0.28 | 1,807 | – | 0.00 | 0.00 | 0.00 | 0.3 / 2 |
| 64 | 596.8 | 1.11 | 1,182.0 | 0.77 | 2,738 | – | 0.00 | 0.00 | 0.00 | 0.8 / 4 |
| 256 | 463.4 | 1.17 | 625.9 | 0.73 | 5,579 | – | 0.00 | 0.00 | 0.00 | 2.1 / 6 |
| 1,024 | 156.8 | 1.93 | 179.6 | 2.25 | 28,781 | – | 0.00 | 0.00 | 0.00 | 4.3 / 7 |
| 4,096 | 92.9 | 2.69 | 104.9 | 2.83 | 45,182 | – | 0.00 | 0.00 | 0.00 | 4.0 / 6 |

Load averages before: 12.96 11.71 9.31; after: 22.41 13.75 10.50.
