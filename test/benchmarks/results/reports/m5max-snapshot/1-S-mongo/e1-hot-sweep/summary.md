# 1-S-mongo/e1-hot-sweep: E1 (hot), 1 node(s) on mongo

Peak 10,337.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 9,727.9/s at 256 clients, p99 90.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 10,853.5/s answered, failed 52.0% (352,196 × 429 wow.command.busy, 320 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 399.0 | 2.19 | 5.38 | 11,971 | 0 | 0.14 | 0.01 | 0.21 / 0.37 | 1.6 | mongo 0.41, kafka 0.25 | 17.8 |  |
| 4 | 1,171.4 | 2.88 | 8.96 | 35,143 | 0 | 0.19 | 0.04 | 0.17 / 0.17 | 2.4 | mongo 0.67, kafka 0.24 | 3.7 |  |
| 16 | 3,166.7 | 4.45 | 12.99 | 95,002 | 0 | 0.35 | 0.07 | 0.23 / 0.24 | 3.3 | mongo 0.84, kafka 0.26 | 4.5 |  |
| 64 | 8,117.2 | 7.17 | 18.30 | 243,517 | 0 | 0.70 | 0.11 | 0.13 / 0.18 | 5.1 | mongo 1.52, kafka 0.31 | 6.9 |  |
| 256 | 9,727.9 | 29.44 | 90.62 | 291,838 | 0 | 0.86 | 0.11 | 0.11 / 0.13 | 6.6 | mongo 1.85, kafka 0.31 | 6.9 |  |
| 1,024 | 10,337.7 | 154.62 | 245.76 | 310,132 | 0 | 0.93 | 0.11 | 0.10 / 0.12 | 5.9 | mongo 2.24, kafka 0.33 | 7.5 |  |
| 4,096 | 10,853.5 | 268.29 | 6324.22 | 325,606 | 352,196 × http-429-wow.command.busy, 320 × http-504-wow.wait.timeout | 1.43 | 0.29 | 0.10 / 0.12 | 14.5 | – | 15.7 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 109.6 | 0.80 | 144.3 | 0.32 | 1,892 | – | 0.00 | 0.00 | 0.00 | 0.0 / 1 |
| 4 | 828.4 | 0.66 | 1,814.3 | 0.28 | 1,666 | – | 0.00 | 0.00 | 0.00 | 0.2 / 1 |
| 16 | 707.5 | 0.84 | 1,606.2 | 0.49 | 1,963 | – | 0.00 | 0.00 | 0.00 | 0.4 / 4 |
| 64 | 686.7 | 0.86 | 1,441.6 | 0.38 | 2,183 | – | 0.00 | 0.00 | 0.00 | 0.5 / 3 |
| 256 | 620.7 | 1.05 | 1,235.4 | 0.68 | 2,589 | – | 0.00 | 0.00 | 0.00 | 0.9 / 3 |
| 1,024 | 642.6 | 0.97 | 1,268.6 | 0.55 | 2,487 | – | 0.00 | 0.00 | 0.00 | 1.0 / 6 |
| 4,096 | 95.3 | 3.90 | 109.6 | 5.07 | 44,788 | – | 0.00 | 0.00 | 0.00 | 4.0 / 6 |

Load averages before: 20.46 13.73 11.92; after: 18.09 10.23 10.09.
