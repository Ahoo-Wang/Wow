Peak 28,406.1/s at 4,096 clients: 8,192 clients answered 18,385.3/s, -35.3% on the best step below it, within the band or a fall.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 27,929.6/s at 1,024 clients, p99 74.8 ms.
Failed more than 1% (not a peak): none.

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 508.4 | 5.6 | 0.00% |  |
| e1-sweep | 4 | 1,555.3 | 6.8 | 0.00% |  |
| e1-sweep | 16 | 4,000.1 | 9.8 | 0.00% |  |
| e1-sweep | 64 | 8,744.3 | 16.5 | 0.00% |  |
| e1-sweep | 256 | 16,368.3 | 28.7 | 0.00% |  |
| e1-sweep | 1,024 | 27,929.6 | 74.8 | 0.00% |  |
| e1-sweep | 4,096 | 28,406.1 | 331.8 | 0.00% |  |
| e1-top | 4,096 | 27,652.5 | 346.1 | 0.00% |  |
| e1-top | 8,192 | 18,385.3 | 520.2 | 0.19% |  |
