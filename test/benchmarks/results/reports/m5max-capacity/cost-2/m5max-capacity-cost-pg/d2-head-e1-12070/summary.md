# m5max-capacity-cost-pg-d2-head-e1-12070: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12070.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12065.4/s | 482617 | 183 | 9.9 ms | 88.6 ms | 136.2 ms | 185.3 ms | 220.4 ms | 196.6 ms |

Errors: {generator-overload=183}

Mode: clean.

Load generator: 2.29 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.95 | not read in clean mode (1456 MB at the end) | not read in clean mode (878 MB at the end) | 69 | 0.265 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 36.8% | not read in clean mode | 1277 MiB at the end, peak 2367 MiB |
| wow-e2e-bench-postgres | 80.1% | not read in clean mode | 1093 MiB at the end, peak 2003 MiB |

Store operations, postgres (seconds -4.443 to 40.272): {epoch=44.71474313735962, xact_commit=80965, xact_rollback=0, tup_inserted=535514, tup_updated=888295, tup_deleted=6, tup_fetched=1691066, tup_returned=1854105, blks_read=235, blks_hit=12540109, wal_records=4295234, wal_fpi=3, wal_bytes=572052338, wal_buffers_full=0, wal_write=24105, wal_sync=24105, wal_write_time=142.86499999999998, wal_sync_time=38940.825, checkpoint_buffers=0, bgwriter_buffers=8791, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.836 to 40.71): {wow.transfer.account.state=830464, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
