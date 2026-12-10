# m5max-capacity-sustainable-pg-e2-trial-e2-probe2: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12276.5/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12276.5/s | 368295 | 0 | 32.8 ms | 48.9 ms | 60.9 ms | 86.5 ms | 124.4 ms | 100.9 ms |

Mode: clean.

Load generator: 3.07 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 5.28 | not read in clean mode (1548 MB at the end) | not read in clean mode (526 MB at the end) | 86 | 0.316 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 40.7% | not read in clean mode | 1808 MiB at the end, peak 2186 MiB |
| wow-e2e-bench-postgres | 146.8% | not read in clean mode | 1797 MiB at the end, peak 2454 MiB |

Store operations, postgres (seconds -4.244 to 30.439): {epoch=34.68241286277771, xact_commit=463085, xact_rollback=0, tup_inserted=419747, tup_updated=677194, tup_deleted=6, tup_fetched=1725133, tup_returned=2157048, blks_read=17830, blks_hit=11855388, wal_records=3337714, wal_fpi=2, wal_bytes=546440797, wal_buffers_full=0, wal_write=16345, wal_sync=16345, wal_write_time=112.4, wal_sync_time=18283.156000000003, checkpoint_buffers=0, bgwriter_buffers=12150, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.84 to 30.9): {wow.transfer.account.state=713827, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
