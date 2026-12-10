# m5max-capacity-cost-pg-e2-trial-d1-head-e2-2010: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2010.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2010.0/s | 80400 | 0 | 2.6 ms | 12.8 ms | 93.2 ms | 114.2 ms | 132.5 ms | 119.3 ms |

Mode: clean.

Load generator: 0.45 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.38 | not read in clean mode (1368 MB at the end) | not read in clean mode (314 MB at the end) | 21 | 0.063 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.6% | not read in clean mode | 1136 MiB at the end, peak 1485 MiB |
| wow-e2e-bench-postgres | 54.5% | not read in clean mode | 735 MiB at the end, peak 1070 MiB |

Store operations, postgres (seconds -4.483 to 40.181): {epoch=44.66338300704956, xact_commit=223737, xact_rollback=0, tup_inserted=90021, tup_updated=203667, tup_deleted=6, tup_fetched=395293, tup_returned=487923, blks_read=19, blks_hit=2695255, wal_records=907717, wal_fpi=2, wal_bytes=123295546, wal_buffers_full=0, wal_write=57971, wal_sync=57971, wal_write_time=263.578, wal_sync_time=42575.26599999999, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.823 to 41.91): {wow.transfer.account.state=138706, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 607 entries behind at the drain's first read, the oldest waiting 0.7 s; caught up 1.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
