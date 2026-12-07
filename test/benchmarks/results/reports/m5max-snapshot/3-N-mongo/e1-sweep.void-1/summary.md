# 3-N-mongo/e1-sweep.void-1: E1 (uniform), 3 node(s) on mongo

Peak 13,085.1/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 13,085.1/s at 1,024 clients, p99 196.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 13,031.7/s answered, failed 10.1% (43,742 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 340.0 | 2.72 | 6.43 | 10,201 | 0 | 0.12 | 0.04 | 1.69 / 1.86 | 3.0 | mongo 0.40, kafka 0.28 | 27.2 |  |
| 4 | 1,394.3 | 2.45 | 6.72 | 41,830 | 0 | 0.19 | 0.05 | 1.55 / 1.59 | 5.6 | mongo 1.03, kafka 0.38 | 16.9 |  |
| 16 | 3,405.0 | 4.13 | 10.69 | 102,150 | 0 | 0.48 | 0.12 | 1.67 / 1.72 | 10.2 | mongo 2.00, kafka 0.45 | 14.0 |  |
| 64 | 6,837.2 | 8.26 | 22.66 | 205,117 | 0 | 0.73 | 0.14 | 1.72 / 1.77 | 11.9 | mongo 2.76, kafka 0.48 | 17.6 |  |
| 256 | 11,667.7 | 21.38 | 40.96 | 350,032 | 0 | 0.96 | 0.15 | 2.09 / 2.27 | 14.9 | mongo 4.72, kafka 0.48 | 28.3 | **disturbed** |
| 1,024 | 13,085.1 | 57.09 | 196.61 | 392,554 | 0 | 0.93 | 0.16 | 1.74 / 1.78 | 15.7 | mongo 6.30, kafka 0.44 | 37.5 |  |
| 4,096 | 13,031.7 | 159.74 | 892.93 | 390,950 | 43,742 × http-429-wow.command.busy | 1.07 | 0.17 | 1.72 / 1.79 | 15.5 | – | 45.8 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 472.2 | 0.74 | 662.7 | 0.17 | 1,972 | – | 0.00 | 0.00 | 0.00 | 0.0 / 1 |
| 4 | 808.2 | 0.69 | 2,706.9 | 0.23 | 1,729 | – | 0.00 | 0.00 | 0.00 | 0.4 / 3 |
| 16 | 770.1 | 1.02 | 3,973.1 | 0.65 | 2,113 | – | 0.00 | 0.00 | 0.00 | 0.9 / 5 |
| 64 | 555.5 | 1.59 | 2,821.6 | 1.32 | 3,301 | – | 0.00 | 0.00 | 0.00 | 1.8 / 7 |
| 256 | 321.6 | 2.81 | 1,254.8 | 2.84 | 8,266 | – | 0.00 | 0.00 | 0.00 | 5.0 / 10 |
| 1,024 | 212.4 | 4.14 | 527.0 | 4.50 | 30,215 | – | 0.00 | 0.00 | 0.00 | 11.6 / 15 |
| 4,096 | 184.3 | 4.46 | 431.2 | 5.09 | 37,656 | – | 0.00 | 0.00 | 0.00 | 13.2 / 17 |

Load averages before: 33.73 38.84 29.09; after: 45.28 34.66 29.02.
- 256 clients: other processes 2.09 cores on average (busiest: mDNSResponder 99, Antigravity Helper (Renderer) 58, WindowServer 41); busiest other processes mDNSResponder 99, Antigravity Helper (Renderer) 58, WindowServer 41; containers none.
