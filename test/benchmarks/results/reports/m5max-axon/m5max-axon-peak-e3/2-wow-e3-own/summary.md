# m5max-axon-peak-2-wow-e3-own: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores postgres, storeWriteIops , primed true, primeSeconds 9, settleSeconds 5, accounts 100000, session <checkout>/test/benchmarks/results/e2e/rc5-axon2-20261210-0738/m5max-axon-peak-e3/2-wow-up.

Open loop at 6697.3/s, uniform over 100000 accounts, 20 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 6146.6/s | 245862 | 22030 | 22.0 ms | 438.3 ms | 622.6 ms | 794.6 ms | 881.5 ms | 815.1 ms |

Errors: {generator-overload=22030}

Mode: clean.

Load generator: 1.29 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.98 | not read in clean mode (1524 MB at the end) | not read in clean mode (669 MB at the end) | 84 | 0.264 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-postgres | 106.8% | not read in clean mode | 2008 MiB at the end, peak 6150 MiB |

Store operations, postgres (seconds -4.327 to 40.905): {epoch=45.2318320274353, xact_commit=62396, xact_rollback=0, tup_inserted=830974, tup_updated=1134486, tup_deleted=0, tup_fetched=2246809, tup_returned=2281180, blks_read=676882, blks_hit=19461759, wal_records=5730323, wal_fpi=0, wal_bytes=997026783, wal_buffers_full=0, wal_write=19165, wal_sync=19165, wal_write_time=143.447, wal_sync_time=28754.536999999982, checkpoint_buffers=228, bgwriter_buffers=22200, checkpoints_timed=0, checkpoints_requested=0, autovacuums=4, autoanalyzes=5}

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
