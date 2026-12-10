Peak 18,145.0/s at 1,024 clients: the step at 4,096 clients failed 14.8% (121,758 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,069.0/s at 256 clients, p99 31.7 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 23,392.1/s answered, failed 14.8% (121,758 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 1,057.3 | 1.8 | 0.00% |  |
| e1-zipf-sweep | 4 | 2,087.0 | 6.1 | 0.00% |  |
| e1-zipf-sweep | 16 | 5,077.3 | 9.0 | 0.00% |  |
| e1-zipf-sweep | 64 | 10,794.8 | 14.9 | 0.00% |  |
| e1-zipf-sweep | 256 | 18,069.0 | 31.7 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 18,145.0 | 333.8 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 23,392.1 | 1613.8 | 14.79% |  |
