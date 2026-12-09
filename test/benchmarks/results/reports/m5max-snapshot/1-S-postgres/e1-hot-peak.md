Peak 10,295.7/s at 1,024 clients: the step at 4,096 clients failed 46.9% (548,970 × 429 wow.command.busy), which ends a sweep; a step that fails more than 1% is not a peak.
Noise band 3.0% (the larger of 3% and the difference between two runs of one concurrency that failed 1% or less).
Sustainable (the highest step with a p99 of 200 ms or less and no error): 10,085.1/s at 256 clients, p99 155.6 ms.
Failed more than 1% (not a peak): 4,096 clients (e1-hot-sweep): 20,740.4/s answered, failed 46.9% (548,970 × 429 wow.command.busy).

| Measurement | Clients | Throughput (/s) | p99 (ms) | Failed | Generator-bound |
| --- | ---: | ---: | ---: | ---: | --- |
| e1-hot-sweep | 1 | 951.4 | 3.1 | 0.00% |  |
| e1-hot-sweep | 4 | 1,816.9 | 8.3 | 0.00% |  |
| e1-hot-sweep | 16 | 4,969.0 | 8.1 | 0.00% |  |
| e1-hot-sweep | 64 | 7,843.2 | 23.6 | 0.00% |  |
| e1-hot-sweep | 256 | 10,085.1 | 155.6 | 0.00% |  |
| e1-hot-sweep | 1,024 | 10,295.7 | 413.7 | 0.00% |  |
| e1-hot-sweep | 4,096 | 20,740.4 | 1482.8 | 46.87% |  |
