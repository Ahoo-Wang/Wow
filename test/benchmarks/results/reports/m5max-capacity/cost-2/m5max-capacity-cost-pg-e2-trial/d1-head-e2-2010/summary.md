# m5max-capacity-cost-pg-e2-trial-d1-head-e2-2010: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2010.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2010.0/s | 80400 | 0 | 2.4 ms | 11.3 ms | 93.2 ms | 120.8 ms | 137.2 ms | 126.0 ms |

Mode: clean.

Load generator: 0.45 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.40 | not read in clean mode (1348 MB at the end) | not read in clean mode (446 MB at the end) | 21 | 0.064 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.2% | not read in clean mode | 829 MiB at the end, peak 1576 MiB |
| wow-e2e-bench-postgres | 55.8% | not read in clean mode | 831 MiB at the end, peak 1059 MiB |

Store operations, postgres (seconds -3.54 to 40.169): {epoch=43.708925008773804, xact_commit=226817, xact_rollback=0, tup_inserted=87541, tup_updated=198520, tup_deleted=6, tup_fetched=393112, tup_returned=464691, blks_read=19, blks_hit=2651362, wal_records=884828, wal_fpi=2, wal_bytes=119822727, wal_buffers_full=0, wal_write=62814, wal_sync=62814, wal_write_time=267.898, wal_sync_time=41363.12, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.85 to 40.61): {wow.transfer.account.state=138691, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
