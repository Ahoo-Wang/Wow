Peak 9,204.7/s at 1,024 clients: the step at 4,096 clients failed 51.0% (324,537 × 429 wow.command.busy, 160 × 504 wow.wait.timeout), which ends a sweep; a step that fails more than 1% is not a peak; the throughput was still rising when the failures began (1,024 clients passed the 8,317.0/s below them by more than the band).
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 8,317.0/s at 256 clients, p99 119.3 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 10,412.8/s answered, failed 51.0% (324,537 × 429 wow.command.busy, 160 × 504 wow.wait.timeout).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 362.3 | 6.0 | 0.00% |  |
| e1-hot-sweep | 4 | 883.4 | 12.0 | 0.00% |  |
| e1-hot-sweep | 16 | 3,308.3 | 12.1 | 0.00% |  |
| e1-hot-sweep | 64 | 7,189.9 | 23.7 | 0.00% |  |
| e1-hot-sweep | 256 | 8,317.0 | 119.3 | 0.00% |  |
| e1-hot-sweep | 1,024 | 9,204.7 | 337.9 | 0.00% |  |
| e1-hot-sweep | 4,096 | 10,412.8 | 6225.9 | 50.97% |  |
