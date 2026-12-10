# m5max-capacity-sustainable-pg-e4-state-probe4: E4-state

state read by id from the snapshots; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 24600.1/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 24600.1/s | 738003 | 0 | 7.0 ms | 32.0 ms | 50.9 ms | 79.4 ms | 228.4 ms | 75.8 ms |

Mode: clean.

Load generator: 3.24 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.79 | not read in clean mode (1360 MB at the end) | not read in clean mode (475 MB at the end) | 53 | 0.063 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.5% | not read in clean mode | 855 MiB at the end, peak 1392 MiB |
| wow-e2e-bench-postgres | 103.4% | not read in clean mode | 556 MiB at the end, peak 925 MiB |

Store operations, postgres (seconds -4.75 to 30.154): {epoch=34.904083013534546, xact_commit=842550, xact_rollback=0, tup_inserted=13, tup_updated=842, tup_deleted=6, tup_fetched=847415, tup_returned=928180, blks_read=20, blks_hit=3574646, wal_records=22387, wal_fpi=2, wal_bytes=1784991, wal_buffers_full=0, wal_write=59, wal_sync=59, wal_write_time=0.9849999999999994, wal_sync_time=114.86200000000008, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.818 to 30.583): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
