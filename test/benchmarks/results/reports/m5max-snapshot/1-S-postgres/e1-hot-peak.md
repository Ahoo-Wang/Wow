Peak 11,486.1/s at 256 clients: the step at 4,096 clients failed 46.4% (486,249 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 11,486.1/s at 256 clients, p99 71.7 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 18,727.5/s answered, failed 46.4% (486,249 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 741.9 | 3.8 | 0.00% |  |
| e1-hot-sweep | 4 | 1,093.1 | 11.0 | 0.00% |  |
| e1-hot-sweep | 16 | 3,039.9 | 16.5 | 0.00% |  |
| e1-hot-sweep | 64 | 8,672.3 | 19.7 | 0.00% |  |
| e1-hot-sweep | 256 | 11,486.1 | 71.7 | 0.00% |  |
| e1-hot-sweep | 1,024 | 10,551.0 | 444.4 | 0.00% |  |
| e1-hot-sweep | 4,096 | 18,727.5 | 1212.4 | 46.39% |  |
