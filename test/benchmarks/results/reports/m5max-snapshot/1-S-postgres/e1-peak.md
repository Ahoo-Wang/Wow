Peak 37,677.5/s at 1,024 clients: 8,192 clients answered 20,565.5/s, -45.4% on the best step below it, within the band or a fall.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 37,471.8/s at 4,096 clients, p99 197.6 ms.
Failed more than 1% (not a peak): none.

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-sweep | 1 | 1,148.9 | 1.7 | 0.00% |  |
| e1-sweep | 4 | 1,654.5 | 7.6 | 0.00% |  |
| e1-sweep | 16 | 3,868.0 | 11.5 | 0.00% |  |
| e1-sweep | 64 | 8,863.9 | 19.8 | 0.00% |  |
| e1-sweep | 256 | 23,597.8 | 20.0 | 0.00% |  |
| e1-sweep | 1,024 | 37,677.5 | 49.4 | 0.00% |  |
| e1-sweep | 4,096 | 36,409.0 | 202.8 | 0.00% |  |
| e1-top | 4,096 | 37,471.8 | 197.6 | 0.00% |  |
| e1-top | 8,192 | 20,565.5 | 477.2 | 0.48% |  |
