# 1-S-mongo/e1-top: E1 (uniform), 1 node(s) on mongo

Peak 11,400.1/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): 8,192 clients: 9,021.3/s answered, failed 65.6% (515,370 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 11,400.1 | 348.16 | 684.03 | 342,003 | 0 | 0.74 | 0.09 | 1.62 / 1.69 | 12.2 | mongo 6.29, kafka 0.34 | 25.2 |  |
| 8,192 | 9,021.3 | 573.44 | 1130.49 | 270,640 | 515,370 × http-429-wow.command.busy | 1.99 | 0.23 | 1.69 / 1.73 | 15.5 | – | 31.3 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4,096 | 80.4 | 3.22 | 92.5 | 3.77 | 46,338 | – | 0.00 | 0.00 | 0.00 | 3.5 / 7 |
| 8,192 | 70.3 | 4.79 | 81.7 | 5.64 | 49,779 | – | 0.00 | 0.00 | 0.00 | 3.2 / 7 |

Load averages before: 22.05 14.19 12.05; after: 33.71 19.64 14.35.
