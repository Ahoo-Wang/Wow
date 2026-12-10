# m5max-capacity-cost-pg-d3-head-e3-890: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 890.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 890.0/s | 35600 | 0 | 8.4 ms | 49.2 ms | 111.1 ms | 129.0 ms | 147.0 ms | 135.2 ms |

Mode: clean.

Load generator: 0.17 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.28 | not read in clean mode (1369 MB at the end) | not read in clean mode (591 MB at the end) | 17 | 0.128 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.8% | not read in clean mode | 1701 MiB at the end, peak 1837 MiB |
| wow-e2e-bench-postgres | 46.3% | not read in clean mode | 951 MiB at the end, peak 1120 MiB |

Store operations, postgres (seconds -2.963 to 40.256): {epoch=43.21899914741516, xact_commit=126663, xact_rollback=0, tup_inserted=115893, tup_updated=253142, tup_deleted=6, tup_fetched=432556, tup_returned=516174, blks_read=19, blks_hit=3257300, wal_records=1143271, wal_fpi=3, wal_bytes=155319288, wal_buffers_full=0, wal_write=45847, wal_sync=45847, wal_write_time=172.97199999999998, wal_sync_time=41574.039, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.871 to 41.993): {wow.transfer.account.state=184586, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 697 entries behind at the drain's first read, the oldest waiting 0.7 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
