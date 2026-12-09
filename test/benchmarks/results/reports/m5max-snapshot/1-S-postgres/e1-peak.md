Peak 39,220.2/s at 1,024 clients: the step at 8,192 clients failed 3.4% (22,255 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 39,220.2/s at 1,024 clients, p99 47.9 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 20,884.9/s answered, failed 3.4% (22,255 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 1,019.2 | 2.8 | 0.00% |  |
| e1-sweep | 4 | 2,148.5 | 6.5 | 0.00% |  |
| e1-sweep | 16 | 5,891.9 | 8.0 | 0.00% |  |
| e1-sweep | 64 | 9,328.7 | 17.9 | 0.00% |  |
| e1-sweep | 256 | 24,152.9 | 18.9 | 0.00% |  |
| e1-sweep | 1,024 | 39,220.2 | 47.9 | 0.00% |  |
| e1-sweep | 4,096 | 37,432.3 | 228.4 | 0.00% |  |
| e1-top | 4,096 | 37,600.2 | 215.0 | 0.00% |  |
| e1-top | 8,192 | 20,884.9 | 548.9 | 3.43% |  |
