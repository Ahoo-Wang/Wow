Peak 18,299.3/s at 256 clients: the step at 4,096 clients failed 14.7% (118,158 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 18,299.3/s at 256 clients, p99 34.6 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-zipf-sweep): 22,811.0/s answered, failed 14.7% (118,158 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-zipf-sweep | 1 | 904.0 | 3.1 | 0.00% |  |
| e1-zipf-sweep | 4 | 1,996.9 | 6.4 | 0.00% |  |
| e1-zipf-sweep | 16 | 4,304.7 | 12.2 | 0.00% |  |
| e1-zipf-sweep | 64 | 8,565.8 | 20.7 | 0.00% |  |
| e1-zipf-sweep | 256 | 18,299.3 | 34.6 | 0.00% |  |
| e1-zipf-sweep | 1,024 | 18,209.8 | 346.1 | 0.00% |  |
| e1-zipf-sweep | 4,096 | 22,811.0 | 1736.7 | 14.72% |  |
