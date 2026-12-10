# e5-pg-e3-steady: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 11.9 ms | 18.2 ms | 20.6 ms | 41.0 ms | 56.4 ms | 56.4 ms |

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1226 MB at the end) | not read in clean mode (315 MB at the end) | 4 | 0.023 s |
| node-2 | 0.15 | not read in clean mode (1228 MB at the end) | not read in clean mode (384 MB at the end) | 1 | 0.006 s |
| node-3 | 0.18 | not read in clean mode (1252 MB at the end) | not read in clean mode (323 MB at the end) | 2 | 0.016 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.5% | not read in clean mode | 698 MiB at the end, peak 1521 MiB |
| wow-e2e-bench-postgres | 14.7% | not read in clean mode | 686 MiB at the end, peak 1115 MiB |

Store operations, postgres (seconds -4.73 to 90.219): {epoch=94.94925808906555, xact_commit=31749, xact_rollback=0, tup_inserted=14254, tup_updated=73917, tup_deleted=6, tup_fetched=140237, tup_returned=1372636, blks_read=18, blks_hit=656289, wal_records=207487, wal_fpi=3, wal_bytes=24145104, wal_buffers_full=0, wal_write=15106, wal_sync=15106, wal_write_time=149.41199999999998, wal_sync_time=19496.452, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=8, autoanalyzes=10}
Store operations, kafkaEndOffsets (seconds -14.608 to 91.962): {wow.transfer.account.state=15609, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 38 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
