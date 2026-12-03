# 1-S-postgres/e1-hot-sweep: E1 (hot), 1 node(s) on postgres

Peak 12,528.2/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 12,528.2/s at 256 clients, p99 50.9 ms.
Failed more than 1% (not a peak): 4,096 clients: 19,834.5/s answered, failed 46.8% (523,437 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 959.3 | 0.80 | 3.41 | 28,778 | 0 | 0.09 | 0.01 | 0.59 / 0.89 | 1.8 | kafka 0.26, postgres 0.18 | 16.2 |  |
| 4 | 1,792.4 | 1.75 | 7.84 | 53,772 | 0 | 0.20 | 0.06 | 0.55 / 0.62 | 3.0 | postgres 0.49, kafka 0.30 | 4.1 |  |
| 16 | 5,165.6 | 2.77 | 7.62 | 154,968 | 0 | 0.58 | 0.11 | 0.58 / 0.61 | 5.2 | postgres 0.86, kafka 0.36 | 6.3 |  |
| 64 | 9,092.1 | 6.05 | 19.20 | 272,763 | 0 | 0.93 | 0.13 | 0.33 / 0.55 | 6.2 | postgres 1.09, kafka 0.38 | 7.5 |  |
| 256 | 12,528.2 | 22.91 | 50.94 | 375,846 | 0 | 1.25 | 0.16 | 0.46 / 0.58 | 8.5 | postgres 1.46, kafka 0.43 | 13.7 |  |
| 1,024 | 12,428.3 | 118.78 | 331.77 | 372,848 | 0 | 1.23 | 0.15 | 0.79 / 1.38 | 7.7 | postgres 1.47, kafka 0.43 | 14.0 |  |
| 4,096 | 19,834.5 | 92.67 | 1449.98 | 595,036 | 523,437 × http-429-wow.command.busy | 3.15 | 0.40 | 0.47 / 0.62 | 11.8 | – | 20.6 |  |

Load averages before: 19.57 14.12 9.94; after: 22.64 13.06 10.15.
