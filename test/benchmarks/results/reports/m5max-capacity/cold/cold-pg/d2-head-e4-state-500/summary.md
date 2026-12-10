# cold-pg-d2-head-e4-state-500: E4-state

state read by id from the snapshots; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed false, primeSeconds 0, settleSeconds 0, accounts 1000000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 500.0/s, uniform over 1000000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 500.0/s | 20000 | 0 | 0.9 ms | 1.1 ms | 1.6 ms | 13.7 ms | 27.7 ms | 18.4 ms |

Mode: clean.

Load generator: 0.10 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.15 | not read in clean mode (1525 MB at the end) | not read in clean mode (681 MB at the end) | 3 | 0.018 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 23.0% | not read in clean mode | 1016 MiB at the end, peak 2394 MiB |
| wow-e2e-bench-postgres | 6.6% | not read in clean mode | 1402 MiB at the end, peak 3067 MiB |

Store operations, postgres (seconds -4.653 to 40.225): {epoch=44.877907037734985, xact_commit=22549, xact_rollback=0, tup_inserted=0, tup_updated=1003, tup_deleted=0, tup_fetched=23396, tup_returned=36060, blks_read=4775, blks_hit=89604, wal_records=1186, wal_fpi=0, wal_bytes=94668, wal_buffers_full=0, wal_write=65, wal_sync=65, wal_write_time=1.3979999999999961, wal_sync_time=176.10800000000017, checkpoint_buffers=0, bgwriter_buffers=22000, checkpoints_timed=0, checkpoints_requested=0, autovacuums=3, autoanalyzes=3}
Store operations, kafkaEndOffsets (seconds -29.874 to 40.68): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
