# m5max-capacity-cost-pg-d6-head-e1-large-6040: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 6040.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 5949.6/s | 237982 | 3618 | 6.7 ms | 110.6 ms | 479.2 ms | 852.0 ms | 1025.2 ms | 966.7 ms |

Errors: {generator-overload=3618}

Mode: clean.

Load generator: 1.26 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.48 | not read in clean mode (1571 MB at the end) | not read in clean mode (512 MB at the end) | 167 | 0.472 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 43.6% | not read in clean mode | 2693 MiB at the end, peak 5137 MiB |
| wow-e2e-bench-postgres | 118.0% | not read in clean mode | 4854 MiB at the end, peak 8459 MiB |

Store operations, postgres (seconds -4.213 to 41.215): {epoch=45.42774796485901, xact_commit=77902, xact_rollback=0, tup_inserted=1863575, tup_updated=500949, tup_deleted=0, tup_fetched=947313, tup_returned=2298284, blks_read=33939, blks_hit=12805504, wal_records=5459588, wal_fpi=7538, wal_bytes=3325749716, wal_buffers_full=0, wal_write=24155, wal_sync=24152, wal_write_time=222.46400000000003, wal_sync_time=21982.808999999997, checkpoint_buffers=6488, bgwriter_buffers=22100, checkpoints_timed=0, checkpoints_requested=1, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.817 to 41.813): {wow.transfer.account.state=411641, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
