# m5max-axon-peak-1-wow-e3-own: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e3/1-wow-up.

Open loop at 5987.6/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 5263.9/s | 210554 | 28950 | 23.3 ms | 602.1 ms | 835.6 ms | 1065.0 ms | 1104.6 ms | 1081.3 ms |

Errors: {generator-overload=28950}

Mode: clean.

Load generator: 1.10 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.70 | not read in clean mode (1501 MB at the end) | not read in clean mode (268 MB at the end) | 69 | 0.216 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 95.0% | not read in clean mode | 4297 MiB at the end, peak 5809 MiB |

Store operations, postgres (seconds -4.127 to 40.855): {epoch=44.98206877708435, xact_commit=57553, xact_rollback=0, tup_inserted=701764, tup_updated=972899, tup_deleted=0, tup_fetched=1927750, tup_returned=1959168, blks_read=618026, blks_hit=17565306, wal_records=4880028, wal_fpi=102910, wal_bytes=1189663276, wal_buffers_full=0, wal_write=16992, wal_sync=16987, wal_write_time=257.495, wal_sync_time=32009.415999999997, checkpoint_buffers=4703, bgwriter_buffers=21900, checkpoints_timed=0, checkpoints_requested=1, autovacuums=0, autoanalyzes=0}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
