# m5max-capacity-cost-pg-d3-head-e3-890: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 890.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 890.0/s | 35600 | 0 | 3.5 ms | 13.2 ms | 56.3 ms | 120.3 ms | 140.1 ms | 128.0 ms |

Mode: clean.

Load generator: 0.15 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.38 | not read in clean mode (1343 MB at the end) | not read in clean mode (621 MB at the end) | 18 | 0.055 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.3% | not read in clean mode | 1653 MiB at the end, peak 1862 MiB |
| wow-e2e-bench-postgres | 58.0% | not read in clean mode | 874 MiB at the end, peak 1018 MiB |

Store operations, postgres (seconds -3.004 to 40.238): {epoch=43.24270987510681, xact_commit=162711, xact_rollback=0, tup_inserted=115388, tup_updated=254584, tup_deleted=7, tup_fetched=420577, tup_returned=504189, blks_read=19, blks_hit=3229932, wal_records=1164244, wal_fpi=2, wal_bytes=155331948, wal_buffers_full=0, wal_write=64970, wal_sync=64970, wal_write_time=247.704, wal_sync_time=40938.727, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.863 to 40.964): {wow.transfer.account.state=184381, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 1256 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 0.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
