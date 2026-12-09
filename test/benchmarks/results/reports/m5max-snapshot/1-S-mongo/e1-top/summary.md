# 1-S-mongo/e1-top: E1 (uniform), 1 node(s) on mongo

Peak 12,474.7/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): 8,192 clients: 9,494.6/s answered, failed 68.2% (610,271 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 12,474.7 | 319.49 | 630.78 | 374,242 | 0 | 0.80 | 0.13 | 0.14 / 0.24 | 12.5 | mongo 6.58, kafka 0.31 | 19.8 |  |
| 8,192 | 9,494.6 | 528.38 | 2072.57 | 284,838 | 610,271 × http-429-wow.command.busy | 2.30 | 0.25 | 0.07 / 0.08 | 15.2 | – | 25.9 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4,096 | 83.5 | 2.46 | 94.5 | 2.63 | 45,445 | – | 0.00 | 0.00 | 0.00 | 3.3 / 7 |
| 8,192 | 75.9 | 3.77 | 85.5 | 4.25 | 49,464 | – | 0.00 | 0.00 | 0.00 | 3.6 / 6 |

Load averages before: 22.41 13.75 10.50; after: 25.94 16.33 11.79.
