# m5max-axon-same-rate-2-wow-e1: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/2-wow-up.

Open loop at 3600.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 3600.0/s | 144000 | 0 | 4.1 ms | 44.8 ms | 100.9 ms | 116.7 ms | 139.2 ms | 120.8 ms |

Mode: clean.

Load generator: 0.60 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.02 | not read in clean mode (1299 MB at the end) | not read in clean mode (321 MB at the end) | 20 | 0.070 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 51.7% | not read in clean mode | 815 MiB at the end, peak 1003 MiB |

Store operations, postgres (seconds -3.514 to 40.2): {epoch=43.71370601654053, xact_commit=121962, xact_rollback=0, tup_inserted=157528, tup_updated=325772, tup_deleted=6, tup_fetched=584333, tup_returned=678314, blks_read=19, blks_hit=4108970, wal_records=1485552, wal_fpi=3, wal_bytes=177927648, wal_buffers_full=0, wal_write=38903, wal_sync=38903, wal_write_time=170.83200000000002, wal_sync_time=41996.50199999999, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
