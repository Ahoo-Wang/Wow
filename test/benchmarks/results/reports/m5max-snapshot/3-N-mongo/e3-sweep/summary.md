# 3-N-mongo/e3-sweep: E3 (uniform), 3 node(s) on mongo

Peak 4,160.6/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 4,160.6/s at 256 clients, p99 107.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 3,731.8/s answered, failed 7.2% (4,758 × 429 wow.command.busy, 3,989 × 504 wow.wait.timeout).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 162.5 | 5.86 | 11.78 | 4,874 | 0 | 0.09 | 0.01 | 1.64 / 1.77 | 3.3 | mongo 0.59, kafka 0.28 | 27.6 |  |
| 4 | 609.9 | 6.05 | 12.86 | 18,298 | 0 | 0.11 | 0.03 | 1.58 / 1.65 | 6.5 | mongo 1.46, kafka 0.39 | 17.8 |  |
| 16 | 1,186.0 | 11.39 | 65.53 | 35,580 | 0 | 0.21 | 0.05 | 1.60 / 1.71 | 9.6 | mongo 2.28, kafka 0.45 | 16.5 |  |
| 64 | 2,682.4 | 22.78 | 47.62 | 80,473 | 0 | 0.42 | 0.09 | 1.69 / 1.72 | 13.0 | mongo 4.02, kafka 0.47 | 19.3 |  |
| 256 | 4,160.6 | 59.90 | 107.01 | 124,819 | 0 | 0.51 | 0.09 | 1.63 / 1.76 | 15.2 | mongo 5.92, kafka 0.46 | 35.2 |  |
| 1,024 | 4,057.3 | 204.80 | 749.57 | 121,720 | 0 | 0.48 | 0.10 | 1.69 / 1.79 | 15.5 | mongo 6.56, kafka 0.44 | 50.5 |  |
| 4,096 | 3,731.8 | 491.52 | 6750.21 | 111,953 | 4,758 × http-429-wow.command.busy, 3,989 × http-504-wow.wait.timeout | 0.47 | 0.07 | 1.72 / 1.85 | 14.8 | – | 55.6 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 517.0 | 0.75 | 948.9 | 0.24 | 2,041 | – | 0.00 | 0.00 | 0.00 | 0.1 / 1 |
| 4 | 834.8 | 0.80 | 3,370.8 | 0.35 | 1,800 | – | 0.00 | 0.00 | 0.00 | 0.8 / 8 |
| 16 | 574.7 | 1.48 | 3,082.9 | 1.46 | 3,020 | – | 0.00 | 0.00 | 0.00 | 1.1 / 5 |
| 64 | 512.7 | 1.72 | 2,311.9 | 1.50 | 4,079 | – | 0.00 | 0.00 | 0.00 | 2.9 / 9 |
| 256 | 288.1 | 3.05 | 734.0 | 3.12 | 17,399 | – | 0.00 | 0.00 | 0.00 | 8.6 / 13 |
| 1,024 | 230.0 | 3.58 | 509.0 | 4.01 | 29,524 | – | 0.00 | 0.00 | 0.00 | 11.7 / 17 |
| 4,096 | 208.6 | 3.67 | 455.8 | 4.21 | 32,819 | – | 0.00 | 0.00 | 0.00 | 11.8 / 18 |

Load averages before: 33.25 20.27 20.09; after: 52.28 31.77 24.43.
