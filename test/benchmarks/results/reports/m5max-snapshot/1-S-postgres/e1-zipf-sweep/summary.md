# 1-S-postgres/e1-zipf-sweep: E1 (zipf), 1 node(s) on postgres

Peak 17,561.9/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 17,561.9/s at 256 clients, p99 36.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 22,198.3/s answered, failed 14.4% (111,931 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,120.4 | 0.85 | 1.65 | 33,612 | 0 | 0.18 | 0.09 | 1.66 / 1.75 | 3.9 | kafka 0.29, postgres 0.25 | 18.6 |  |
| 4 | 2,106.3 | 1.71 | 6.11 | 63,190 | 0 | 0.23 | 0.07 | 1.59 / 1.68 | 4.7 | postgres 0.58, kafka 0.33 | 12.3 |  |
| 16 | 3,137.3 | 3.90 | 15.62 | 94,118 | 0 | 0.37 | 0.09 | 1.63 / 1.74 | 5.9 | postgres 0.65, kafka 0.35 | 10.8 |  |
| 64 | 8,884.7 | 5.73 | 19.58 | 266,540 | 0 | 0.86 | 0.11 | 1.70 / 1.81 | 6.6 | postgres 1.02, kafka 0.41 | 13.7 |  |
| 256 | 17,561.9 | 12.61 | 36.61 | 526,856 | 0 | 1.55 | 0.22 | 1.72 / 1.77 | 11.6 | postgres 1.71, kafka 0.44 | 12.2 |  |
| 1,024 | 17,293.4 | 15.04 | 362.50 | 518,803 | 0 | 1.52 | 0.20 | 1.69 / 1.73 | 11.0 | postgres 1.93, kafka 0.47 | 13.9 |  |
| 4,096 | 22,198.3 | 46.08 | 1630.21 | 665,949 | 111,931 × http-429-wow.command.busy | 1.97 | 0.27 | 1.71 / 1.94 | 14.6 | – | 19.2 |  |

Load averages before: 21.40 16.43 11.59; after: 19.37 15.21 12.12.
