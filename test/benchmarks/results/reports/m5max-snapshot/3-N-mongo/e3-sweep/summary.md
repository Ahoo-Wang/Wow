# 3-N-mongo/e3-sweep: E3 (uniform), 3 node(s) on mongo

Peak 4,415.9/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 4,415.9/s at 256 clients, p99 154.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 3,913.7/s answered, failed 5.6% (5,629 × 429 wow.command.busy, 1,298 × 504 wow.wait.timeout).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 174.0 | 5.54 | 10.24 | 5,220 | 0 | 0.10 | 0.06 | 0.14 / 0.18 | 2.0 | mongo 0.59, kafka 0.27 | 35.2 |  |
| 4 | 525.6 | 6.53 | 16.25 | 15,768 | 0 | 0.09 | 0.04 | 0.12 / 0.24 | 6.3 | mongo 1.28, kafka 0.36 | 21.2 |  |
| 16 | 1,308.2 | 10.56 | 26.62 | 39,245 | 0 | 0.21 | 0.06 | 0.14 / 0.21 | 7.5 | mongo 2.40, kafka 0.42 | 18.0 |  |
| 64 | 2,961.9 | 20.73 | 41.98 | 88,856 | 0 | 0.47 | 0.09 | 0.15 / 0.18 | 11.9 | mongo 4.17, kafka 0.46 | 24.1 |  |
| 256 | 4,415.9 | 55.55 | 154.62 | 132,478 | 0 | 0.52 | 0.10 | 0.13 / 0.16 | 14.0 | mongo 6.31, kafka 0.43 | 37.3 |  |
| 1,024 | 4,243.4 | 198.66 | 704.51 | 127,302 | 0 | 0.48 | 0.09 | 0.16 / 0.30 | 14.8 | mongo 7.03, kafka 0.41 | 40.5 |  |
| 4,096 | 3,913.7 | 552.96 | 8355.84 | 117,410 | 5,629 × http-429-wow.command.busy, 1,298 × http-504-wow.wait.timeout | 0.47 | 0.07 | 0.15 / 0.18 | 13.9 | – | 40.1 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 565.0 | 0.72 | 935.7 | 0.23 | 1,970 | – | 0.00 | 0.00 | 0.00 | 0.2 / 2 |
| 4 | 745.0 | 0.99 | 3,078.4 | 0.75 | 2,144 | – | 0.00 | 0.00 | 0.00 | 0.5 / 3 |
| 16 | 694.6 | 1.21 | 3,652.5 | 0.98 | 2,519 | – | 0.00 | 0.00 | 0.00 | 1.1 / 7 |
| 64 | 557.9 | 1.54 | 2,385.6 | 1.31 | 3,937 | – | 0.00 | 0.00 | 0.00 | 3.1 / 7 |
| 256 | 334.6 | 2.49 | 762.6 | 2.54 | 19,539 | – | 0.00 | 0.00 | 0.00 | 10.4 / 15 |
| 1,024 | 290.1 | 2.68 | 555.5 | 2.76 | 27,747 | – | 0.00 | 0.00 | 0.00 | 11.7 / 16 |
| 4,096 | 236.8 | 2.90 | 450.3 | 3.16 | 30,974 | – | 0.00 | 0.00 | 0.00 | 11.1 / 18 |

Load averages before: 42.76 32.29 25.92; after: 34.88 30.61 26.43.
