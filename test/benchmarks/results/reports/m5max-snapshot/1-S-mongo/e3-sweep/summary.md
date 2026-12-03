# 1-S-mongo/e3-sweep: E3 (uniform), 1 node(s) on mongo

Peak 8,537.3/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,104.9/s at 256 clients, p99 76.3 ms.
Failed more than 1% (not a peak): 4,096 clients: 5,401.6/s answered, failed 72.7% (429,266 × 429 wow.command.busy, 2,118 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 205.3 | 4.25 | 9.47 | 6,160 | 0 | 0.11 | 0.02 | 0.45 / 0.54 | 1.9 | mongo 0.53, kafka 0.24 | 14.3 |  |
| 4 | 632.1 | 5.98 | 12.54 | 18,963 | 0 | 0.10 | 0.02 | 0.51 / 0.62 | 3.6 | mongo 0.93, kafka 0.31 | 10.7 |  |
| 16 | 1,567.9 | 9.66 | 19.97 | 47,037 | 0 | 0.20 | 0.07 | 0.51 / 0.57 | 4.2 | mongo 1.33, kafka 0.29 | 11.4 |  |
| 64 | 3,319.8 | 18.18 | 46.59 | 99,595 | 0 | 0.38 | 0.08 | 0.49 / 0.60 | 6.5 | mongo 2.28, kafka 0.36 | 12.8 |  |
| 256 | 6,104.9 | 39.94 | 76.29 | 183,146 | 0 | 0.61 | 0.08 | 0.62 / 0.70 | 8.8 | mongo 3.96, kafka 0.37 | 14.7 |  |
| 1,024 | 8,537.3 | 113.66 | 262.14 | 256,120 | 0 | 0.64 | 0.11 | 0.59 / 0.67 | 9.9 | mongo 4.58, kafka 0.41 | 16.8 |  |
| 4,096 | 5,401.6 | 419.84 | 4980.73 | 162,048 | 429,266 × http-429-wow.command.busy, 2,118 × http-504-wow.wait.timeout | 1.49 | 0.14 | 0.64 / 0.71 | 10.0 | – | 17.3 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 579.0 | 0.78 | 1,128.5 | 0.00 | 1,958 | – | 0.00 | 0.00 | 0.00 | 0.2 / 2 |
| 4 | 860.2 | 0.58 | 2,013.6 | 0.00 | 1,597 | – | 0.00 | 0.00 | 0.00 | 0.3 / 3 |
| 16 | 756.1 | 0.79 | 1,574.5 | 0.00 | 2,017 | – | 0.00 | 0.00 | 0.00 | 0.3 / 2 |
| 64 | 581.1 | 1.05 | 1,056.5 | 0.00 | 3,018 | – | 0.00 | 0.00 | 0.00 | 0.8 / 3 |
| 256 | 423.1 | 1.32 | 613.0 | 0.00 | 5,223 | – | 0.00 | 0.00 | 0.00 | 1.4 / 3 |
| 1,024 | 298.6 | 1.57 | 386.6 | 0.01 | 9,722 | – | 0.00 | 0.00 | 0.00 | 2.5 / 5 |
| 4,096 | 150.4 | 2.49 | 205.7 | 0.02 | 17,588 | – | 0.00 | 0.00 | 0.00 | 2.1 / 6 |

Load averages before: 17.90 14.51 11.56; after: 16.42 13.95 11.90.
