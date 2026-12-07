Peak 14,040.0/s at 1,024 clients: the step at 4,096 clients failed 14.5% (84,922 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 13,643.2/s at 256 clients, p99 42.5 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 16,733.7/s answered, failed 14.5% (84,922 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 362.7 | 6.1 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,112.2 | 9.5 | 0.00% |  |
| e1-zipf-sweep | 16 | 2,960.2 | 14.5 | 0.00% |  |
| e1-zipf-sweep | 64 | 7,404.8 | 21.0 | 0.00% |  |
| e1-zipf-sweep | 256 | 13,643.2 | 42.5 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 14,040.0 | 460.8 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 16,733.7 | 1876.0 | 14.47% |  |
