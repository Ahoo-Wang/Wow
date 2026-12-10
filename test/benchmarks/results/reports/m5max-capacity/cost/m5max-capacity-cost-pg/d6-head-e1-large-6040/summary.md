# m5max-capacity-cost-pg-d6-head-e1-large-6040: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 6040.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 5980.2/s | 239207 | 2393 | 6.3 ms | 81.4 ms | 331.8 ms | 753.7 ms | 898.9 ms | 794.6 ms |

Errors: {generator-overload=2393}

Mode: clean.

Load generator: 1.31 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.56 | not read in clean mode (1599 MB at the end) | not read in clean mode (651 MB at the end) | 169 | 0.497 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 44.8% | not read in clean mode | 3204 MiB at the end, peak 4975 MiB |
| wow-e2e-bench-postgres | 119.0% | not read in clean mode | 5717 MiB at the end, peak 8207 MiB |

Store operations, postgres (seconds -4.139 to 40.978): {epoch=45.11754107475281, xact_commit=81498, xact_rollback=0, tup_inserted=1877708, tup_updated=512196, tup_deleted=0, tup_fetched=950767, tup_returned=1068138, blks_read=33788, blks_hit=11494832, wal_records=5516003, wal_fpi=7479, wal_bytes=3351541609, wal_buffers_full=0, wal_write=25319, wal_sync=25316, wal_write_time=231.41699999999997, wal_sync_time=21692.764000000003, checkpoint_buffers=6455, bgwriter_buffers=22100, checkpoints_timed=0, checkpoints_requested=1, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.828 to 41.901): {wow.transfer.account.state=414260, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
