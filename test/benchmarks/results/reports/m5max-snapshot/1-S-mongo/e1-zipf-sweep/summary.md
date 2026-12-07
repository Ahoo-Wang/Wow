# 1-S-mongo/e1-zipf-sweep: E1 (zipf), 1 node(s) on mongo

Peak 14,040.0/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 13,643.2/s at 256 clients, p99 42.5 ms.
Failed more than 1% (not a peak): 4,096 clients: 16,733.7/s answered, failed 14.5% (84,922 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 362.7 | 2.37 | 6.14 | 10,882 | 0 | 0.13 | 0.03 | 1.72 / 1.85 | 3.1 | mongo 0.39, kafka 0.24 | 17.8 |  |
| 4 | 1,112.2 | 2.90 | 9.47 | 33,366 | 0 | 0.17 | 0.03 | 1.59 / 1.80 | 3.9 | mongo 0.61, kafka 0.27 | 11.9 |  |
| 16 | 2,960.2 | 4.64 | 14.46 | 88,806 | 0 | 0.33 | 0.07 | 1.68 / 1.77 | 5.7 | mongo 0.89, kafka 0.32 | 13.1 |  |
| 64 | 7,404.8 | 7.68 | 20.99 | 222,144 | 0 | 0.69 | 0.10 | 1.62 / 1.63 | 6.8 | mongo 1.58, kafka 0.36 | 12.2 |  |
| 256 | 13,643.2 | 17.15 | 42.49 | 409,297 | 0 | 1.17 | 0.16 | 1.61 / 1.72 | 8.8 | mongo 2.44, kafka 0.38 | 10.8 |  |
| 1,024 | 14,040.0 | 20.61 | 460.80 | 421,201 | 0 | 1.20 | 0.17 | 1.53 / 1.66 | 9.4 | mongo 2.93, kafka 0.40 | 15.8 |  |
| 4,096 | 16,733.7 | 66.05 | 1875.97 | 502,011 | 84,922 × http-429-wow.command.busy | 1.45 | 0.23 | 1.69 / 1.78 | 12.6 | – | 18.5 |  |

MongoDB over each step's window (serverStatus, every second): the journal's syncs and their mean time, the write concern's majority waits and their mean time, the writes' and transactions' mean latency, the transactions aborted, the retried commands, the write conflicts, and the write tickets in use.

| Clients | Journal syncs/s | Sync (ms) | Majority waits/s | Wait (ms) | Write (µs) | Transaction (µs) | Aborted/s | Retried/s | Conflicts/s | Tickets (mean / max) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 511.4 | 0.75 | 707.0 | 0.22 | 1,995 | – | 0.00 | 0.00 | 0.00 | 0.0 / 1 |
| 4 | 688.8 | 0.91 | 1,546.2 | 0.64 | 2,094 | – | 0.00 | 0.00 | 0.00 | 0.2 / 2 |
| 16 | 694.0 | 0.88 | 1,524.8 | 0.49 | 2,129 | – | 0.00 | 0.00 | 0.00 | 0.3 / 2 |
| 64 | 607.5 | 1.03 | 1,206.5 | 0.64 | 2,677 | – | 0.00 | 0.00 | 0.00 | 0.8 / 3 |
| 256 | 495.4 | 1.20 | 829.0 | 0.80 | 3,945 | – | 0.00 | 0.00 | 0.00 | 1.4 / 4 |
| 1,024 | 448.6 | 1.30 | 706.3 | 0.95 | 4,691 | – | 0.00 | 0.00 | 0.00 | 1.9 / 5 |
| 4,096 | 217.4 | 2.26 | 261.5 | 2.20 | 15,278 | – | 0.00 | 0.00 | 0.00 | 3.2 / 6 |

Load averages before: 20.01 16.68 14.20; after: 17.12 14.80 13.81.
