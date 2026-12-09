# 1-S-postgres/e1-sweep: E1 (uniform), 1 node(s) on postgres

Peak 42,167.1/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 40,665.2/s at 4,096 clients, p99 177.2 ms.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 256 | 22,567.9 | 10.05 | 63.23 | 677,036 | 0 | 1.96 | 0.27 | 0.12 / 0.15 | 9.3 | postgres 1.20, kafka 0.41 | 11.8 |  |
| 1,024 | 42,167.1 | 23.81 | 42.75 | 1,265,014 | 0 | 3.42 | 0.44 | 0.09 / 0.12 | 13.0 | postgres 1.70, kafka 0.39 | 17.6 |  |
| 4,096 | 40,665.2 | 98.30 | 177.15 | 1,219,956 | 0 | 3.11 | 0.43 | 0.11 / 0.13 | 12.4 | – | 23.8 |  |

Load averages before: 9.08 13.82 13.43; after: 24.55 17.23 14.76.
