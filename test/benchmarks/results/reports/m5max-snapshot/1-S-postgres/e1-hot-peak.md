Peak 10,971.7/s at 256 clients: the step at 4,096 clients failed 47.7% (566,876 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,971.7/s at 256 clients, p99 134.1 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 20,710.3/s answered, failed 47.7% (566,876 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 1,020.5 | 2.3 | 0.00% |  |
| e1-hot-sweep | 4 | 1,948.8 | 5.8 | 0.00% |  |
| e1-hot-sweep | 16 | 3,865.3 | 13.9 | 0.00% |  |
| e1-hot-sweep | 64 | 10,503.4 | 14.1 | 0.00% |  |
| e1-hot-sweep | 256 | 10,971.7 | 134.1 | 0.00% |  |
| e1-hot-sweep | 1,024 | 9,334.1 | 454.7 | 0.00% |  |
| e1-hot-sweep | 4,096 | 20,710.3 | 1671.2 | 47.71% |  |
