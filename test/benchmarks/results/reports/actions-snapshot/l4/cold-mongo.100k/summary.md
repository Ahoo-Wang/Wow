## cold-mongo@1M

A million accounts on MongoDB, uniform keys, so the caches miss (cold): E1 writes and E4 point reads at fixed rates.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build d64fb61ad0

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.7 ms | 19.7 ms | 45.3 ms | n/a | 140.3 ms | 0.39 cores | kafka 47% · mongo 92% | 0.14 of 1 | mongo 0.92 | 8.91 | 280.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.7 ms | 2.9 ms | 5.2 ms | n/a | 23.3 ms | 0.20 cores | kafka 42% · mongo 44% | 0.15 of 1 | mongo 0.44 | 2.10 | 71.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |

