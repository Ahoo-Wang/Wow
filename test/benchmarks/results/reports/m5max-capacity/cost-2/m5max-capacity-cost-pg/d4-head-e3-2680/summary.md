# m5max-capacity-cost-pg-d4-head-e3-2680: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2680.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2680.0/s | 107200 | 0 | 5.5 ms | 23.4 ms | 107.5 ms | 151.6 ms | 182.9 ms | 165.9 ms |

Mode: clean.

Load generator: 0.44 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.48 | not read in clean mode (1404 MB at the end) | not read in clean mode (543 MB at the end) | 44 | 0.142 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 35.4% | not read in clean mode | 1854 MiB at the end, peak 2039 MiB |
| wow-e2e-bench-postgres | 86.5% | not read in clean mode | 1467 MiB at the end, peak 1592 MiB |

Store operations, postgres (seconds -3.337 to 40.301): {epoch=43.63824486732483, xact_commit=152579, xact_rollback=0, tup_inserted=347707, tup_updated=692773, tup_deleted=6, tup_fetched=1310557, tup_returned=3597894, blks_read=296, blks_hit=11962011, wal_records=3136279, wal_fpi=3, wal_bytes=456015848, wal_buffers_full=0, wal_write=49463, wal_sync=49463, wal_write_time=217.29, wal_sync_time=37304.35299999999, checkpoint_buffers=0, bgwriter_buffers=5925, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.826 to 42.026): {wow.transfer.account.state=554485, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 3726 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 1.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
