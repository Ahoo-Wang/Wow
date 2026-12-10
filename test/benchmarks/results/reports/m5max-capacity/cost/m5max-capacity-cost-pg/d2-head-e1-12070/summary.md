# m5max-capacity-cost-pg-d2-head-e1-12070: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12070.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12070.0/s | 482800 | 0 | 6.4 ms | 62.7 ms | 114.7 ms | 146.4 ms | 190.7 ms | 167.9 ms |

Mode: clean.

Load generator: 2.35 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.20 | not read in clean mode (1451 MB at the end) | not read in clean mode (875 MB at the end) | 70 | 0.268 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 39.0% | not read in clean mode | 1659 MiB at the end, peak 2302 MiB |
| wow-e2e-bench-postgres | 89.2% | not read in clean mode | 1140 MiB at the end, peak 1873 MiB |

Store operations, postgres (seconds -4.32 to 40.269): {epoch=44.58873510360718, xact_commit=94189, xact_rollback=0, tup_inserted=531496, tup_updated=943127, tup_deleted=6, tup_fetched=1802292, tup_returned=4735305, blks_read=290, blks_hit=15837048, wal_records=4402773, wal_fpi=4, wal_bytes=574358459, wal_buffers_full=0, wal_write=29102, wal_sync=29102, wal_write_time=160.872, wal_sync_time=37241.966, checkpoint_buffers=0, bgwriter_buffers=8666, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.794 to 40.735): {wow.transfer.account.state=831103, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
