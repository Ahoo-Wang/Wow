# m5max-capacity-cost-pg-d3-head-e3-890: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 890.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 890.0/s | 35600 | 0 | 3.7 ms | 19.1 ms | 97.8 ms | 126.0 ms | 148.4 ms | 139.3 ms |

Mode: clean.

Load generator: 0.15 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.35 | not read in clean mode (1354 MB at the end) | not read in clean mode (416 MB at the end) | 18 | 0.066 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 30.5% | not read in clean mode | 1566 MiB at the end, peak 1788 MiB |
| wow-e2e-bench-postgres | 54.7% | not read in clean mode | 937 MiB at the end, peak 1119 MiB |

Store operations, postgres (seconds -4.183 to 40.202): {epoch=44.38495397567749, xact_commit=159985, xact_rollback=0, tup_inserted=118231, tup_updated=259600, tup_deleted=7, tup_fetched=431876, tup_returned=515701, blks_read=19, blks_hit=3306625, wal_records=1185158, wal_fpi=3, wal_bytes=159050495, wal_buffers_full=0, wal_write=63302, wal_sync=63302, wal_write_time=246.687, wal_sync_time=42216.029, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.876 to 40.638): {wow.transfer.account.state=184651, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
