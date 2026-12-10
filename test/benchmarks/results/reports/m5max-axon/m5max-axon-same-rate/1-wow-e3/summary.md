# m5max-axon-same-rate-1-wow-e3: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 8, settleSeconds 4, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-same-rate/1-wow-up.

Open loop at 1100.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1100.0/s | 44000 | 0 | 3.7 ms | 17.3 ms | 96.3 ms | 128.5 ms | 148.6 ms | 136.2 ms |

Mode: clean.

Load generator: 0.18 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.18 | not read in clean mode (1351 MB at the end) | not read in clean mode (507 MB at the end) | 17 | 0.055 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 61.8% | not read in clean mode | 1018 MiB at the end, peak 1070 MiB |

Store operations, postgres (seconds -3.909 to 40.22): {epoch=44.12986397743225, xact_commit=175555, xact_rollback=0, tup_inserted=142534, tup_updated=305459, tup_deleted=7, tup_fetched=518289, tup_returned=605457, blks_read=0, blks_hit=3992943, wal_records=1395550, wal_fpi=0, wal_bytes=190966841, wal_buffers_full=0, wal_write=63338, wal_sync=63338, wal_write_time=229.74400000000003, wal_sync_time=40992.709, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=4, autoanalyzes=5}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
