# m5max-capacity-sustainable-pg-e2-trial-e2-probe5: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 15857.1/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 15803.4/s | 474101 | 1612 | 86.5 ms | 127.5 ms | 151.6 ms | 231.4 ms | 346.4 ms | 250.9 ms |

Errors: {generator-overload=1612}

Mode: clean.

Load generator: 3.71 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 5.82 | not read in clean mode (1516 MB at the end) | not read in clean mode (664 MB at the end) | 112 | 0.474 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 37.1% | not read in clean mode | 2266 MiB at the end, peak 2389 MiB |
| wow-e2e-bench-postgres | 152.8% | not read in clean mode | 2666 MiB at the end, peak 2669 MiB |

Store operations, postgres (seconds -4.486 to 30.232): {epoch=34.7179651260376, xact_commit=549242, xact_rollback=0, tup_inserted=537696, tup_updated=630005, tup_deleted=6, tup_fetched=1777109, tup_returned=1903725, blks_read=46262, blks_hit=13391553, wal_records=3750572, wal_fpi=2, wal_bytes=674449905, wal_buffers_full=0, wal_write=4777, wal_sync=4777, wal_write_time=70.74600000000001, wal_sync_time=7553.933000000001, checkpoint_buffers=0, bgwriter_buffers=15967, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.757 to 30.678): {wow.transfer.account.state=919264, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
