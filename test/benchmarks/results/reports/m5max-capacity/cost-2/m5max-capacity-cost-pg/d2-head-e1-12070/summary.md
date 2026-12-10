# m5max-capacity-cost-pg-d2-head-e1-12070: E1

deposit, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12070.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12070.0/s | 482800 | 0 | 4.3 ms | 11.8 ms | 68.6 ms | 122.9 ms | 152.7 ms | 130.6 ms |

Mode: clean.

Load generator: 2.51 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.68 | not read in clean mode (1464 MB at the end) | not read in clean mode (625 MB at the end) | 71 | 0.261 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 38.9% | not read in clean mode | 1953 MiB at the end, peak 2096 MiB |
| wow-e2e-bench-postgres | 103.7% | not read in clean mode | 1774 MiB at the end, peak 1776 MiB |

Store operations, postgres (seconds -4.011 to 40.211): {epoch=44.221704959869385, xact_commit=118395, xact_rollback=0, tup_inserted=532055, tup_updated=1005438, tup_deleted=6, tup_fetched=1908665, tup_returned=6412031, blks_read=320, blks_hit=17783662, wal_records=4551572, wal_fpi=3, wal_bytes=581816384, wal_buffers_full=0, wal_write=40091, wal_sync=40091, wal_write_time=203.95299999999997, wal_sync_time=33992.903, checkpoint_buffers=0, bgwriter_buffers=8485, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.818 to 40.893): {wow.transfer.account.state=831652, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
