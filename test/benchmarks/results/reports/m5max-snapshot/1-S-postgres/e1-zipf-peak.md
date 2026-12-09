Peak 18,694.6/s at 256 clients: the step at 4,096 clients failed 14.7% (126,740 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,694.6/s at 256 clients, p99 35.3 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 24,514.9/s answered, failed 14.7% (126,740 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 1,048.3 | 2.5 | 0.00% |  |
| e1-zipf-sweep | 4 | 2,145.5 | 6.1 | 0.00% |  |
| e1-zipf-sweep | 16 | 3,617.6 | 14.2 | 0.00% |  |
| e1-zipf-sweep | 64 | 10,769.2 | 15.9 | 0.00% |  |
| e1-zipf-sweep | 256 | 18,694.6 | 35.3 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 18,514.6 | 350.2 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 24,514.9 | 1556.5 | 14.70% |  |
