Peak 14,921.7/s at 1,024 clients: the step at 4,096 clients failed 14.9% (91,534 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (1,024 clients passed the 14,243.3/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,243.3/s at 256 clients, p99 42.5 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 17,494.9/s answered, failed 14.9% (91,534 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 412.2 | 5.1 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,221.2 | 8.4 | 0.00% |  |
| e1-zipf-sweep | 16 | 2,821.4 | 14.8 | 0.00% |  |
| e1-zipf-sweep | 64 | 8,033.8 | 18.8 | 0.00% |  |
| e1-zipf-sweep | 256 | 14,243.3 | 42.5 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 14,921.7 | 428.0 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 17,494.9 | 1835.0 | 14.85% |  |
