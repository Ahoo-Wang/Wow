# 1-S-postgres/e1-hot-sweep: E1 (hot), 1 node(s) on postgres

Peak 10,295.7/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,085.1/s at 256 clients, p99 155.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 20,740.4/s answered, failed 46.9% (548,970 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 951.4 | 0.85 | 3.12 | 28,543 | 0 | 0.14 | 0.01 | 0.17 / 0.41 | 1.6 | postgres 0.29, kafka 0.27 | 17.3 |  |
| 4 | 1,816.9 | 1.75 | 8.32 | 54,507 | 0 | 0.19 | 0.05 | 0.24 / 0.33 | 3.2 | postgres 0.52, kafka 0.30 | 3.4 |  |
| 16 | 4,969.0 | 2.78 | 8.06 | 149,070 | 0 | 0.53 | 0.10 | 0.07 / 0.10 | 5.0 | postgres 0.83, kafka 0.33 | 4.5 |  |
| 64 | 7,843.2 | 6.50 | 23.55 | 235,296 | 0 | 0.74 | 0.09 | 0.12 / 0.18 | 4.7 | postgres 0.93, kafka 0.33 | 5.7 |  |
| 256 | 10,085.1 | 25.21 | 155.65 | 302,554 | 0 | 0.97 | 0.15 | 0.15 / 0.31 | 7.7 | postgres 1.42, kafka 0.39 | 11.8 |  |
| 1,024 | 10,295.7 | 128.00 | 413.69 | 308,870 | 0 | 0.99 | 0.13 | 0.13 / 0.18 | 6.9 | postgres 1.28, kafka 0.36 | 15.6 |  |
| 4,096 | 20,740.4 | 89.60 | 1482.75 | 622,212 | 548,970 × http-429-wow.command.busy | 3.15 | 0.44 | 0.15 / 0.18 | 12.8 | – | 22.5 |  |

Load averages before: 19.59 11.78 8.74; after: 25.64 13.08 9.59.
