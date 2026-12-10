# m5max-capacity-cost-pg-e2-trial-d2-head-e2-6040: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 6040.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 6040.0/s | 241600 | 0 | 6.8 ms | 66.6 ms | 117.2 ms | 140.3 ms | 172.1 ms | 143.4 ms |

Mode: clean.

Load generator: 2.06 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.47 | not read in clean mode (1416 MB at the end) | not read in clean mode (688 MB at the end) | 56 | 0.182 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 39.1% | not read in clean mode | 1786 MiB at the end, peak 1916 MiB |
| wow-e2e-bench-postgres | 104.3% | not read in clean mode | 1560 MiB at the end, peak 1561 MiB |

Store operations, postgres (seconds -4.234 to 40.241): {epoch=44.474632024765015, xact_commit=367966, xact_rollback=0, tup_inserted=268470, tup_updated=525045, tup_deleted=6, tup_fetched=1230375, tup_returned=1384143, blks_read=19, blks_hit=7947010, wal_records=2387714, wal_fpi=4, wal_bytes=361101479, wal_buffers_full=0, wal_write=31169, wal_sync=31169, wal_write_time=201.241, wal_sync_time=38422.724, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.818 to 40.7): {wow.transfer.account.state=415613, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
