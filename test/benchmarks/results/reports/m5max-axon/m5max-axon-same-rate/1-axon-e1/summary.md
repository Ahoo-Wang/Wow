# m5max-axon-same-rate-1-axon-e1: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 16, settleSeconds 4, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/1-axon-up.

Open loop at 3600.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 3349.3/s | 133970 | 10030 | 1.3 ms | 835.6 ms | 966.7 ms | 1130.5 ms | 1609.8 ms | 1163.3 ms |

Errors: {generator-overload=10030}

Mode: clean.

Load generator: 0.64 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.96 | not read in clean mode (1574 MB at the end) | not read in clean mode (951 MB at the end) | 20 | 0.481 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 50.2% | not read in clean mode | 304 MiB at the end, peak 449 MiB |

Store operations, postgres (seconds -4.018 to 40.352): {epoch=44.37020015716553, xact_commit=232329, xact_rollback=0, tup_inserted=147842, tup_updated=1764, tup_deleted=6, tup_fetched=347141, tup_returned=695167, blks_read=41, blks_hit=3291740, wal_records=756647, wal_fpi=0, wal_bytes=97266126, wal_buffers_full=0, wal_write=69233, wal_sync=69233, wal_write_time=286.04200000000003, wal_sync_time=42063.943999999996, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=1, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
