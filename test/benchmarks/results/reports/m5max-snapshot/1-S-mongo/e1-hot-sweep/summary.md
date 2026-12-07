# 1-S-mongo/e1-hot-sweep: E1 (hot), 1 node(s) on mongo

Peak 9,204.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,317.0/s at 256 clients, p99 119.3 ms.
Failed more than 1% (not a peak): 4,096 clients: 10,412.8/s answered, failed 51.0% (324,537 × 429 wow.command.busy, 160 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 362.3 | 2.32 | 6.05 | 10,870 | 0 | 0.14 | 0.02 | 1.79 / 2.00 | 2.9 | mongo 0.39, kafka 0.27 | 14.9 |  |
| 4 | 883.4 | 3.69 | 11.97 | 26,503 | 0 | 0.15 | 0.04 | 1.62 / 1.80 | 4.1 | mongo 0.60, kafka 0.28 | 6.2 |  |
| 16 | 3,308.3 | 4.38 | 12.10 | 99,249 | 0 | 0.38 | 0.07 | 1.64 / 1.68 | 5.0 | mongo 1.01, kafka 0.30 | 7.8 |  |
| 64 | 7,189.9 | 7.84 | 23.68 | 215,697 | 0 | 0.67 | 0.09 | 1.72 / 1.90 | 6.2 | mongo 1.52, kafka 0.35 | 10.1 |  |
| 256 | 8,317.0 | 33.79 | 119.30 | 249,511 | 0 | 0.76 | 0.11 | 1.81 / 2.21 | 8.2 | mongo 1.99, kafka 0.39 | 10.9 |  |
| 1,024 | 9,204.7 | 166.91 | 337.92 | 276,140 | 0 | 0.85 | 0.17 | 1.59 / 1.75 | 9.5 | mongo 2.11, kafka 0.37 | 12.5 |  |
| 4,096 | 10,412.8 | 274.43 | 6225.92 | 312,383 | 324,537 × http-429-wow.command.busy, 160 × http-504-wow.wait.timeout | 1.37 | 0.17 | 1.65 / 1.75 | 14.9 | – | 19.1 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 99.9 | 0.81 | 135.5 | 0.28 | 2,049 | – | 0.00 | 0.00 | 0.00 | 0.0 / 1 |
| 4 | 609.8 | 1.19 | 1,296.5 | 1.09 | 2,476 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 16 | 752.7 | 0.65 | 1,729.4 | 0.16 | 1,787 | – | 0.00 | 0.00 | 0.00 | 0.2 / 2 |
| 64 | 612.9 | 0.96 | 1,283.9 | 0.53 | 2,454 | – | 0.00 | 0.00 | 0.00 | 0.5 / 4 |
| 256 | 553.7 | 1.13 | 1,085.0 | 0.77 | 2,925 | – | 0.00 | 0.00 | 0.00 | 0.9 / 3 |
| 1,024 | 590.9 | 0.98 | 1,145.2 | 0.52 | 2,729 | – | 0.00 | 0.00 | 0.00 | 0.8 / 6 |
| 4,096 | 88.1 | 5.05 | 104.5 | 6.57 | 45,683 | – | 0.00 | 0.00 | 0.00 | 3.9 / 6 |

Load averages before: 17.12 14.80 13.81; after: 18.13 12.28 12.25.
