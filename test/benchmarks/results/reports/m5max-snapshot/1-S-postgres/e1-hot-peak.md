Peak 12,528.2/s at 256 clients: the step at 4,096 clients failed 46.8% (523,437 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 12,528.2/s at 256 clients, p99 50.9 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 19,834.5/s answered, failed 46.8% (523,437 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 959.3 | 3.4 | 0.00% |  |
| e1-hot-sweep | 4 | 1,792.4 | 7.8 | 0.00% |  |
| e1-hot-sweep | 16 | 5,165.6 | 7.6 | 0.00% |  |
| e1-hot-sweep | 64 | 9,092.1 | 19.2 | 0.00% |  |
| e1-hot-sweep | 256 | 12,528.2 | 50.9 | 0.00% |  |
| e1-hot-sweep | 1,024 | 12,428.3 | 331.8 | 0.00% |  |
| e1-hot-sweep | 4,096 | 19,834.5 | 1450.0 | 46.80% |  |
