# 1-S-mongo/e1-zipf-sweep: E1 (zipf), 1 node(s) on mongo

Peak 14,312.2/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 13,636.3/s at 256 clients, p99 44.3 ms.
Failed more than 1% (not a peak): 4,096 clients: 17,106.0/s answered, failed 14.6% (87,450 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 353.3 | 2.46 | 6.08 | 10,600 | 0 | 0.09 | 0.02 | 0.57 / 0.59 | 1.8 | mongo 0.38, kafka 0.25 | 14.8 |  |
| 4 | 1,327.5 | 2.45 | 7.87 | 39,824 | 0 | 0.17 | 0.05 | 0.43 / 0.62 | 2.8 | mongo 0.71, kafka 0.28 | 9.4 |  |
| 16 | 2,368.2 | 5.31 | 19.07 | 71,046 | 0 | 0.26 | 0.06 | 0.47 / 0.58 | 4.2 | mongo 0.78, kafka 0.30 | 8.0 |  |
| 64 | 7,588.5 | 7.49 | 19.97 | 227,654 | 0 | 0.69 | 0.09 | 0.55 / 0.63 | 5.3 | mongo 1.47, kafka 0.33 | 11.0 |  |
| 256 | 13,636.3 | 16.89 | 44.29 | 409,088 | 0 | 1.23 | 0.13 | 0.61 / 0.64 | 7.7 | mongo 2.45, kafka 0.40 | 10.2 |  |
| 1,024 | 14,312.2 | 20.09 | 460.80 | 429,367 | 0 | 1.30 | 0.16 | 0.42 / 0.62 | 9.0 | mongo 2.98, kafka 0.39 | 11.1 |  |
| 4,096 | 17,106.0 | 64.51 | 1892.35 | 513,180 | 87,450 × http-429-wow.command.busy | 1.54 | 0.21 | 0.48 / 0.67 | 13.4 | – | 18.3 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 478.8 | 0.82 | 683.5 | 0.00 | 2,238 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 865.4 | 0.57 | 1,967.2 | 0.00 | 1,652 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 16 | 561.2 | 1.33 | 1,161.4 | 0.00 | 2,979 | – | 0.00 | 0.00 | 0.00 | 0.2 / 1 |
| 64 | 650.5 | 0.92 | 1,291.8 | 0.00 | 2,507 | – | 0.00 | 0.00 | 0.00 | 0.8 / 4 |
| 256 | 501.3 | 1.16 | 886.7 | 0.00 | 3,589 | – | 0.00 | 0.00 | 0.00 | 1.1 / 3 |
| 1,024 | 454.2 | 1.30 | 781.0 | 0.00 | 4,097 | – | 0.00 | 0.00 | 0.00 | 0.9 / 3 |
| 4,096 | 241.7 | 2.28 | 326.6 | 0.01 | 10,028 | – | 0.00 | 0.00 | 0.00 | 1.6 / 3 |

Load averages before: 16.42 13.95 11.90; after: 18.38 13.53 11.96.
