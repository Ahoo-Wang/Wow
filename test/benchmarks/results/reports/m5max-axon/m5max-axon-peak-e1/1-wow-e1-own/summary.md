# m5max-axon-peak-1-wow-e1-own: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 9, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e1/1-wow-up.

Open loop at 22932.9/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 22174.0/s | 886958 | 30358 | 11.3 ms | 69.6 ms | 164.9 ms | 202.8 ms | 239.7 ms | 202.8 ms |

Errors: {generator-overload=30358}

Mode: clean.

Load generator: 2.88 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.65 | not read in clean mode (1522 MB at the end) | not read in clean mode (782 MB at the end) | 161 | 0.438 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 128.2% | not read in clean mode | 2667 MiB at the end, peak 5647 MiB |

Store operations, postgres (seconds -4.098 to 40.702): {epoch=44.800363063812256, xact_commit=76356, xact_rollback=0, tup_inserted=984930, tup_updated=1382136, tup_deleted=0, tup_fetched=2749513, tup_returned=2778617, blks_read=286022, blks_hit=23051033, wal_records=6974499, wal_fpi=61770, wal_bytes=1152083783, wal_buffers_full=0, wal_write=24509, wal_sync=24509, wal_write_time=362.5880000000002, wal_sync_time=25825.369000000006, checkpoint_buffers=4780, bgwriter_buffers=21900, checkpoints_timed=0, checkpoints_requested=1, autovacuums=0, autoanalyzes=0}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
