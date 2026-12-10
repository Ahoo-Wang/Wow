# cold-pg-d1-head-e1-200: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed false, primeSeconds 0, settleSeconds 0, accounts 1000000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 200.0/s, uniform over 1000000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 200.0/s | 8000 | 0 | 3.7 ms | 5.0 ms | 7.0 ms | 25.2 ms | 41.2 ms | 33.5 ms |

Mode: clean.

Load generator: 0.12 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.38 | not read in clean mode (1514 MB at the end) | not read in clean mode (430 MB at the end) | 2 | 0.033 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.0% | not read in clean mode | 1038 MiB at the end, peak 2307 MiB |
| wow-e2e-bench-postgres | 22.8% | not read in clean mode | 1536 MiB at the end, peak 2984 MiB |

Store operations, postgres (seconds -4.654 to 40.265): {epoch=44.91874694824219, xact_commit=34071, xact_rollback=0, tup_inserted=8987, tup_updated=43917, tup_deleted=0, tup_fetched=69020, tup_returned=119615, blks_read=20003, blks_hit=455125, wal_records=136470, wal_fpi=0, wal_bytes=14545531, wal_buffers_full=0, wal_write=9154, wal_sync=9154, wal_write_time=87.75200000000001, wal_sync_time=11419.878, checkpoint_buffers=0, bgwriter_buffers=22100, checkpoints_timed=0, checkpoints_requested=0, autovacuums=3, autoanalyzes=3}
Store operations, kafkaEndOffsets (seconds -29.874 to 40.993): {wow.transfer.account.state=13824, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
