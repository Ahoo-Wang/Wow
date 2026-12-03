# 1-S-postgres/e1-zipf-sweep: E1 (zipf), 1 node(s) on postgres

Peak 17,406.2/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 17,406.2/s at 256 clients, p99 32.1 ms.
Failed more than 1% (not a peak): 4,096 clients: 20,776.3/s answered, failed 14.3% (104,008 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,051.2 | 0.76 | 3.04 | 31,536 | 0 | 0.10 | 0.04 | 0.68 / 0.75 | 2.3 | kafka 0.28, postgres 0.22 | 11.6 |  |
| 4 | 1,189.2 | 1.93 | 9.66 | 35,676 | 0 | 0.15 | 0.03 | 0.30 / 0.64 | 2.2 | postgres 0.30, kafka 0.28 | 8.9 |  |
| 16 | 3,188.3 | 4.03 | 14.59 | 95,648 | 0 | 0.38 | 0.07 | 0.48 / 0.60 | 4.5 | postgres 0.49, kafka 0.34 | 8.5 |  |
| 64 | 11,427.2 | 4.93 | 13.82 | 342,815 | 0 | 1.16 | 0.15 | 0.58 / 0.62 | 8.3 | postgres 1.12, kafka 0.43 | 11.0 |  |
| 256 | 17,406.2 | 12.67 | 32.13 | 522,187 | 0 | 1.67 | 0.24 | 0.37 / 0.61 | 10.6 | postgres 1.70, kafka 0.46 | 15.5 |  |
| 1,024 | 17,385.0 | 15.23 | 401.41 | 521,550 | 0 | 1.66 | 0.20 | 0.59 / 0.64 | 11.6 | postgres 2.04, kafka 0.49 | 17.2 |  |
| 4,096 | 20,776.3 | 45.82 | 1638.40 | 623,289 | 104,008 × http-429-wow.command.busy | 1.98 | 0.26 | 0.59 / 0.61 | 13.5 | – | 19.6 |  |

Load averages before: 12.89 12.45 8.30; after: 19.57 14.12 9.94.
