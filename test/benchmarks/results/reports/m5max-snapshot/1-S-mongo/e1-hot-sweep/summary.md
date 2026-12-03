# 1-S-mongo/e1-hot-sweep: E1 (hot), 1 node(s) on mongo

Peak 9,311.3/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 9,311.3/s at 256 clients, p99 82.4 ms.
Failed more than 1% (not a peak): 4,096 clients: 20,867.2/s answered, failed 49.4% (611,662 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 363.4 | 2.50 | 6.01 | 10,902 | 0 | 0.11 | 0.00 | 0.54 / 0.66 | 1.7 | mongo 0.48, kafka 0.25 | 15.9 |  |
| 4 | 1,193.2 | 2.83 | 8.45 | 35,795 | 0 | 0.15 | 0.04 | 0.58 / 0.67 | 3.6 | mongo 0.85, kafka 0.29 | 4.1 |  |
| 16 | 3,230.7 | 4.42 | 12.41 | 96,922 | 0 | 0.36 | 0.05 | 0.49 / 0.61 | 3.7 | mongo 1.17, kafka 0.30 | 4.8 |  |
| 64 | 7,816.3 | 7.46 | 19.07 | 234,489 | 0 | 0.72 | 0.10 | 0.44 / 0.63 | 6.6 | mongo 1.62, kafka 0.34 | 8.9 |  |
| 256 | 9,311.3 | 30.98 | 82.43 | 279,339 | 0 | 0.88 | 0.13 | 0.63 / 0.66 | 7.1 | mongo 2.00, kafka 0.37 | 12.7 |  |
| 1,024 | 8,769.4 | 172.03 | 481.28 | 263,081 | 0 | 0.83 | 0.09 | 0.57 / 0.64 | 6.7 | mongo 2.31, kafka 0.37 | 13.0 |  |
| 4,096 | 20,867.2 | 136.19 | 3670.01 | 626,017 | 611,662 × http-429-wow.command.busy | 3.31 | 0.46 | 0.60 / 0.69 | 15.0 | – | 17.9 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 132.0 | 0.79 | 189.9 | 0.00 | 2,166 | – | 0.00 | 0.00 | 0.00 | 0.0 / 1 |
| 4 | 808.0 | 0.58 | 1,776.2 | 0.00 | 1,690 | – | 0.00 | 0.00 | 0.00 | 0.3 / 3 |
| 16 | 766.6 | 0.70 | 1,694.2 | 0.00 | 1,869 | – | 0.00 | 0.00 | 0.00 | 0.2 / 1 |
| 64 | 662.0 | 0.85 | 1,372.0 | 0.00 | 2,288 | – | 0.00 | 0.00 | 0.00 | 0.7 / 4 |
| 256 | 599.7 | 0.93 | 1,199.2 | 0.00 | 2,580 | – | 0.00 | 0.00 | 0.00 | 0.8 / 3 |
| 1,024 | 548.7 | 1.02 | 1,094.4 | 0.00 | 2,734 | – | 0.00 | 0.00 | 0.00 | 0.5 / 2 |
| 4,096 | 179.5 | 3.10 | 238.5 | 0.01 | 20,019 | – | 0.00 | 0.00 | 0.00 | 3.0 / 6 |

Load averages before: 18.38 13.53 11.96; after: 21.95 12.44 11.26.
