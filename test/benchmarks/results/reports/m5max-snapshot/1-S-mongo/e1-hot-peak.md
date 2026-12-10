Peak 10,332.7/s at 256 clients: the step at 4,096 clients failed 47.1% (514,265 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,332.7/s at 256 clients, p99 59.1 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 19,223.4/s answered, failed 47.1% (514,265 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 443.4 | 6.0 | 0.00% |  |
| e1-hot-sweep | 4 | 1,060.4 | 10.3 | 0.00% |  |
| e1-hot-sweep | 16 | 2,845.6 | 14.5 | 0.00% |  |
| e1-hot-sweep | 64 | 7,789.7 | 19.1 | 0.00% |  |
| e1-hot-sweep | 256 | 10,332.7 | 59.1 | 0.00% |  |
| e1-hot-sweep | 1,024 | 10,270.7 | 303.1 | 0.00% |  |
| e1-hot-sweep | 4,096 | 19,223.4 | 1187.8 | 47.14% |  |
