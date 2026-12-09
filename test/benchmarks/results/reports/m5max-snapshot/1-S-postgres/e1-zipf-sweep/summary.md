# 1-S-postgres/e1-zipf-sweep: E1 (zipf), 1 node(s) on postgres

Peak 18,694.6/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,694.6/s at 256 clients, p99 35.3 ms.
Failed more than 1% (not a peak): 4,096 clients: 24,514.9/s answered, failed 14.7% (126,740 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 1,048.3 | 0.84 | 2.51 | 31,448 | 0 | 0.16 | 0.04 | 0.23 / 0.40 | 2.1 | kafka 0.26, postgres 0.25 | 8.6 |  |
| 4 | 2,145.5 | 1.64 | 6.08 | 64,365 | 0 | 0.22 | 0.07 | 0.09 / 0.14 | 2.8 | postgres 0.54, kafka 0.30 | 5.7 |  |
| 16 | 3,617.6 | 3.17 | 14.21 | 108,528 | 0 | 0.40 | 0.06 | 0.09 / 0.11 | 3.2 | postgres 0.54, kafka 0.30 | 5.3 |  |
| 64 | 10,769.2 | 4.96 | 15.94 | 323,077 | 0 | 1.01 | 0.14 | 0.06 / 0.10 | 6.1 | postgres 1.01, kafka 0.36 | 7.5 |  |
| 256 | 18,694.6 | 11.78 | 35.33 | 560,838 | 0 | 1.66 | 0.19 | 0.45 / 0.93 | 8.6 | postgres 1.76, kafka 0.42 | 9.7 |  |
| 1,024 | 18,514.6 | 14.59 | 350.21 | 555,439 | 0 | 1.63 | 0.21 | 0.14 / 0.17 | 11.2 | postgres 2.07, kafka 0.41 | 16.7 |  |
| 4,096 | 24,514.9 | 40.96 | 1556.48 | 735,447 | 126,740 × http-429-wow.command.busy | 2.24 | 0.32 | 0.11 / 0.15 | 14.6 | – | 19.1 |  |

Load averages before: 9.82 9.23 7.45; after: 19.59 11.78 8.74.
