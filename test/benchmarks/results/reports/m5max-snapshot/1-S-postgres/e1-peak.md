Peak 35,786.9/s at 1,024 clients: the step at 8,192 clients failed 1.8% (12,150 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 34,316.4/s at 4,096 clients, p99 199.7 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 21,831.6/s answered, failed 1.8% (12,150 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 547.4 | 4.2 | 0.00% |  |
| e1-sweep | 4 | 2,251.3 | 5.8 | 0.00% |  |
| e1-sweep | 16 | 6,250.8 | 6.1 | 0.00% |  |
| e1-sweep | 64 | 10,920.0 | 13.8 | 0.00% |  |
| e1-sweep | 256 | 23,200.1 | 19.3 | 0.00% |  |
| e1-sweep | 1,024 | 35,786.9 | 53.8 | 0.00% |  |
| e1-sweep | 4,096 | 34,316.4 | 199.7 | 0.00% |  |
| e1-top | 4,096 | 34,334.8 | 217.1 | 0.00% |  |
| e1-top | 8,192 | 21,831.6 | 471.0 | 1.82% |  |
