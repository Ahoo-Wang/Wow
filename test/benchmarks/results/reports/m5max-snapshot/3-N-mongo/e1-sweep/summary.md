# 3-N-mongo/e1-sweep: E1 (uniform), 3 node(s) on mongo

Peak 16,356.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 16,356.4/s at 1,024 clients, p99 151.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 16,482.4/s answered, failed 8.6% (46,304 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 365.2 | 2.73 | 5.63 | 10,955 | 0 | 0.10 | 0.02 | 0.46 / 0.61 | 2.2 | mongo 0.39, kafka 0.28 | 24.1 |  |
| 4 | 1,186.1 | 2.70 | 7.68 | 35,582 | 0 | 0.16 | 0.04 | 0.46 / 0.58 | 3.9 | mongo 0.83, kafka 0.34 | 15.4 |  |
| 16 | 2,979.6 | 4.61 | 12.22 | 89,387 | 0 | 0.42 | 0.09 | 0.53 / 0.60 | 6.9 | mongo 1.56, kafka 0.43 | 13.2 |  |
| 64 | 7,012.2 | 8.16 | 18.82 | 210,367 | 0 | 0.79 | 0.13 | 0.51 / 0.69 | 10.8 | mongo 2.52, kafka 0.54 | 12.5 |  |
| 256 | 12,162.8 | 20.61 | 38.40 | 364,884 | 0 | 1.13 | 0.18 | 0.50 / 0.58 | 13.6 | mongo 4.14, kafka 0.57 | 24.1 |  |
| 1,024 | 16,356.4 | 47.62 | 151.55 | 490,693 | 0 | 1.37 | 0.20 | 0.62 / 0.63 | 14.2 | mongo 5.06, kafka 0.56 | 29.3 |  |
| 4,096 | 16,482.4 | 130.05 | 733.18 | 494,473 | 46,304 × http-429-wow.command.busy | 1.59 | 0.21 | 0.58 / 0.73 | 14.5 | – | 34.1 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 481.3 | 0.69 | 671.8 | 0.00 | 1,961 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 702.0 | 0.90 | 2,315.4 | 0.00 | 2,222 | – | 0.00 | 0.00 | 0.00 | 0.3 / 3 |
| 16 | 765.8 | 1.00 | 3,685.1 | 0.00 | 2,395 | – | 0.00 | 0.00 | 0.00 | 0.5 / 4 |
| 64 | 617.9 | 1.32 | 2,878.1 | 0.00 | 3,156 | – | 0.00 | 0.00 | 0.00 | 1.6 / 7 |
| 256 | 374.3 | 2.28 | 1,599.6 | 0.01 | 5,695 | – | 0.00 | 0.00 | 0.00 | 2.4 / 7 |
| 1,024 | 242.3 | 3.35 | 926.7 | 0.02 | 9,897 | – | 0.00 | 0.00 | 0.00 | 3.1 / 9 |

Load averages before: 30.31 31.22 23.56; after: 36.34 27.52 23.29.
