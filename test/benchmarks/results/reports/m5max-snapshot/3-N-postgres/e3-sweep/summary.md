# 3-N-postgres/e3-sweep: E3 (uniform), 3 node(s) on postgres

Peak 6,941.6/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,017.3/s at 256 clients, p99 73.7 ms.
Failed more than 1% (not a peak): 4,096 clients: 5,774.7/s answered, failed 7.5% (12,962 × 429 wow.command.busy, 1,068 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 294.9 | 2.62 | 8.03 | 8,848 | 0 | 0.11 | 0.02 | 0.64 / 0.69 | 2.5 | kafka 0.31, postgres 0.27 | 39.9 |  |
| 4 | 449.3 | 7.62 | 21.50 | 13,480 | 0 | 0.09 | 0.08 | 0.29 / 0.54 | 3.4 | postgres 0.46, kafka 0.35 | 21.6 |  |
| 16 | 1,445.2 | 9.60 | 23.93 | 43,356 | 0 | 0.27 | 0.08 | 0.55 / 0.67 | 10.4 | postgres 1.20, kafka 0.46 | 16.8 |  |
| 64 | 3,298.2 | 18.05 | 38.66 | 98,946 | 0 | 0.57 | 0.11 | 0.58 / 0.60 | 13.0 | postgres 1.76, kafka 0.62 | 24.8 |  |
| 256 | 6,017.3 | 41.73 | 73.73 | 180,520 | 0 | 0.89 | 0.15 | 0.41 / 0.65 | 14.1 | postgres 2.09, kafka 0.63 | 31.5 |  |
| 1,024 | 6,941.6 | 125.95 | 385.02 | 208,249 | 0 | 1.02 | 0.18 | 0.47 / 0.63 | 14.6 | postgres 2.26, kafka 0.63 | 39.7 |  |
| 4,096 | 5,774.7 | 385.02 | 5799.94 | 173,242 | 12,962 × http-429-wow.command.busy, 1,068 × http-504-wow.wait.timeout | 0.91 | 0.11 | 0.63 / 0.78 | 13.2 | – | 45.8 |  |

Load averages before: 46.81 25.55 16.92; after: 38.60 28.95 20.24.
