# m5max-axon-peak-2-axon-e3-own: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 19, settleSeconds 4, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e3/2-axon-up.

Open loop at 1101.0/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 900.4/s | 36016 | 8024 | 1613.8 ms | 6258.7 ms | 9175.0 ms | 9961.5 ms | 9996.9 ms | 9961.5 ms |

Errors: {generator-overload=7327, http-504-timeout=697}

Mode: clean.

Load generator: 0.19 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.82 | not read in clean mode (1588 MB at the end) | not read in clean mode (588 MB at the end) | 20 | 0.162 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 44.4% | not read in clean mode | 1035 MiB at the end, peak 1403 MiB |

Store operations, postgres (seconds -3.89 to 40.176): {epoch=44.065672159194946, xact_commit=139042, xact_rollback=0, tup_inserted=163604, tup_updated=82616, tup_deleted=10, tup_fetched=632493, tup_returned=726755, blks_read=25746, blks_hit=2740981, wal_records=870989, wal_fpi=1, wal_bytes=127737838, wal_buffers_full=0, wal_write=28947, wal_sync=28947, wal_write_time=145.86900000000014, wal_sync_time=42630.514000000025, checkpoint_buffers=0, bgwriter_buffers=4407, checkpoints_timed=0, checkpoints_requested=0, autovacuums=1, autoanalyzes=3}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
