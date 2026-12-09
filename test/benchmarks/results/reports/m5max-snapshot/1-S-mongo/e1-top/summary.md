# 1-S-mongo/e1-top: E1 (uniform), 1 node(s) on mongo

Peak 27,652.5/s at 4,096 clients.
Sustainable (the highest step with a p99 of 200 ms or less and no error): none.
Failed more than 1% (not a peak): none.

Generator cores are the load generator's, of the 18 processors it had; Generator thread is its busiest thread's, in cores. A step is generator-bound at 80% of the processors or 0.9 of a core for one thread. Other CPU is the processes that are not the benchmark's, in cores, mean / max over the step's window; a step is disturbed at 2 cores on average or a foreign container at 0.5. Host CPU is every process's, OrbStack's VM among them, mean cores. Containers is each of the benchmark's containers' CPU over the step's window, mean cores (its cgroup's).

| Clients | Throughput (/s) | p50 (ms) | p99 (ms) | OK | Errors | Generator cores | Generator thread | Other CPU | Host CPU | Containers | Load (1 min, max) | |
| ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 4,096 | 27,652.5 | 138.24 | 346.11 | 829,574 | 0 | 1.97 | 0.29 | 0.36 / 0.41 | 13.1 | mongo 4.28, kafka 0.37 | 28.0 |  |
| 8,192 | 18,385.3 | 446.46 | 520.19 | 551,559 | 1,052 × http-429-wow.command.busy | 1.87 | 0.17 | 0.32 / 0.33 | 10.8 | – | 29.7 |  |

Load averages before: 26.64 16.17 11.29; after: 23.41 18.05 12.51.
