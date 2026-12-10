# m5max-capacity-cost-pg-e2-trial-d2-head-e2-6040: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 6040.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 6040.0/s | 241600 | 0 | 7.8 ms | 85.0 ms | 119.3 ms | 138.2 ms | 161.2 ms | 133.1 ms |

Mode: clean.

Load generator: 2.07 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.32 | not read in clean mode (1430 MB at the end) | not read in clean mode (624 MB at the end) | 56 | 0.183 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 38.1% | not read in clean mode | 1822 MiB at the end, peak 1924 MiB |
| wow-e2e-bench-postgres | 96.0% | not read in clean mode | 1421 MiB at the end, peak 1424 MiB |

Store operations, postgres (seconds -4.217 to 40.302): {epoch=44.518963098526, xact_commit=353817, xact_rollback=0, tup_inserted=266553, tup_updated=512422, tup_deleted=6, tup_fetched=1203700, tup_returned=1359273, blks_read=19, blks_hit=7838991, wal_records=2340572, wal_fpi=4, wal_bytes=357215610, wal_buffers_full=0, wal_write=25280, wal_sync=25280, wal_write_time=174.16599999999997, wal_sync_time=39198.35999999999, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.823 to 41.018): {wow.transfer.account.state=415465, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
