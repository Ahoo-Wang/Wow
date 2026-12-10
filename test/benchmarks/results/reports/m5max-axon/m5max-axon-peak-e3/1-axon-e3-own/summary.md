# m5max-axon-peak-1-axon-e3-own: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 15, settleSeconds 7, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e3/1-axon-up.

Open loop at 1102.3/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1102.3/s | 44092 | 0 | 3.0 ms | 171.0 ms | 610.3 ms | 761.9 ms | 872.0 ms | 794.6 ms |

Mode: clean.

Load generator: 0.20 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.00 | not read in clean mode (1620 MB at the end) | not read in clean mode (603 MB at the end) | 31 | 0.610 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 64.6% | not read in clean mode | 1070 MiB at the end, peak 1293 MiB |

Store operations, postgres (seconds -3.359 to 40.23): {epoch=43.58865404129028, xact_commit=258879, xact_rollback=0, tup_inserted=194765, tup_updated=113545, tup_deleted=10, tup_fetched=565958, tup_returned=1040800, blks_read=23862, blks_hit=4419315, wal_records=1067492, wal_fpi=0, wal_bytes=154412940, wal_buffers_full=0, wal_write=77615, wal_sync=77615, wal_write_time=291.27300000000014, wal_sync_time=40248.667000000016, checkpoint_buffers=0, bgwriter_buffers=8510, checkpoints_timed=0, checkpoints_requested=0, autovacuums=1, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
