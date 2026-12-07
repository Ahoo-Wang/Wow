# 1-S-postgres/e1-hot-sweep: E1 (hot), 1 node(s) on postgres

Peak 11,486.1/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 11,486.1/s at 256 clients, p99 71.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 18,727.5/s answered, failed 46.4% (486,249 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 741.9 | 1.03 | 3.82 | 22,258 | 0 | 0.10 | 0.02 | 1.76 / 1.97 | 3.1 | kafka 0.28, postgres 0.22 | 17.5 |  |
| 4 | 1,093.1 | 2.51 | 11.01 | 32,792 | 0 | 0.15 | 0.04 | 1.62 / 1.67 | 3.8 | postgres 0.39, kafka 0.29 | 4.8 |  |
| 16 | 3,039.9 | 4.06 | 16.51 | 91,198 | 0 | 0.35 | 0.05 | 1.61 / 1.71 | 4.6 | postgres 0.62, kafka 0.36 | 6.1 |  |
| 64 | 8,672.3 | 6.30 | 19.71 | 260,170 | 0 | 0.85 | 0.12 | 1.59 / 1.63 | 7.3 | postgres 1.00, kafka 0.38 | 6.2 |  |
| 256 | 11,486.1 | 24.70 | 71.68 | 344,584 | 0 | 1.11 | 0.15 | 1.65 / 1.73 | 8.9 | postgres 1.49, kafka 0.42 | 14.2 |  |
| 1,024 | 10,551.0 | 132.09 | 444.42 | 316,530 | 0 | 1.03 | 0.16 | 1.66 / 1.67 | 9.0 | postgres 1.30, kafka 0.40 | 14.7 |  |
| 4,096 | 18,727.5 | 94.21 | 1212.41 | 561,824 | 486,249 × http-429-wow.command.busy | 2.90 | 0.39 | 1.70 / 1.82 | 12.5 | – | 21.5 |  |

Load averages before: 19.37 15.21 12.12; after: 21.57 13.22 11.50.
