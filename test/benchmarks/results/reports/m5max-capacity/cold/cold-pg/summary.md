## cold-pg@1M

A million accounts on PostgreSQL, as cold-mongo.

Mode: clean.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.7 ms | 5.0 ms | 7.0 ms | n/a | 33.5 ms | 0.38 cores | kafka 27% · postgres 23% | 0.12 of 18 | server 0.38 | 4.38 | 150.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 3, PostgreSQL autoanalyzes 3 | 1.25 ms/sync | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.9 ms | 1.1 ms | 1.6 ms | n/a | 18.4 ms | 0.15 cores | kafka 23% · postgres 7% | 0.10 of 18 | kafka 0.23 | 0.89 | 42.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 3, PostgreSQL autoanalyzes 3 | 2.71 ms/sync | - |

