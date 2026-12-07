# 1-S-mongo/e3-sweep: E3 (uniform), 1 node(s) on mongo

Peak 5,263.7/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 5,263.7/s at 256 clients, p99 91.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 3,585.9/s answered, failed 79.2% (408,247 × 429 wow.command.busy, 2,493 × 504 wow.wait.timeout).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 173.2 | 4.99 | 14.97 | 5,195 | 0 | 0.11 | 0.01 | 1.76 / 1.95 | 4.3 | mongo 1.68, kafka 0.26 | 30.2 |  |
| 4 | 518.4 | 6.94 | 16.77 | 15,551 | 0 | 0.11 | 0.02 | 1.66 / 1.86 | 3.7 | mongo 0.74, kafka 0.26 | 16.2 |  |
| 16 | 1,508.8 | 9.98 | 21.89 | 45,264 | 0 | 0.22 | 0.04 | 1.62 / 1.78 | 5.1 | mongo 1.32, kafka 0.32 | 11.2 |  |
| 64 | 3,152.7 | 19.45 | 39.17 | 94,582 | 0 | 0.37 | 0.06 | 1.63 / 1.67 | 6.4 | mongo 2.46, kafka 0.34 | 11.4 |  |
| 256 | 5,263.7 | 47.10 | 91.65 | 157,910 | 0 | 0.51 | 0.07 | 1.63 / 1.66 | 10.4 | mongo 4.56, kafka 0.40 | 12.4 |  |
| 1,024 | 4,399.0 | 212.99 | 501.76 | 131,969 | 0 | 0.28 | 0.14 | 1.64 / 1.71 | 12.4 | mongo 6.10, kafka 0.34 | 16.2 |  |
| 4,096 | 3,585.9 | 643.07 | 6225.92 | 107,576 | 408,247 × http-429-wow.command.busy, 2,493 × http-504-wow.wait.timeout | 1.20 | 0.32 | 1.67 / 1.79 | 15.1 | – | 23.3 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 408.7 | 0.97 | 746.9 | 0.61 | 3,287 | – | 0.00 | 0.00 | 0.00 | 0.9 / 5 |
| 4 | 692.2 | 0.93 | 1,566.0 | 0.64 | 2,101 | – | 0.00 | 0.00 | 0.00 | 0.5 / 3 |
| 16 | 716.9 | 0.80 | 1,505.4 | 0.30 | 2,044 | – | 0.00 | 0.00 | 0.00 | 0.5 / 2 |
| 64 | 532.4 | 1.06 | 939.6 | 0.62 | 3,272 | – | 0.00 | 0.00 | 0.00 | 1.1 / 4 |
| 256 | 353.3 | 1.30 | 431.6 | 0.98 | 10,169 | – | 0.00 | 0.00 | 0.00 | 2.8 / 5 |
| 1,024 | 146.2 | 1.76 | 164.2 | 1.63 | 31,238 | – | 0.00 | 0.00 | 0.00 | 4.3 / 7 |
| 4,096 | 92.5 | 3.60 | 109.2 | 4.82 | 41,071 | – | 0.00 | 0.00 | 0.00 | 3.7 / 6 |

Load averages before: 33.71 19.64 14.35; after: 20.01 16.68 14.20.
