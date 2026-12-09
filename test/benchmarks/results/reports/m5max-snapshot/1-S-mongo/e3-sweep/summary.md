# 1-S-mongo/e3-sweep: E3 (uniform), 1 node(s) on mongo

Peak 5,482.5/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 5,482.5/s at 256 clients, p99 81.9 ms.
Failed more than 1% (not a peak): 4,096 clients: 3,903.5/s answered, failed 71.9% (297,196 × 429 wow.command.busy, 2,778 × 504 wow.wait.timeout).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 207.8 | 4.29 | 9.54 | 6,233 | 0 | 0.13 | 0.06 | 0.10 / 0.17 | 4.0 | mongo 2.18, kafka 0.24 | 24.6 |  |
| 4 | 610.4 | 6.17 | 13.57 | 18,312 | 0 | 0.11 | 0.03 | 0.06 / 0.08 | 2.4 | mongo 0.78, kafka 0.25 | 10.6 |  |
| 16 | 1,444.0 | 10.11 | 23.55 | 43,319 | 0 | 0.19 | 0.04 | 0.12 / 0.15 | 3.6 | mongo 1.11, kafka 0.26 | 9.2 |  |
| 64 | 3,060.5 | 18.94 | 91.65 | 91,814 | 0 | 0.33 | 0.05 | 0.23 / 0.41 | 5.1 | mongo 2.19, kafka 0.33 | 12.2 |  |
| 256 | 5,482.5 | 45.05 | 81.92 | 164,476 | 0 | 0.54 | 0.11 | 0.20 / 0.37 | 8.3 | mongo 4.53, kafka 0.33 | 11.8 |  |
| 1,024 | 4,480.8 | 212.99 | 518.14 | 134,423 | 0 | 0.28 | 0.04 | 0.09 / 0.11 | 10.7 | mongo 6.73, kafka 0.33 | 13.4 |  |
| 4,096 | 3,903.5 | 577.53 | 6717.44 | 117,105 | 297,196 × http-429-wow.command.busy, 2,778 × http-504-wow.wait.timeout | 0.96 | 0.03 | 0.12 / 0.13 | 10.9 | – | 17.7 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 452.6 | 0.83 | 828.7 | 0.44 | 3,010 | – | 0.00 | 0.00 | 0.00 | 1.0 / 5 |
| 4 | 836.3 | 0.61 | 1,921.1 | 0.15 | 1,607 | – | 0.00 | 0.00 | 0.00 | 0.2 / 3 |
| 16 | 700.2 | 0.98 | 1,458.7 | 0.57 | 2,174 | – | 0.00 | 0.00 | 0.00 | 0.6 / 2 |
| 64 | 533.0 | 1.23 | 944.2 | 0.98 | 3,408 | – | 0.00 | 0.00 | 0.00 | 0.7 / 4 |
| 256 | 369.9 | 1.27 | 449.2 | 1.02 | 9,792 | – | 0.00 | 0.00 | 0.00 | 3.1 / 6 |
| 1,024 | 146.5 | 1.68 | 162.9 | 1.73 | 32,262 | – | 0.00 | 0.00 | 0.00 | 4.4 / 6 |
| 4,096 | 104.2 | 2.98 | 119.0 | 3.79 | 42,543 | – | 0.00 | 0.00 | 0.00 | 4.3 / 6 |

Load averages before: 24.99 16.30 11.80; after: 16.70 14.11 11.85.
