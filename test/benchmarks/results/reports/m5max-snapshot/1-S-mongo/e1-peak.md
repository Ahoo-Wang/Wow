Peak 14,022.2/s at 256 clients: the step at 8,192 clients failed 65.6% (515,370 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,022.2/s at 256 clients, p99 34.6 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 9,021.3/s answered, failed 65.6% (515,370 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 400.6 | 5.9 | 0.00% |  |
| e1-sweep | 4 | 1,252.8 | 8.2 | 0.00% |  |
| e1-sweep | 16 | 3,428.3 | 11.6 | 0.00% |  |
| e1-sweep | 64 | 7,375.6 | 21.5 | 0.00% |  |
| e1-sweep | 256 | 14,022.2 | 34.6 | 0.00% |  |
| e1-sweep | 1,024 | 10,454.2 | 337.9 | 0.00% |  |
| e1-sweep | 4,096 | 11,645.5 | 671.7 | 0.00% |  |
| e1-top | 4,096 | 11,400.1 | 684.0 | 0.00% |  |
| e1-top | 8,192 | 9,021.3 | 1130.5 | 65.57% |  |
