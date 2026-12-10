# 1-S-mongo/e3-sweep: E3 (uniform), 1 node(s) on mongo

Peak 9,143.4/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 6,496.1/s at 256 clients, p99 78.3 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,664.9/s answered, failed 67.4% (411,774 × 429 wow.command.busy, 1,848 × 504 wow.wait.timeout). The throughput was still rising when the failures began.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 223.2 | 4.00 | 8.96 | 6,695 | 0 | 0.14 | 0.04 | 0.44 / 0.52 | 2.2 | mongo 0.43, kafka 0.24 | 13.6 |  |
| 4 | 585.9 | 6.40 | 14.27 | 17,576 | 0 | 0.13 | 0.03 | 0.39 / 0.52 | 3.5 | mongo 0.72, kafka 0.26 | 8.8 |  |
| 16 | 1,584.5 | 9.34 | 21.76 | 47,536 | 0 | 0.21 | 0.04 | 0.37 / 0.37 | 3.7 | mongo 1.14, kafka 0.28 | 7.9 |  |
| 64 | 3,031.5 | 18.30 | 124.42 | 90,946 | 0 | 0.31 | 0.04 | 0.39 / 0.46 | 5.6 | mongo 1.90, kafka 0.30 | 9.7 |  |
| 256 | 6,496.1 | 37.38 | 78.33 | 194,883 | 0 | 0.65 | 0.09 | 0.27 / 0.28 | 8.6 | mongo 3.89, kafka 0.37 | 14.6 |  |
| 1,024 | 9,143.4 | 105.47 | 242.69 | 274,301 | 0 | 0.66 | 0.15 | 0.28 / 0.31 | 9.8 | mongo 4.52, kafka 0.38 | 15.4 |  |
| 4,096 | 6,664.9 | 352.25 | 5341.18 | 199,948 | 411,774 × http-429-wow.command.busy, 1,848 × http-504-wow.wait.timeout | 1.44 | 0.18 | 0.34 / 0.42 | 11.3 | – | 15.4 |  |

Load averages before: 15.47 13.60 10.69; after: 14.84 12.80 10.92.
