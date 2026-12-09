Peak 15,803.6/s at 1,024 clients: the step at 4,096 clients failed 14.6% (93,598 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (1,024 clients passed the 14,561.2/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,561.2/s at 256 clients, p99 41.0 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 18,201.0/s answered, failed 14.6% (93,598 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 484.5 | 5.6 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,404.0 | 7.6 | 0.00% |  |
| e1-zipf-sweep | 16 | 3,544.5 | 11.7 | 0.00% |  |
| e1-zipf-sweep | 64 | 8,049.9 | 19.6 | 0.00% |  |
| e1-zipf-sweep | 256 | 14,561.2 | 41.0 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 15,803.6 | 409.6 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 18,201.0 | 1761.3 | 14.63% |  |
