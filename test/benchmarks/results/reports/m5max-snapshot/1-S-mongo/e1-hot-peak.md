Peak 9,835.4/s at 256 clients: the step at 4,096 clients failed 47.3% (503,703 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 9,835.4/s at 256 clients, p99 65.0 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 18,741.9/s answered, failed 47.3% (503,703 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 413.1 | 5.9 | 0.00% |  |
| e1-hot-sweep | 4 | 1,073.2 | 9.8 | 0.00% |  |
| e1-hot-sweep | 16 | 3,400.1 | 12.0 | 0.00% |  |
| e1-hot-sweep | 64 | 7,853.8 | 19.1 | 0.00% |  |
| e1-hot-sweep | 256 | 9,835.4 | 65.0 | 0.00% |  |
| e1-hot-sweep | 1,024 | 9,145.9 | 358.4 | 0.00% |  |
| e1-hot-sweep | 4,096 | 18,741.9 | 1040.4 | 47.25% |  |
