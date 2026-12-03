Peak 9,311.3/s at 256 clients: the step at 4,096 clients failed 49.4% (611,662 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 9,311.3/s at 256 clients, p99 82.4 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 20,867.2/s answered, failed 49.4% (611,662 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 363.4 | 6.0 | 0.00% |  |
| e1-hot-sweep | 4 | 1,193.2 | 8.4 | 0.00% |  |
| e1-hot-sweep | 16 | 3,230.7 | 12.4 | 0.00% |  |
| e1-hot-sweep | 64 | 7,816.3 | 19.1 | 0.00% |  |
| e1-hot-sweep | 256 | 9,311.3 | 82.4 | 0.00% |  |
| e1-hot-sweep | 1,024 | 8,769.4 | 481.3 | 0.00% |  |
| e1-hot-sweep | 4,096 | 20,867.2 | 3670.0 | 49.42% |  |
