# e5-pg-e1-handover: E1

deposit, answered once stored; backend postgres, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 150.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150.0/s | 13500 | 0 | 5.1 ms | 7.6 ms | 9.3 ms | 43.3 ms | 166.8 ms | 147.5 ms |

Rerouted: 25 operations a node refused ran on the next node.

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1214 MB at the end) | not read in clean mode (374 MB at the end) | 4 | 0.020 s |
| node-2 | -0.96 | - | - | - | - |
| node-3 | 0.17 | not read in clean mode (1249 MB at the end) | not read in clean mode (268 MB at the end) | 2 | 0.010 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.9% | not read in clean mode | 677 MiB at the end, peak 1430 MiB |
| wow-e2e-bench-postgres | 14.9% | not read in clean mode | 566 MiB at the end, peak 1057 MiB |

Store operations, postgres (seconds -4.763 to 90.222): {epoch=94.98474884033203, xact_commit=37952, xact_rollback=10, tup_inserted=15423, tup_updated=79968, tup_deleted=10, tup_fetched=195280, tup_returned=1406665, blks_read=28, blks_hit=727044, wal_records=217488, wal_fpi=3, wal_bytes=22119626, wal_buffers_full=0, wal_write=15105, wal_sync=15105, wal_write_time=149.75100000000003, wal_sync_time=18206.935999999998, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=8, autoanalyzes=10}
Store operations, kafkaEndOffsets (seconds -14.631 to 91.951): {wow.transfer.account.state=15612, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 46 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
