# m5max-capacity-cost-pg-d5-head-e1-large-2010: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2010.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2010.0/s | 80400 | 0 | 2.5 ms | 42.0 ms | 111.1 ms | 173.1 ms | 217.7 ms | 190.5 ms |

Mode: clean.

Load generator: 0.30 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.17 | not read in clean mode (1390 MB at the end) | not read in clean mode (417 MB at the end) | 30 | 0.084 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.0% | not read in clean mode | 2383 MiB at the end, peak 2643 MiB |
| wow-e2e-bench-postgres | 62.0% | not read in clean mode | 3128 MiB at the end, peak 3375 MiB |

Store operations, postgres (seconds -3.84 to 40.805): {epoch=44.64460778236389, xact_commit=116283, xact_rollback=0, tup_inserted=616644, tup_updated=197630, tup_deleted=0, tup_fetched=313143, tup_returned=392566, blks_read=6802, blks_hit=3821063, wal_records=1913103, wal_fpi=2, wal_bytes=1097785758, wal_buffers_full=0, wal_write=46627, wal_sync=46627, wal_write_time=204.74199999999996, wal_sync_time=40404.03599999999, checkpoint_buffers=0, bgwriter_buffers=22000, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.861 to 41.241): {wow.transfer.account.state=138755, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.0 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
