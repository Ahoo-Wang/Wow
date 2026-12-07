## cold-pg@1M

A million accounts on PostgreSQL, as cold-mongo.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build 385f3accbf

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 1.5 ms | 3.6 ms | 6.2 ms | n/a | 72.2 ms | 0.29 cores | kafka 45% · postgres 18% | 0.12 of 1 | kafka 0.45 | 4.57 | 127.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.5 ms | 1.6 ms | 3.2 ms | n/a | 10.9 ms | 0.15 cores | kafka 44% · postgres 7% | 0.14 of 1 | kafka 0.44 | 1.33 | 37.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

