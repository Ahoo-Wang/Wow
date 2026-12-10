# 1-S-postgres/e3-sweep: E3 (uniform), 1 node(s) on postgres

Peak 9,023.6/s at 1,024 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,946.7/s at 256 clients, p99 53.2 ms.
Failed more than 1% (not a peak): 4,096 clients: 6,593.0/s answered, failed 70.3% (465,984 × 429 wow.command.busy, 2,294 × 504 wow.wait.timeout).

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | 499.8 | 1.90 | 4.42 | 14,995 | 0 | 0.13 | 0.02 | 0.43 / 0.47 | 3.0 | postgres 0.36, kafka 0.26 | 13.7 |  |
| 4 | 974.2 | 3.63 | 13.63 | 29,225 | 0 | 0.13 | 0.07 | 0.25 / 0.30 | 4.4 | postgres 0.66, kafka 0.34 | 10.7 |  |
| 16 | 1,394.2 | 9.47 | 35.07 | 41,825 | 0 | 0.20 | 0.04 | 0.34 / 0.46 | 3.0 | postgres 0.60, kafka 0.32 | 11.6 |  |
| 64 | 5,373.3 | 11.39 | 21.25 | 161,200 | 0 | 0.62 | 0.11 | 0.27 / 0.38 | 6.7 | postgres 1.22, kafka 0.39 | 11.3 |  |
| 256 | 8,946.7 | 27.65 | 53.25 | 268,402 | 0 | 0.88 | 0.12 | 0.27 / 0.30 | 8.2 | postgres 1.49, kafka 0.37 | 12.2 |  |
| 1,024 | 9,023.6 | 86.02 | 737.28 | 270,709 | 0 | 0.70 | 0.17 | 0.28 / 0.33 | 7.5 | postgres 1.45, kafka 0.37 | 13.7 |  |
| 4,096 | 6,593.0 | 292.86 | 3227.65 | 197,789 | 465,984 × http-429-wow.command.busy, 2,294 × http-504-wow.wait.timeout | 1.72 | 0.11 | 0.40 / 0.53 | 6.9 | – | 15.4 |  |

Load averages before: 15.93 11.18 6.13; after: 13.04 11.63 7.65.
