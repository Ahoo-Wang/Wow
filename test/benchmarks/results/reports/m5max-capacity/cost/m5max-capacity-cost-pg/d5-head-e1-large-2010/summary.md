# m5max-capacity-cost-pg-d5-head-e1-large-2010: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2010.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2010.0/s | 80400 | 0 | 1.9 ms | 11.1 ms | 91.6 ms | 165.9 ms | 203.9 ms | 182.3 ms |

Mode: clean.

Load generator: 0.31 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.22 | not read in clean mode (1367 MB at the end) | not read in clean mode (457 MB at the end) | 30 | 0.101 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.0% | not read in clean mode | 2428 MiB at the end, peak 2649 MiB |
| wow-e2e-bench-postgres | 65.7% | not read in clean mode | 3286 MiB at the end, peak 3286 MiB |

Store operations, postgres (seconds -3.253 to 41.031): {epoch=44.283336877822876, xact_commit=136718, xact_rollback=0, tup_inserted=615587, tup_updated=200668, tup_deleted=0, tup_fetched=302321, tup_returned=383522, blks_read=6795, blks_hit=3799777, wal_records=1920657, wal_fpi=2, wal_bytes=1096103871, wal_buffers_full=0, wal_write=59485, wal_sync=59485, wal_write_time=241.26200000000003, wal_sync_time=40440.979, checkpoint_buffers=0, bgwriter_buffers=21800, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.87 to 41.483): {wow.transfer.account.state=138788, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.2 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
