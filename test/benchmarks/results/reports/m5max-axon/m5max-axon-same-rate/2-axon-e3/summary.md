# m5max-axon-same-rate-2-axon-e3: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 16, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/2-axon-up.

Open loop at 1100.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1100.0/s | 44000 | 0 | 2.9 ms | 958.5 ms | 1269.8 ms | 1441.8 ms | 1561.3 ms | 1499.1 ms |

Mode: clean.

Load generator: 0.19 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.92 | not read in clean mode (1571 MB at the end) | not read in clean mode (817 MB at the end) | 25 | 0.503 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 60.1% | not read in clean mode | 584 MiB at the end, peak 585 MiB |

Store operations, postgres (seconds -3.728 to 40.196): {epoch=43.92337512969971, xact_commit=243994, xact_rollback=0, tup_inserted=191900, tup_updated=103198, tup_deleted=6, tup_fetched=486226, tup_returned=1839341, blks_read=0, blks_hit=4385531, wal_records=1043416, wal_fpi=0, wal_bytes=149274691, wal_buffers_full=0, wal_write=73220, wal_sync=73220, wal_write_time=290.71899999999994, wal_sync_time=39862.354999999996, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=2, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
