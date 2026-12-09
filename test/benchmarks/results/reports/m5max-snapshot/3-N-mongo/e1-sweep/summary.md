# 3-N-mongo/e1-sweep: E1 (uniform), 3 node(s) on mongo

Peak 18,382.3/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,382.3/s at 1,024 clients, p99 130.6 ms.
Failed more than 1% (not a peak): 4,096 clients: 19,133.7/s answered, failed 8.6% (54,296 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 331.0 | 2.61 | 6.40 | 9,931 | 0 | 0.15 | 0.02 | 0.43 / 0.48 | 2.0 | mongo 0.32, kafka 0.27 | 24.2 |  |
| 4 | 1,420.9 | 2.29 | 6.50 | 42,626 | 0 | 0.19 | 0.07 | 0.39 / 0.44 | 3.8 | mongo 0.83, kafka 0.34 | 15.5 |  |
| 16 | 2,856.2 | 4.54 | 13.18 | 85,685 | 0 | 0.39 | 0.10 | 0.30 / 0.32 | 7.0 | mongo 1.48, kafka 0.40 | 13.2 |  |
| 64 | 7,418.9 | 7.10 | 18.94 | 222,567 | 0 | 0.80 | 0.15 | 0.30 / 0.31 | 10.5 | mongo 2.16, kafka 0.46 | 18.0 |  |
| 256 | 14,256.9 | 17.41 | 32.64 | 427,708 | 0 | 1.21 | 0.20 | 0.34 / 0.41 | 13.3 | mongo 3.45, kafka 0.47 | 26.2 |  |
| 1,024 | 18,382.3 | 42.24 | 130.56 | 551,469 | 0 | 1.38 | 0.23 | 0.33 / 0.39 | 15.4 | mongo 4.64, kafka 0.45 | 37.0 |  |
| 4,096 | 19,133.7 | 111.61 | 671.74 | 574,011 | 54,296 × http-429-wow.command.busy | 1.66 | 0.23 | 0.36 / 0.38 | 14.9 | – | 46.2 |  |

Load averages before: 28.43 31.26 23.75; after: 48.70 32.14 25.30.
