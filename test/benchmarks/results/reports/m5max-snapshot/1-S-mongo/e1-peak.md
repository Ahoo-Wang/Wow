Peak 28,764.4/s at 4,096 clients: 8,192 clients answered 18,442.9/s, -35.9% on the best step below it, within the band or a fall.
Noise band 4.1% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 27,726.5/s at 1,024 clients, p99 91.1 ms.
Failed more than 1% (not a peak): none.

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 490.8 | 5.7 | 0.00% |  |
| e1-sweep | 4 | 1,480.1 | 7.2 | 0.00% |  |
| e1-sweep | 16 | 3,881.8 | 10.5 | 0.00% |  |
| e1-sweep | 64 | 7,915.4 | 18.0 | 0.00% |  |
| e1-sweep | 256 | 16,498.3 | 30.2 | 0.00% |  |
| e1-sweep | 1,024 | 27,726.5 | 91.1 | 0.00% |  |
| e1-sweep | 4,096 | 28,764.4 | 309.2 | 0.00% |  |
| e1-top | 4,096 | 27,597.1 | 356.4 | 0.00% |  |
| e1-top | 8,192 | 18,442.9 | 518.1 | 0.00% |  |
