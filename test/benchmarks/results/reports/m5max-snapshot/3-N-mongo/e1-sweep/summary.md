# 3-N-mongo/e1-sweep: E1 (uniform), 3 node(s) on mongo

Peak 12,970.1/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 12,970.1/s at 256 clients, p99 36.4 ms.
Failed more than 1% (not a peak): 4,096 clients: 11,566.0/s answered, failed 12.0% (47,135 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 354.8 | 2.54 | 6.17 | 10,645 | 0 | 0.14 | 0.10 | 0.17 / 0.19 | 1.8 | mongo 0.38, kafka 0.25 | 23.8 |  |
| 4 | 1,473.7 | 2.25 | 6.33 | 44,212 | 0 | 0.19 | 0.05 | 0.10 / 0.12 | 3.6 | mongo 0.91, kafka 0.36 | 15.6 |  |
| 16 | 3,839.1 | 3.77 | 9.47 | 115,173 | 0 | 0.52 | 0.11 | 0.30 / 0.88 | 9.1 | mongo 1.99, kafka 0.43 | 11.9 |  |
| 64 | 7,602.6 | 7.46 | 17.92 | 228,077 | 0 | 0.82 | 0.14 | 0.12 / 0.14 | 11.6 | mongo 2.97, kafka 0.45 | 18.2 |  |
| 256 | 12,970.1 | 19.20 | 36.35 | 389,103 | 0 | 1.02 | 0.17 | 0.15 / 0.19 | 14.7 | mongo 5.65, kafka 0.45 | 28.6 |  |
| 1,024 | 11,883.6 | 55.04 | 387.07 | 356,508 | 0 | 0.84 | 0.16 | 0.10 / 0.11 | 15.0 | mongo 7.30, kafka 0.41 | 36.3 |  |
| 4,096 | 11,566.0 | 151.55 | 1327.10 | 346,980 | 47,135 × http-429-wow.command.busy | 0.95 | 0.15 | 0.12 / 0.13 | 15.1 | – | 44.0 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 530.5 | 0.77 | 698.5 | 0.23 | 1,813 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 814.5 | 0.68 | 2,818.1 | 0.26 | 1,737 | – | 0.00 | 0.00 | 0.00 | 0.5 / 4 |
| 16 | 811.4 | 0.96 | 4,209.1 | 0.56 | 2,006 | – | 0.00 | 0.00 | 0.00 | 1.4 / 6 |
| 64 | 618.8 | 1.41 | 3,041.2 | 1.11 | 3,091 | – | 0.00 | 0.00 | 0.00 | 2.0 / 6 |
| 256 | 387.0 | 2.27 | 1,149.2 | 2.13 | 9,772 | – | 0.00 | 0.00 | 0.00 | 6.8 / 12 |
| 1,024 | 250.0 | 3.15 | 524.8 | 3.35 | 29,349 | – | 0.00 | 0.00 | 0.00 | 12.0 / 17 |
| 4,096 | 212.8 | 3.56 | 399.5 | 3.97 | 40,376 | – | 0.00 | 0.00 | 0.00 | 12.6 / 16 |

Load averages before: 30.11 35.34 25.38; after: 42.76 32.29 25.92.
