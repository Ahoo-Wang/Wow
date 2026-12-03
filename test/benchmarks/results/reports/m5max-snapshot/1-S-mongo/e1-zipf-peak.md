Peak 14,312.2/s at 1,024 clients: the step at 4,096 clients failed 14.6% (87,450 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (1,024 clients passed the 13,636.3/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 13,636.3/s at 256 clients, p99 44.3 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 17,106.0/s answered, failed 14.6% (87,450 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 353.3 | 6.1 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,327.5 | 7.9 | 0.00% |  |
| e1-zipf-sweep | 16 | 2,368.2 | 19.1 | 0.00% |  |
| e1-zipf-sweep | 64 | 7,588.5 | 20.0 | 0.00% |  |
| e1-zipf-sweep | 256 | 13,636.3 | 44.3 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 14,312.2 | 460.8 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 17,106.0 | 1892.4 | 14.56% |  |
