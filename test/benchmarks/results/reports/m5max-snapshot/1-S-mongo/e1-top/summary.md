# 1-S-mongo/e1-top: E1 (uniform), 1 node(s) on mongo

Peak 23,864.8/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): 8,192 clients: 18,491.9/s answered, failed 5.9% (35,073 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 23,864.8 | 158.72 | 598.01 | 715,944 | 0 | 1.81 | 0.24 | 0.62 / 0.67 | 12.2 | mongo 4.78, kafka 0.45 | 23.4 |  |
| 8,192 | 18,491.9 | 436.22 | 618.50 | 554,757 | 35,073 × http-429-wow.command.busy | 1.96 | 0.16 | 0.43 / 0.63 | 10.8 | – | 21.5 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4,096 | 177.3 | 2.59 | 234.0 | 0.01 | 19,314 | – | 0.00 | 0.00 | 0.00 | 2.6 / 7 |
| 8,192 | 288.9 | 1.49 | 381.4 | 0.01 | 9,544 | – | 0.00 | 0.00 | 0.00 | 2.2 / 5 |

Load averages before: 20.11 13.11 10.78; after: 17.90 14.51 11.56.
