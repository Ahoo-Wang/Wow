Peak 11,124.2/s at 256 clients: the step at 4,096 clients failed 47.1% (545,353 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 11,124.2/s at 256 clients, p99 69.1 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 20,422.2/s answered, failed 47.1% (545,353 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 1,009.9 | 2.3 | 0.00% |  |
| e1-hot-sweep | 4 | 1,995.9 | 5.7 | 0.00% |  |
| e1-hot-sweep | 16 | 3,162.5 | 15.6 | 0.00% |  |
| e1-hot-sweep | 64 | 8,619.9 | 19.6 | 0.00% |  |
| e1-hot-sweep | 256 | 11,124.2 | 69.1 | 0.00% |  |
| e1-hot-sweep | 1,024 | 8,917.1 | 532.5 | 0.00% |  |
| e1-hot-sweep | 4,096 | 20,422.2 | 1507.3 | 47.09% |  |
