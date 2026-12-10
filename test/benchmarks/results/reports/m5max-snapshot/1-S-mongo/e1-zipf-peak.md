Peak 15,722.9/s at 1,024 clients: the step at 4,096 clients failed 14.7% (95,420 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (1,024 clients passed the 14,539.0/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,539.0/s at 256 clients, p99 40.4 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 18,425.1/s answered, failed 14.7% (95,420 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 483.8 | 5.7 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,309.6 | 8.4 | 0.00% |  |
| e1-zipf-sweep | 16 | 3,593.3 | 11.6 | 0.00% |  |
| e1-zipf-sweep | 64 | 8,179.5 | 19.3 | 0.00% |  |
| e1-zipf-sweep | 256 | 14,539.0 | 40.4 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 15,722.9 | 407.6 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 18,425.1 | 1753.1 | 14.72% |  |
