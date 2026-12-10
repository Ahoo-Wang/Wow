# m5max-capacity-cost-pg-d1-head-e1-4020: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4020.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4020.0/s | 160800 | 0 | 1.8 ms | 4.9 ms | 12.0 ms | 112.1 ms | 141.2 ms | 132.1 ms |

Mode: clean.

Load generator: 0.78 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.02 | not read in clean mode (1340 MB at the end) | not read in clean mode (655 MB at the end) | 29 | 0.094 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 34.2% | not read in clean mode | 1104 MiB at the end, peak 1748 MiB |
| wow-e2e-bench-postgres | 74.4% | not read in clean mode | 828 MiB at the end, peak 1111 MiB |

Store operations, postgres (seconds -3.909 to 40.224): {epoch=44.13341212272644, xact_commit=196358, xact_rollback=0, tup_inserted=177124, tup_updated=378528, tup_deleted=6, tup_fetched=682513, tup_returned=783759, blks_read=19, blks_hit=4673563, wal_records=1754717, wal_fpi=2, wal_bytes=205945366, wal_buffers_full=0, wal_write=66928, wal_sync=66928, wal_write_time=287.887, wal_sync_time=40466.543000000005, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.854 to 41.933): {wow.transfer.account.state=277487, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 1647 entries behind at the drain's first read, the oldest waiting 0.8 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
