# m5max-axon-peak-1-axon-e1-own: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 14, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e1/1-axon-up.

Open loop at 3610.7/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 3496.9/s | 139875 | 4553 | 1.3 ms | 712.7 ms | 897.0 ms | 1040.4 ms | 1315.2 ms | 1122.3 ms |

Errors: {generator-overload=4553}

Mode: clean.

Load generator: 0.69 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.95 | not read in clean mode (1574 MB at the end) | not read in clean mode (441 MB at the end) | 35 | 0.231 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 54.6% | not read in clean mode | 1193 MiB at the end, peak 1193 MiB |

Store operations, postgres (seconds -3.765 to 40.194): {epoch=43.958521127700806, xact_commit=237719, xact_rollback=0, tup_inserted=149862, tup_updated=2196, tup_deleted=6, tup_fetched=381314, tup_returned=718020, blks_read=18836, blks_hit=3535221, wal_records=761399, wal_fpi=0, wal_bytes=100678338, wal_buffers_full=0, wal_write=70974, wal_sync=70974, wal_write_time=291.44500000000016, wal_sync_time=41129.75, checkpoint_buffers=0, bgwriter_buffers=17034, checkpoints_timed=0, checkpoints_requested=0, autovacuums=1, autoanalyzes=2}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
