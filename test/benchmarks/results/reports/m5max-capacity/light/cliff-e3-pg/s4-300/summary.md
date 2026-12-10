# cliff-e3-pg-s4-300: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 300.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 300.0/s | 18000 | 0 | 2.4 ms | 5.2 ms | 16.1 ms | 114.7 ms | 139.4 ms | 132.1 ms |

Mode: clean.

Load generator: 0.11 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.86 | not read in clean mode (1343 MB at the end) | not read in clean mode (352 MB at the end) | 9 | 0.106 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.3% | not read in clean mode | 891 MiB at the end, peak 1528 MiB |
| wow-e2e-bench-postgres | 18.8% | not read in clean mode | 654 MiB at the end, peak 995 MiB |

Store operations, postgres (seconds -4.566 to 60.264): {epoch=64.8295669555664, xact_commit=114059, xact_rollback=0, tup_inserted=57755, tup_updated=153834, tup_deleted=6, tup_fetched=229422, tup_returned=281024, blks_read=19, blks_hit=1705199, wal_records=615055, wal_fpi=2, wal_bytes=80675184, wal_buffers_full=0, wal_write=56398, wal_sync=56398, wal_write_time=162.548, wal_sync_time=25846.753000000004, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -9.883 to 60.957): {wow.transfer.account.state=62220, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
