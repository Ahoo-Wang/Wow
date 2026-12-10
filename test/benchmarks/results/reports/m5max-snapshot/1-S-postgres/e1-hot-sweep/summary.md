# 1-S-postgres/e1-hot-sweep: E1 (hot), 1 node(s) on postgres

Peak 11,124.2/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 11,124.2/s at 256 clients, p99 69.1 ms.
Failed more than 1% (not a peak): 4,096 clients: 20,422.2/s answered, failed 47.1% (545,353 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,009.9 | 0.90 | 2.32 | 30,298 | 0 | 0.14 | 0.01 | 0.46 / 0.66 | 2.0 | postgres 0.31, kafka 0.28 | 17.4 |  |
| 4 | 1,995.9 | 1.78 | 5.70 | 59,878 | 0 | 0.22 | 0.05 | 0.25 / 0.32 | 3.7 | postgres 0.60, kafka 0.30 | 4.5 |  |
| 16 | 3,162.5 | 3.84 | 15.55 | 94,875 | 0 | 0.36 | 0.09 | 0.74 / 1.45 | 5.0 | postgres 0.63, kafka 0.31 | 5.8 |  |
| 64 | 8,619.9 | 6.17 | 19.58 | 258,596 | 0 | 0.85 | 0.12 | 0.29 / 0.37 | 6.3 | postgres 1.04, kafka 0.36 | 9.6 |  |
| 256 | 11,124.2 | 24.45 | 69.12 | 333,725 | 0 | 1.09 | 0.18 | 0.35 / 0.54 | 8.4 | postgres 1.50, kafka 0.40 | 13.0 |  |
| 1,024 | 8,917.1 | 136.19 | 532.48 | 267,513 | 0 | 0.87 | 0.15 | 0.28 / 0.33 | 7.5 | postgres 1.31, kafka 0.36 | 14.4 |  |
| 4,096 | 20,422.2 | 91.14 | 1507.33 | 612,665 | 545,353 × http-429-wow.command.busy | 3.11 | 0.41 | 0.31 / 0.34 | 11.9 | – | 16.0 |  |

Load averages before: 20.25 12.91 9.02; after: 16.04 10.89 8.91.
