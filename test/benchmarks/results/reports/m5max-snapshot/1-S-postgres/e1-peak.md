Peak 40,793.0/s at 1,024 clients: the step at 8,192 clients failed 3.2% (21,743 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 38,888.5/s at 4,096 clients, p99 198.7 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 21,879.5/s answered, failed 3.2% (21,743 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 1,046.0 | 2.9 | 0.00% |  |
| e1-sweep | 4 | 1,979.9 | 7.3 | 0.00% |  |
| e1-sweep | 16 | 6,470.7 | 5.8 | 0.00% |  |
| e1-sweep | 64 | 9,781.5 | 16.9 | 0.00% |  |
| e1-sweep | 256 | 24,107.7 | 20.5 | 0.00% |  |
| e1-sweep | 1,024 | 40,793.0 | 44.8 | 0.00% |  |
| e1-sweep | 4,096 | 38,888.5 | 198.7 | 0.00% |  |
| e1-top | 4,096 | 38,737.9 | 188.4 | 0.00% |  |
| e1-top | 8,192 | 21,879.5 | 503.8 | 3.21% |  |
