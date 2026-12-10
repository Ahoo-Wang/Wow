# 3-N-mongo/e1-sweep: E1 (uniform), 3 node(s) on mongo

Peak 18,831.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,831.4/s at 1,024 clients, p99 127.0 ms.
Failed more than 1% (not a peak): 4,096 clients: 19,416.1/s answered, failed 8.7% (55,854 × 429 wow.command.busy). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 346.4 | 2.58 | 6.53 | 10,393 | 0 | 0.15 | 0.03 | 0.36 / 0.42 | 2.2 | mongo 0.33, kafka 0.25 | 19.8 |  |
| 4 | 1,498.6 | 2.21 | 6.50 | 44,957 | 0 | 0.19 | 0.05 | 0.35 / 0.52 | 3.6 | mongo 0.86, kafka 0.35 | 13.0 |  |
| 16 | 3,903.8 | 3.68 | 9.28 | 117,115 | 0 | 0.52 | 0.11 | 0.33 / 0.55 | 8.2 | mongo 1.80, kafka 0.44 | 9.3 |  |
| 64 | 8,359.4 | 6.94 | 15.62 | 250,782 | 0 | 0.90 | 0.16 | 0.29 / 0.35 | 11.4 | mongo 2.44, kafka 0.47 | 22.6 |  |
| 256 | 14,499.9 | 17.15 | 31.87 | 434,996 | 0 | 1.24 | 0.20 | 0.32 / 0.36 | 14.0 | mongo 3.58, kafka 0.48 | 28.4 |  |
| 1,024 | 18,831.4 | 41.47 | 126.97 | 564,942 | 0 | 1.47 | 0.23 | 0.35 / 0.43 | 15.3 | mongo 4.50, kafka 0.43 | 35.3 |  |
| 4,096 | 19,416.1 | 111.10 | 622.59 | 582,483 | 55,854 × http-429-wow.command.busy | 1.67 | 0.23 | 0.34 / 0.41 | 15.1 | – | 47.7 |  |

Load averages before: 22.46 31.38 24.17; after: 50.18 32.77 25.86.
