## cold-mongo@1M

A million accounts on MongoDB, uniform keys, so the caches miss (cold): E1 writes and E4 point reads at fixed rates.

Mode: clean.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.7 ms | 6.2 ms | 7.8 ms | n/a | 22.5 ms | 0.38 cores | kafka 23% · mongo 33% | 0.10 of 18 | server 0.38 | 4.67 | 315.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.02 ms/sync, 1.65 ms/write | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 1.1 ms | 1.4 ms | 1.9 ms | n/a | 7.0 ms | 0.17 cores | kafka 23% · mongo 21% | 0.11 of 18 | kafka 0.23 | 1.23 | 80.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 2.21 ms/sync, 4.04 ms/write | - |

