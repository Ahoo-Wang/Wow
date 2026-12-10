# 1-S-mongo/e1-zipf-sweep: E1 (zipf), 1 node(s) on mongo

Peak 15,722.9/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,539.0/s at 256 clients, p99 40.4 ms.
Failed more than 1% (not a peak): 4,096 clients: 18,425.1/s answered, failed 14.7% (95,420 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 483.8 | 1.48 | 5.73 | 14,514 | 0 | 0.20 | 0.04 | 0.50 / 0.54 | 2.6 | mongo 0.35, kafka 0.24 | 12.8 |  |
| 4 | 1,309.6 | 2.25 | 8.45 | 39,289 | 0 | 0.21 | 0.06 | 0.51 / 0.95 | 3.0 | mongo 0.55, kafka 0.27 | 8.9 |  |
| 16 | 3,593.3 | 3.84 | 11.65 | 107,800 | 0 | 0.39 | 0.08 | 0.49 / 0.60 | 4.2 | mongo 0.80, kafka 0.28 | 8.7 |  |
| 64 | 8,179.5 | 6.97 | 19.33 | 245,384 | 0 | 0.69 | 0.09 | 0.35 / 0.40 | 4.9 | mongo 1.32, kafka 0.31 | 8.3 |  |
| 256 | 14,539.0 | 15.55 | 40.45 | 436,169 | 0 | 1.27 | 0.17 | 0.25 / 0.28 | 8.0 | mongo 2.44, kafka 0.37 | 10.3 |  |
| 1,024 | 15,722.9 | 19.07 | 407.55 | 471,688 | 0 | 1.38 | 0.19 | 0.29 / 0.34 | 9.6 | mongo 3.14, kafka 0.38 | 12.0 |  |
| 4,096 | 18,425.1 | 59.13 | 1753.09 | 552,754 | 95,420 × http-429-wow.command.busy | 1.52 | 0.23 | 0.31 / 0.37 | 14.4 | – | 18.3 |  |

Load averages before: 14.84 12.80 10.92; after: 19.43 12.99 11.21.
