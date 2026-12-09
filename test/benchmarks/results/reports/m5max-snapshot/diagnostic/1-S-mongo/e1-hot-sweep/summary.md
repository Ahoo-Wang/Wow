# 1-S-mongo/e1-hot-sweep: E1 (hot), 1 node(s) on mongo

Peak 10,169.9/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,169.9/s at 256 clients, p99 118.8 ms.
Failed more than 1% (not a peak): 4,096 clients: 19,067.0/s answered, failed 46.4% (495,971 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 484.3 | 1.51 | 5.54 | 14,529 | 0 | 0.18 | 0.10 | 0.43 / 0.53 | 2.3 | mongo 0.30, kafka 0.25 | 14.7 |  |
| 4 | 1,367.6 | 2.32 | 7.46 | 41,028 | 0 | 0.23 | 0.06 | 0.53 / 0.57 | 2.6 | mongo 0.52, kafka 0.26 | 9.7 |  |
| 16 | 3,738.8 | 3.81 | 10.69 | 112,164 | 0 | 0.44 | 0.09 | 0.44 / 0.55 | 3.5 | mongo 0.65, kafka 0.28 | 9.0 |  |
| 64 | 7,680.9 | 6.97 | 20.22 | 230,426 | 0 | 0.66 | 0.10 | 0.32 / 0.47 | 4.6 | mongo 0.91, kafka 0.31 | 9.6 |  |
| 256 | 10,169.9 | 26.75 | 118.78 | 305,098 | 0 | 0.91 | 0.11 | 0.30 / 0.31 | 6.4 | mongo 1.48, kafka 0.33 | 9.0 |  |
| 1,024 | 9,338.2 | 150.53 | 421.89 | 280,147 | 0 | 0.85 | 0.11 | 0.31 / 0.41 | 5.6 | mongo 1.39, kafka 0.34 | 10.4 |  |
| 4,096 | 19,067.0 | 91.65 | 929.79 | 572,010 | 495,971 × http-429-wow.command.busy | 2.93 | 0.40 | 0.32 / 0.35 | 12.8 | – | 12.3 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 654.4 | 0.49 | 794.1 | 0.04 | 1,370 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 972.3 | 0.51 | 2,103.5 | 0.07 | 1,402 | – | 0.00 | 0.00 | 0.00 | 0.1 / 2 |
| 16 | 859.0 | 0.55 | 1,989.9 | 0.08 | 1,562 | – | 0.00 | 0.00 | 0.00 | 0.4 / 3 |
| 64 | 622.7 | 1.07 | 1,339.8 | 0.81 | 2,418 | – | 0.00 | 0.00 | 0.00 | 0.5 / 3 |
| 256 | 646.9 | 0.97 | 1,352.8 | 0.58 | 2,324 | – | 0.00 | 0.00 | 0.00 | 0.6 / 3 |
| 1,024 | 582.6 | 1.18 | 1,211.5 | 0.97 | 2,706 | – | 0.00 | 0.00 | 0.00 | 0.6 / 2 |
| 4,096 | 400.5 | 1.66 | 566.4 | 1.39 | 5,535 | – | 0.00 | 0.00 | 0.00 | 1.4 / 3 |

Load averages before: 17.82 15.51 18.12; after: 12.90 11.90 15.51.
