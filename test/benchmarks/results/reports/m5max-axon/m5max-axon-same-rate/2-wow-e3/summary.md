# m5max-axon-same-rate-2-wow-e3: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/2-wow-up.

Open loop at 1100.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1100.0/s | 44000 | 0 | 3.4 ms | 11.3 ms | 30.6 ms | 135.2 ms | 165.6 ms | 155.6 ms |

Mode: clean.

Load generator: 0.18 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.24 | not read in clean mode (1327 MB at the end) | not read in clean mode (248 MB at the end) | 18 | 0.061 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 65.2% | not read in clean mode | 1093 MiB at the end, peak 1096 MiB |

Store operations, postgres (seconds -3.973 to 40.186): {epoch=44.15845608711243, xact_commit=200302, xact_rollback=0, tup_inserted=146362, tup_updated=314783, tup_deleted=7, tup_fetched=530604, tup_returned=619343, blks_read=0, blks_hit=4094844, wal_records=1449185, wal_fpi=0, wal_bytes=196600785, wal_buffers_full=0, wal_write=74895, wal_sync=74895, wal_write_time=255.09099999999995, wal_sync_time=41867.038, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=4, autoanalyzes=5}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
