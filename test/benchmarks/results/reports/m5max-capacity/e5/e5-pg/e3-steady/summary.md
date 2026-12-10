# e5-pg-e3-steady: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 7, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 11.6 ms | 18.0 ms | 20.4 ms | 36.1 ms | 53.6 ms | 53.6 ms |

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1223 MB at the end) | not read in clean mode (351 MB at the end) | 4 | 0.021 s |
| node-2 | 0.15 | not read in clean mode (1228 MB at the end) | not read in clean mode (402 MB at the end) | 1 | 0.009 s |
| node-3 | 0.18 | not read in clean mode (1243 MB at the end) | not read in clean mode (305 MB at the end) | 2 | 0.015 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.3% | not read in clean mode | 707 MiB at the end, peak 1532 MiB |
| wow-e2e-bench-postgres | 14.5% | not read in clean mode | 692 MiB at the end, peak 889 MiB |

Store operations, postgres (seconds -4.761 to 90.194): {epoch=94.95454907417297, xact_commit=31652, xact_rollback=0, tup_inserted=14226, tup_updated=73739, tup_deleted=6, tup_fetched=179575, tup_returned=1364680, blks_read=18, blks_hit=700989, wal_records=206910, wal_fpi=3, wal_bytes=24112445, wal_buffers_full=0, wal_write=15079, wal_sync=15079, wal_write_time=149.594, wal_sync_time=19200.66, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=8, autoanalyzes=10}
Store operations, kafkaEndOffsets (seconds -14.625 to 91.933): {wow.transfer.account.state=15609, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 29 entries behind at the drain's first read, the oldest waiting 0.7 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
