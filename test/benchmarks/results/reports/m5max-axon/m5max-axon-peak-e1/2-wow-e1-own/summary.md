# m5max-axon-peak-2-wow-e1-own: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 8, settleSeconds 4, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e1/2-wow-up.

Open loop at 23264.2/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 22817.8/s | 912713 | 17855 | 11.5 ms | 29.7 ms | 146.4 ms | 259.1 ms | 312.3 ms | 292.9 ms |

Errors: {generator-overload=17855}

Mode: clean.

Load generator: 2.91 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.76 | not read in clean mode (1513 MB at the end) | not read in clean mode (627 MB at the end) | 160 | 0.443 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 135.5% | not read in clean mode | 3098 MiB at the end, peak 5470 MiB |

Store operations, postgres (seconds -4.33 to 40.666): {epoch=44.99608588218689, xact_commit=77387, xact_rollback=0, tup_inserted=1009306, tup_updated=1419051, tup_deleted=6, tup_fetched=2821440, tup_returned=4692002, blks_read=342601, blks_hit=26386868, wal_records=7268473, wal_fpi=124, wal_bytes=1048164581, wal_buffers_full=0, wal_write=25241, wal_sync=25241, wal_write_time=149.61299999999994, wal_sync_time=24595.655000000013, checkpoint_buffers=1768, bgwriter_buffers=21900, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
