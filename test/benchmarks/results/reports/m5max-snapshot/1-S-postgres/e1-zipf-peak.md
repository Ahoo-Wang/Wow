Peak 17,561.9/s at 256 clients: the step at 4,096 clients failed 14.4% (111,931 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 17,561.9/s at 256 clients, p99 36.6 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 22,198.3/s answered, failed 14.4% (111,931 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 1,120.4 | 1.6 | 0.00% |  |
| e1-zipf-sweep | 4 | 2,106.3 | 6.1 | 0.00% |  |
| e1-zipf-sweep | 16 | 3,137.3 | 15.6 | 0.00% |  |
| e1-zipf-sweep | 64 | 8,884.7 | 19.6 | 0.00% |  |
| e1-zipf-sweep | 256 | 17,561.9 | 36.6 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 17,293.4 | 362.5 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 22,198.3 | 1630.2 | 14.39% |  |
