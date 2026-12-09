# 1-S-mongo/e1-zipf-sweep: E1 (zipf), 1 node(s) on mongo

Peak 14,921.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,243.3/s at 256 clients, p99 42.5 ms.
Failed more than 1% (not a peak): 4,096 clients: 17,494.9/s answered, failed 14.9% (91,534 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 412.2 | 2.21 | 5.09 | 12,367 | 0 | 0.14 | 0.03 | 0.18 / 0.29 | 1.3 | mongo 0.36, kafka 0.23 | 14.1 |  |
| 4 | 1,221.2 | 2.62 | 8.45 | 36,637 | 0 | 0.19 | 0.04 | 0.09 / 0.11 | 2.7 | mongo 0.56, kafka 0.24 | 8.9 |  |
| 16 | 2,821.4 | 4.67 | 14.85 | 84,642 | 0 | 0.31 | 0.06 | 0.14 / 0.27 | 3.2 | mongo 0.71, kafka 0.26 | 8.7 |  |
| 64 | 8,033.8 | 7.07 | 18.82 | 241,013 | 0 | 0.64 | 0.09 | 0.08 / 0.12 | 4.6 | mongo 1.38, kafka 0.30 | 9.2 |  |
| 256 | 14,243.3 | 16.13 | 42.49 | 427,298 | 0 | 1.24 | 0.16 | 0.11 / 0.17 | 8.2 | mongo 2.49, kafka 0.36 | 9.9 |  |
| 1,024 | 14,921.7 | 19.97 | 428.03 | 447,652 | 0 | 1.31 | 0.17 | 0.09 / 0.16 | 8.2 | mongo 2.93, kafka 0.35 | 13.5 |  |
| 4,096 | 17,494.9 | 62.72 | 1835.01 | 524,847 | 91,534 × http-429-wow.command.busy | 1.49 | 0.23 | 0.12 / 0.18 | 12.4 | – | 18.8 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 572.9 | 0.69 | 760.8 | 0.23 | 1,817 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 799.2 | 0.80 | 1,805.9 | 0.51 | 1,862 | – | 0.00 | 0.00 | 0.00 | 0.3 / 3 |
| 16 | 625.5 | 1.20 | 1,366.5 | 1.09 | 2,528 | – | 0.00 | 0.00 | 0.00 | 0.2 / 3 |
| 64 | 636.8 | 1.02 | 1,293.7 | 0.65 | 2,517 | – | 0.00 | 0.00 | 0.00 | 0.8 / 3 |
| 256 | 523.1 | 1.18 | 867.2 | 0.80 | 3,813 | – | 0.00 | 0.00 | 0.00 | 1.5 / 4 |
| 1,024 | 464.5 | 1.30 | 744.9 | 1.02 | 4,351 | – | 0.00 | 0.00 | 0.00 | 1.4 / 4 |
| 4,096 | 231.2 | 1.96 | 272.4 | 1.91 | 16,203 | – | 0.00 | 0.00 | 0.00 | 3.3 / 7 |

Load averages before: 16.70 14.11 11.85; after: 20.46 13.73 11.92.
