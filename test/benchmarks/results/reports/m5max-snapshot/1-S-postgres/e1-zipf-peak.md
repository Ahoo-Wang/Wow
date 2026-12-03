Peak 17,406.2/s at 256 clients: the step at 4,096 clients failed 14.3% (104,008 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 17,406.2/s at 256 clients, p99 32.1 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 20,776.3/s answered, failed 14.3% (104,008 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 1,051.2 | 3.0 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,189.2 | 9.7 | 0.00% |  |
| e1-zipf-sweep | 16 | 3,188.3 | 14.6 | 0.00% |  |
| e1-zipf-sweep | 64 | 11,427.2 | 13.8 | 0.00% |  |
| e1-zipf-sweep | 256 | 17,406.2 | 32.1 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 17,385.0 | 401.4 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 20,776.3 | 1638.4 | 14.30% |  |
