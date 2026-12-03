# 3-N-postgres/e1-sweep: E1 (uniform), 3 node(s) on postgres

Peak 20,588.8/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 20,588.8/s at 1,024 clients, p99 111.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 21,381.2/s answered, failed 8.7% (60,845 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 764.0 | 1.09 | 3.57 | 22,919 | 0 | 0.08 | 0.02 | 0.76 / 0.85 | 2.6 | kafka 0.31, postgres 0.20 | 19.5 |  |
| 4 | 2,080.1 | 1.73 | 5.15 | 62,402 | 0 | 0.27 | 0.07 | 0.49 / 0.66 | 4.4 | postgres 0.59, kafka 0.39 | 11.7 |  |
| 16 | 4,130.7 | 3.52 | 8.89 | 123,920 | 0 | 0.63 | 0.15 | 0.44 / 0.61 | 10.7 | postgres 1.20, kafka 0.51 | 14.2 |  |
| 64 | 8,063.6 | 7.01 | 16.13 | 241,909 | 0 | 1.02 | 0.17 | 0.64 / 0.65 | 12.0 | postgres 1.63, kafka 0.56 | 17.9 |  |
| 256 | 15,031.1 | 16.77 | 29.70 | 450,932 | 0 | 1.56 | 0.24 | 0.59 / 0.71 | 14.8 | postgres 1.84, kafka 0.66 | 31.4 |  |
| 1,024 | 20,588.8 | 37.89 | 111.61 | 617,665 | 0 | 1.92 | 0.27 | 0.42 / 0.75 | 15.2 | postgres 1.85, kafka 0.64 | 34.6 |  |
| 4,096 | 21,381.2 | 98.81 | 540.67 | 641,436 | 60,845 × http-429-wow.command.busy | 2.15 | 0.29 | 0.63 / 0.67 | 14.9 | – | 44.6 |  |

Load averages before: 22.58 14.11 11.94; after: 46.81 25.55 16.92.
