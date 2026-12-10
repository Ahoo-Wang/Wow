# cliff-e3-pg-s6-500: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 500.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 500.0/s | 30000 | 0 | 2.0 ms | 12.8 ms | 34.8 ms | 122.9 ms | 137.9 ms | 131.1 ms |

Mode: clean.

Load generator: 0.12 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.01 | not read in clean mode (1343 MB at the end) | not read in clean mode (491 MB at the end) | 14 | 0.098 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.0% | not read in clean mode | 805 MiB at the end, peak 1497 MiB |
| wow-e2e-bench-postgres | 31.5% | not read in clean mode | 645 MiB at the end, peak 1011 MiB |

Store operations, postgres (seconds -4.699 to 60.193): {epoch=64.89187383651733, xact_commit=184833, xact_rollback=0, tup_inserted=96862, tup_updated=231044, tup_deleted=7, tup_fetched=346981, tup_returned=409527, blks_read=19, blks_hit=2703936, wal_records=985858, wal_fpi=2, wal_bytes=130841853, wal_buffers_full=0, wal_write=90375, wal_sync=90375, wal_write_time=271.952, wal_sync_time=42322.017, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -9.874 to 60.655): {wow.transfer.account.state=103772, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
