# 1-S-postgres/e3-sweep: E3 (uniform), 1 node(s) on postgres

Peak 9,109.9/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,888.0/s at 256 clients, p99 58.9 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,889.4/s answered, failed 67.4% (425,578 × 429 wow.command.busy, 2,260 × 504 wow.wait.timeout).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 505.7 | 1.83 | 5.38 | 15,171 | 0 | 0.11 | 0.02 | 0.52 / 0.54 | 2.4 | postgres 0.35, kafka 0.28 | 13.1 |  |
| 4 | 1,070.1 | 3.57 | 6.27 | 32,104 | 0 | 0.13 | 0.04 | 0.27 / 0.30 | 3.7 | postgres 0.68, kafka 0.33 | 8.9 |  |
| 16 | 1,880.4 | 6.66 | 21.76 | 56,411 | 0 | 0.25 | 0.09 | 0.33 / 0.50 | 4.1 | postgres 0.64, kafka 0.33 | 8.4 |  |
| 64 | 5,106.3 | 11.65 | 23.68 | 153,188 | 0 | 0.58 | 0.09 | 0.35 / 0.46 | 6.1 | postgres 1.14, kafka 0.39 | 7.7 |  |
| 256 | 8,888.0 | 27.52 | 58.88 | 266,639 | 0 | 0.89 | 0.12 | 0.30 / 0.32 | 7.5 | postgres 1.47, kafka 0.38 | 8.8 |  |
| 1,024 | 9,109.9 | 87.55 | 729.09 | 273,297 | 0 | 0.72 | 0.17 | 0.37 / 0.45 | 9.1 | postgres 1.47, kafka 0.38 | 10.4 |  |
| 4,096 | 6,889.4 | 280.57 | 4947.97 | 206,683 | 425,578 × http-429-wow.command.busy, 2,260 × http-504-wow.wait.timeout | 1.67 | 0.24 | 0.38 / 0.46 | 11.0 | – | 10.1 |  |

Load averages before: 14.48 10.33 5.70; after: 9.55 9.16 6.39.
