# m5max-capacity-cost-mixed-pg-d1-head-mixed-4020: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4020.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4020.0/s | 160800 | 0 | 1.0 ms | 6.0 ms | 46.1 ms | 104.4 ms | 135.7 ms | 117.2 ms |

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 2010.0/s | 80400 | 0 | 1.7 ms | 79.9 ms | 109.6 ms |
| E4-list | 402.0/s | 16080 | 0 | 0.6 ms | 1.4 ms | 11.5 ms |
| E4-state | 1608.0/s | 64320 | 0 | 0.3 ms | 0.9 ms | 10.6 ms |

Mode: clean.

Load generator: 0.68 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.39 | not read in clean mode (1396 MB at the end) | not read in clean mode (371 MB at the end) | 22 | 0.066 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.7% | not read in clean mode | 818 MiB at the end, peak 1546 MiB |
| wow-e2e-bench-postgres | 59.0% | not read in clean mode | 736 MiB at the end, peak 1005 MiB |

Store operations, postgres (seconds -3.06 to 40.173): {epoch=43.23255705833435, xact_commit=224524, xact_rollback=0, tup_inserted=86779, tup_updated=197136, tup_deleted=6, tup_fetched=556107, tup_returned=637282, blks_read=19, blks_hit=2720848, wal_records=876505, wal_fpi=2, wal_bytes=98658840, wal_buffers_full=0, wal_write=61143, wal_sync=61143, wal_write_time=266.544, wal_sync_time=40925.227000000006, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.829 to 41.875): {wow.transfer.account.state=138597, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 446 entries behind at the drain's first read, the oldest waiting 0.6 s; caught up 1.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
