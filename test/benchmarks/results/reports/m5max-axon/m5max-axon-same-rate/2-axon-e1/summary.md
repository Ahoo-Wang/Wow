# m5max-axon-same-rate-2-axon-e1: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 16, settleSeconds 4, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/2-axon-up.

Open loop at 3600.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 3448.1/s | 137924 | 6076 | 1.3 ms | 720.9 ms | 827.4 ms | 954.4 ms | 1269.2 ms | 954.4 ms |

Errors: {generator-overload=6076}

Mode: clean.

Load generator: 0.67 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.98 | not read in clean mode (1557 MB at the end) | not read in clean mode (675 MB at the end) | 22 | 0.521 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 50.2% | not read in clean mode | 321 MiB at the end, peak 447 MiB |

Store operations, postgres (seconds -3.385 to 40.215): {epoch=43.59956884384155, xact_commit=226590, xact_rollback=0, tup_inserted=148849, tup_updated=1642, tup_deleted=6, tup_fetched=353627, tup_returned=670185, blks_read=41, blks_hit=3181860, wal_records=761159, wal_fpi=0, wal_bytes=98116778, wal_buffers_full=0, wal_write=66683, wal_sync=66683, wal_write_time=290.449, wal_sync_time=40970.880000000005, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=1, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
