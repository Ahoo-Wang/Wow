# m5max-axon-same-rate-1-axon-e3: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 16, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/1-axon-up.

Open loop at 1100.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1100.0/s | 44000 | 0 | 2.9 ms | 319.5 ms | 798.7 ms | 966.7 ms | 1139.6 ms | 1105.9 ms |

Mode: clean.

Load generator: 0.19 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.94 | not read in clean mode (1600 MB at the end) | not read in clean mode (518 MB at the end) | 25 | 0.518 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 61.0% | not read in clean mode | 576 MiB at the end, peak 576 MiB |

Store operations, postgres (seconds -4.142 to 40.212): {epoch=44.35338997840881, xact_commit=251385, xact_rollback=0, tup_inserted=192216, tup_updated=103791, tup_deleted=6, tup_fetched=509665, tup_returned=1854853, blks_read=1, blks_hit=4539693, wal_records=1046193, wal_fpi=1, wal_bytes=150509289, wal_buffers_full=0, wal_write=75928, wal_sync=75928, wal_write_time=287.004, wal_sync_time=39813.24100000001, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=2, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
