# 1-S-mongo/e1-sweep: E1 (uniform), 1 node(s) on mongo

Peak ≥ 23,903.0/s at 4,096 clients (its last step: a lower bound).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 22,187.6/s at 1,024 clients, p99 86.5 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 376.0 | 2.62 | 5.21 | 11,280 | 0 | 0.09 | 0.01 | 0.54 / 0.59 | 1.5 | mongo 0.34, kafka 0.27 | 14.9 |  |
| 4 | 1,490.5 | 2.22 | 6.78 | 44,715 | 0 | 0.18 | 0.05 | 0.53 / 0.59 | 2.7 | mongo 0.67, kafka 0.29 | 10.3 |  |
| 16 | 3,954.3 | 3.58 | 9.47 | 118,630 | 0 | 0.40 | 0.08 | 0.45 / 0.59 | 4.6 | mongo 0.98, kafka 0.34 | 7.9 |  |
| 64 | 8,590.6 | 6.88 | 15.81 | 257,719 | 0 | 0.77 | 0.11 | 0.55 / 0.69 | 6.4 | mongo 1.58, kafka 0.35 | 10.2 |  |
| 256 | 15,288.4 | 16.19 | 30.98 | 458,652 | 0 | 1.38 | 0.18 | 0.55 / 0.61 | 9.2 | mongo 2.87, kafka 0.38 | 11.5 |  |
| 1,024 | 22,187.6 | 44.80 | 86.53 | 665,628 | 0 | 1.74 | 0.25 | 0.59 / 0.62 | 11.4 | mongo 4.90, kafka 0.42 | 11.6 |  |
| 4,096 | 23,903.0 | 161.79 | 380.93 | 717,090 | 0 | 1.77 | 0.22 | 0.46 / 0.64 | 12.2 | – | 14.0 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 494.1 | 0.75 | 707.5 | 0.00 | 2,136 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 911.3 | 0.59 | 2,024.8 | 0.00 | 1,614 | – | 0.00 | 0.00 | 0.00 | 0.2 / 1 |
| 16 | 834.9 | 0.63 | 1,793.8 | 0.00 | 1,763 | – | 0.00 | 0.00 | 0.00 | 0.3 / 2 |
| 64 | 669.9 | 0.88 | 1,290.3 | 0.00 | 2,464 | – | 0.00 | 0.00 | 0.00 | 0.6 / 2 |
| 256 | 497.3 | 1.18 | 789.6 | 0.00 | 4,021 | – | 0.00 | 0.00 | 0.00 | 1.1 / 4 |
| 1,024 | 293.6 | 1.64 | 379.9 | 0.01 | 11,126 | – | 0.00 | 0.00 | 0.00 | 2.7 / 5 |
| 4,096 | 179.7 | 2.52 | 239.9 | 0.01 | 19,777 | – | 0.00 | 0.00 | 0.00 | 3.0 / 6 |

Load averages before: 18.71 13.29 10.39; after: 20.11 13.11 10.78.
