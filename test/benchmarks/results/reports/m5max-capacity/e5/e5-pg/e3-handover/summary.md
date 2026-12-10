# e5-pg-e3-handover: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 7, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 12.1 ms | 18.0 ms | 21.5 ms | 395.3 ms | 819.1 ms | 819.1 ms |

Rerouted: 25 operations a node refused ran on the next node.

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.17 | not read in clean mode (1237 MB at the end) | not read in clean mode (456 MB at the end) | 4 | 0.020 s |
| node-2 | -0.97 | - | - | - | - |
| node-3 | 0.19 | not read in clean mode (1248 MB at the end) | not read in clean mode (282 MB at the end) | 5 | 0.023 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.8% | not read in clean mode | 1024 MiB at the end, peak 1831 MiB |
| wow-e2e-bench-postgres | 14.7% | not read in clean mode | 561 MiB at the end, peak 1094 MiB |

Store operations, postgres (seconds -4.758 to 90.208): {epoch=94.96579790115356, xact_commit=36215, xact_rollback=10, tup_inserted=15465, tup_updated=74135, tup_deleted=10, tup_fetched=197937, tup_returned=1399585, blks_read=28, blks_hit=746471, wal_records=211330, wal_fpi=3, wal_bytes=24550205, wal_buffers_full=0, wal_write=15193, wal_sync=15193, wal_write_time=136.235, wal_sync_time=18144.014000000003, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=8, autoanalyzes=10}
Store operations, kafkaEndOffsets (seconds -14.632 to 91.916): {wow.transfer.account.state=15615, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 45 entries behind at the drain's first read, the oldest waiting 0.8 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
