# 3-N-mongo/e1-sweep: E1 (uniform), 3 node(s) on mongo

Peak 13,204.0/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 11,569.6/s at 256 clients, p99 42.2 ms.
Failed more than 1% (not a peak): 4,096 clients: 13,215.4/s answered, failed 10.1% (44,381 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 331.8 | 2.77 | 6.62 | 9,953 | 0 | 0.12 | 0.03 | 1.77 / 2.10 | 3.7 | mongo 0.45, kafka 0.28 | 4.5 |  |
| 4 | 1,091.2 | 2.96 | 8.64 | 32,736 | 0 | 0.15 | 0.04 | 1.62 / 1.65 | 4.8 | mongo 0.96, kafka 0.34 | 5.7 |  |
| 16 | 2,904.1 | 4.70 | 13.31 | 87,122 | 0 | 0.41 | 0.11 | 1.64 / 1.67 | 9.5 | mongo 1.91, kafka 0.44 | 9.0 |  |
| 64 | 6,869.0 | 8.32 | 20.86 | 206,069 | 0 | 0.73 | 0.13 | 1.72 / 1.84 | 12.1 | mongo 3.13, kafka 0.48 | 13.2 |  |
| 256 | 11,569.6 | 21.50 | 42.24 | 347,087 | 0 | 0.96 | 0.17 | 1.83 / 1.90 | 14.6 | mongo 4.76, kafka 0.49 | 31.0 |  |
| 1,024 | 13,204.0 | 56.58 | 205.82 | 396,121 | 0 | 0.96 | 0.17 | 1.65 / 1.78 | 15.3 | mongo 6.20, kafka 0.44 | 36.5 |  |
| 4,096 | 13,215.4 | 153.60 | 999.42 | 396,462 | 44,381 × http-429-wow.command.busy | 1.11 | 0.19 | 1.76 / 1.86 | 15.6 | – | 33.4 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 461.6 | 0.73 | 624.9 | 0.14 | 1,971 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 668.4 | 0.99 | 2,269.4 | 0.74 | 2,223 | – | 0.00 | 0.00 | 0.00 | 0.2 / 3 |
| 16 | 664.1 | 1.23 | 3,489.3 | 1.02 | 2,512 | – | 0.00 | 0.00 | 0.00 | 1.1 / 6 |
| 64 | 560.1 | 1.56 | 2,782.2 | 1.26 | 3,339 | – | 0.00 | 0.00 | 0.00 | 2.5 / 7 |
| 256 | 325.2 | 2.76 | 1,219.4 | 2.76 | 8,574 | – | 0.00 | 0.00 | 0.00 | 4.7 / 11 |
| 1,024 | 211.8 | 4.16 | 528.7 | 4.64 | 30,441 | – | 0.00 | 0.00 | 0.00 | 11.8 / 17 |
| 4,096 | 182.4 | 4.59 | 432.9 | 5.36 | 37,440 | – | 0.00 | 0.00 | 0.00 | 12.5 / 18 |

Load averages before: 3.52 10.09 18.31; after: 33.25 20.27 20.09.
