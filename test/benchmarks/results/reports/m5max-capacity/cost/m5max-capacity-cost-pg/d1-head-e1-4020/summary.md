# m5max-capacity-cost-pg-d1-head-e1-4020: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4020.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4020.0/s | 160800 | 0 | 1.9 ms | 6.5 ms | 34.0 ms | 108.0 ms | 124.6 ms | 114.2 ms |

Mode: clean.

Load generator: 0.76 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.94 | not read in clean mode (1383 MB at the end) | not read in clean mode (806 MB at the end) | 29 | 0.093 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 34.0% | not read in clean mode | 1301 MiB at the end, peak 1906 MiB |
| wow-e2e-bench-postgres | 73.3% | not read in clean mode | 902 MiB at the end, peak 1102 MiB |

Store operations, postgres (seconds -3.48 to 40.211): {epoch=43.691012144088745, xact_commit=188603, xact_rollback=0, tup_inserted=175137, tup_updated=372358, tup_deleted=6, tup_fetched=656744, tup_returned=772623, blks_read=19, blks_hit=4574046, wal_records=1729676, wal_fpi=2, wal_bytes=203607629, wal_buffers_full=0, wal_write=63611, wal_sync=63611, wal_write_time=277.28499999999997, wal_sync_time=40098.664, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.856 to 40.921): {wow.transfer.account.state=277638, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 2304 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 0.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
