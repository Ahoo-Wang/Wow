# 1-S-postgres/e1-zipf-sweep: E1 (zipf), 1 node(s) on postgres

Peak 18,299.3/s at 256 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,299.3/s at 256 clients, p99 34.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 22,811.0/s answered, failed 14.7% (118,158 × 429 wow.command.busy).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 904.0 | 0.94 | 3.09 | 27,119 | 0 | 0.16 | 0.04 | 0.64 / 0.81 | 2.0 | kafka 0.25, postgres 0.19 | 8.3 |  |
| 4 | 1,996.9 | 1.69 | 6.40 | 59,908 | 0 | 0.22 | 0.06 | 0.40 / 0.52 | 3.3 | postgres 0.47, kafka 0.30 | 5.7 |  |
| 16 | 4,304.7 | 2.83 | 12.16 | 129,141 | 0 | 0.47 | 0.14 | 0.26 / 0.28 | 4.7 | postgres 0.81, kafka 0.34 | 5.3 |  |
| 64 | 8,565.8 | 5.79 | 20.73 | 256,975 | 0 | 0.83 | 0.12 | 0.30 / 0.34 | 5.7 | postgres 0.93, kafka 0.36 | 9.3 |  |
| 256 | 18,299.3 | 12.10 | 34.56 | 548,979 | 0 | 1.69 | 0.24 | 0.32 / 0.41 | 9.9 | postgres 1.67, kafka 0.42 | 8.9 |  |
| 1,024 | 18,209.8 | 14.72 | 346.11 | 546,294 | 0 | 1.67 | 0.22 | 0.34 / 0.37 | 10.9 | postgres 2.04, kafka 0.42 | 10.3 |  |
| 4,096 | 22,811.0 | 43.01 | 1736.70 | 684,329 | 118,158 × http-429-wow.command.busy | 2.11 | 0.25 | 0.32 / 0.34 | 12.3 | – | 17.8 |  |

Load averages before: 9.55 9.16 6.39; after: 17.85 10.73 7.56.
