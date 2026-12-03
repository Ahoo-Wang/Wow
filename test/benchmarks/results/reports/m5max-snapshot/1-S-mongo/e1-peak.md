Peak 23,903.0/s at 4,096 clients: the step at 8,192 clients failed 5.9% (35,073 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (4,096 clients passed the 22,187.6/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 22,187.6/s at 1,024 clients, p99 86.5 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 18,491.9/s answered, failed 5.9% (35,073 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 376.0 | 5.2 | 0.00% |  |
| e1-sweep | 4 | 1,490.5 | 6.8 | 0.00% |  |
| e1-sweep | 16 | 3,954.3 | 9.5 | 0.00% |  |
| e1-sweep | 64 | 8,590.6 | 15.8 | 0.00% |  |
| e1-sweep | 256 | 15,288.4 | 31.0 | 0.00% |  |
| e1-sweep | 1,024 | 22,187.6 | 86.5 | 0.00% |  |
| e1-sweep | 4,096 | 23,903.0 | 380.9 | 0.00% |  |
| e1-top | 4,096 | 23,864.8 | 598.0 | 0.00% |  |
| e1-top | 8,192 | 18,491.9 | 618.5 | 5.95% |  |
