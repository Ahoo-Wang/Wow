# m5max-capacity-cost-pg-d6-head-e1-large-6040: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 6040.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 6006.1/s | 240243 | 1357 | 6.2 ms | 140.3 ms | 372.7 ms | 618.5 ms | 878.6 ms | 667.6 ms |

Errors: {generator-overload=1357}

Mode: clean.

Load generator: 1.27 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.53 | not read in clean mode (1534 MB at the end) | not read in clean mode (293 MB at the end) | 174 | 0.493 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 43.8% | not read in clean mode | 2953 MiB at the end, peak 5222 MiB |
| wow-e2e-bench-postgres | 119.6% | not read in clean mode | 4426 MiB at the end, peak 8286 MiB |

Store operations, postgres (seconds -4.217 to 41.042): {epoch=45.259440898895264, xact_commit=82265, xact_rollback=0, tup_inserted=1873830, tup_updated=508187, tup_deleted=0, tup_fetched=943676, tup_returned=1060946, blks_read=33686, blks_hit=11457239, wal_records=5500223, wal_fpi=7569, wal_bytes=3344423571, wal_buffers_full=0, wal_write=25711, wal_sync=25704, wal_write_time=220.353, wal_sync_time=20742.587000000003, checkpoint_buffers=6503, bgwriter_buffers=22100, checkpoints_timed=0, checkpoints_requested=1, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.825 to 41.514): {wow.transfer.account.state=413441, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.3 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
