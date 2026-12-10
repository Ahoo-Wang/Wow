Peak 40,240.4/s at 1,024 clients: the step at 8,192 clients failed 3.5% (22,753 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 38,808.4/s at 4,096 clients, p99 189.4 ms.
Failed more than 1% (not a peak): 8,192 clients (e1-top): 21,160.6/s answered, failed 3.5% (22,753 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 989.7 | 3.0 | 0.00% |  |
| e1-sweep | 4 | 2,333.9 | 4.8 | 0.00% |  |
| e1-sweep | 16 | 6,208.7 | 6.8 | 0.00% |  |
| e1-sweep | 64 | 9,172.9 | 18.2 | 0.00% |  |
| e1-sweep | 256 | 24,554.3 | 19.2 | 0.00% |  |
| e1-sweep | 1,024 | 40,240.4 | 44.0 | 0.00% |  |
| e1-sweep | 4,096 | 38,691.8 | 210.9 | 0.00% |  |
| e1-top | 4,096 | 38,808.4 | 189.4 | 0.00% |  |
| e1-top | 8,192 | 21,160.6 | 487.4 | 3.46% |  |
