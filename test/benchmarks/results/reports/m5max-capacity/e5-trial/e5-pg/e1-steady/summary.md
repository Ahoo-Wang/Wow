# e5-pg-e1-steady: E1

deposit, answered once stored; backend postgres, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 150.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150.0/s | 13500 | 0 | 4.4 ms | 6.3 ms | 7.3 ms | 15.0 ms | 39.8 ms | 35.8 ms |

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.15 | not read in clean mode (1218 MB at the end) | not read in clean mode (463 MB at the end) | 1 | 0.005 s |
| node-2 | 0.14 | not read in clean mode (1219 MB at the end) | not read in clean mode (370 MB at the end) | 1 | 0.005 s |
| node-3 | 0.16 | not read in clean mode (1255 MB at the end) | not read in clean mode (153 MB at the end) | 2 | 0.018 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.4% | not read in clean mode | 708 MiB at the end, peak 1462 MiB |
| wow-e2e-bench-postgres | 14.9% | not read in clean mode | 684 MiB at the end, peak 1109 MiB |

Store operations, postgres (seconds -4.764 to 90.19): {epoch=94.95381999015808, xact_commit=31754, xact_rollback=0, tup_inserted=14212, tup_updated=79552, tup_deleted=6, tup_fetched=175445, tup_returned=1360704, blks_read=18, blks_hit=678916, wal_records=212329, wal_fpi=3, wal_bytes=21622329, wal_buffers_full=0, wal_write=15025, wal_sync=15025, wal_write_time=157.421, wal_sync_time=18771.565000000002, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=8, autoanalyzes=10}
Store operations, kafkaEndOffsets (seconds -14.627 to 91.932): {wow.transfer.account.state=15605, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 27 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
