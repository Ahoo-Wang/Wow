# m5max-axon-peak-2-axon-e1-own: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 16, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e1/2-axon-up.

Open loop at 3563.5/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 3339.8/s | 133591 | 8949 | 1.4 ms | 806.9 ms | 917.5 ms | 1089.5 ms | 1495.4 ms | 1105.9 ms |

Errors: {generator-overload=8949}

Mode: clean.

Load generator: 0.70 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.91 | not read in clean mode (1612 MB at the end) | not read in clean mode (435 MB at the end) | 23 | 0.276 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 50.6% | not read in clean mode | 783 MiB at the end, peak 1169 MiB |

Store operations, postgres (seconds -4.6 to 40.21): {epoch=44.80979514122009, xact_commit=215608, xact_rollback=0, tup_inserted=146690, tup_updated=2454, tup_deleted=6, tup_fetched=348770, tup_returned=648891, blks_read=18684, blks_hit=3110602, wal_records=745403, wal_fpi=0, wal_bytes=96734677, wal_buffers_full=0, wal_write=61743, wal_sync=61743, wal_write_time=282.3929999999996, wal_sync_time=42166.60200000001, checkpoint_buffers=0, bgwriter_buffers=10969, checkpoints_timed=0, checkpoints_requested=0, autovacuums=0, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
