Peak 14,709.1/s at 256 clients: the step at 8,192 clients failed 68.2% (610,271 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 14,709.1/s at 256 clients, p99 31.5 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 9,494.6/s answered, failed 68.2% (610,271 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 465.0 | 4.9 | 0.00% |  |
| e1-sweep | 4 | 1,395.3 | 7.4 | 0.00% |  |
| e1-sweep | 16 | 3,796.9 | 10.0 | 0.00% |  |
| e1-sweep | 64 | 7,739.3 | 18.6 | 0.00% |  |
| e1-sweep | 256 | 14,709.1 | 31.5 | 0.00% |  |
| e1-sweep | 1,024 | 11,084.3 | 329.7 | 0.00% |  |
| e1-sweep | 4,096 | 12,488.0 | 634.9 | 0.00% |  |
| e1-top | 4,096 | 12,474.7 | 630.8 | 0.00% |  |
| e1-top | 8,192 | 9,494.6 | 2072.6 | 68.18% |  |
