Peak 10,337.7/s at 1,024 clients: the step at 4,096 clients failed 52.0% (352,196 × 429 wow.command.busy, 320 × 504 wow.wait.timeout), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (1,024 clients passed the 9,727.9/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 9,727.9/s at 256 clients, p99 90.6 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 10,853.5/s answered, failed 52.0% (352,196 × 429 wow.command.busy, 320 × 504 wow.wait.timeout).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 399.0 | 5.4 | 0.00% |  |
| e1-hot-sweep | 4 | 1,171.4 | 9.0 | 0.00% |  |
| e1-hot-sweep | 16 | 3,166.7 | 13.0 | 0.00% |  |
| e1-hot-sweep | 64 | 8,117.2 | 18.3 | 0.00% |  |
| e1-hot-sweep | 256 | 9,727.9 | 90.6 | 0.00% |  |
| e1-hot-sweep | 1,024 | 10,337.7 | 245.8 | 0.00% |  |
| e1-hot-sweep | 4,096 | 10,853.5 | 6324.2 | 51.98% |  |
