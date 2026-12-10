# m5max-capacity-cost-pg-d5-head-e1-large-2010: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2010.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2010.0/s | 80400 | 0 | 1.8 ms | 6.0 ms | 51.7 ms | 160.8 ms | 212.9 ms | 191.5 ms |

Mode: clean.

Load generator: 0.31 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.26 | not read in clean mode (1393 MB at the end) | not read in clean mode (428 MB at the end) | 31 | 0.082 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.9% | not read in clean mode | 2131 MiB at the end, peak 2529 MiB |
| wow-e2e-bench-postgres | 69.5% | not read in clean mode | 2958 MiB at the end, peak 3428 MiB |

Store operations, postgres (seconds -3.717 to 40.857): {epoch=44.57390379905701, xact_commit=148610, xact_rollback=0, tup_inserted=622986, tup_updated=204081, tup_deleted=0, tup_fetched=301396, tup_returned=383559, blks_read=6809, blks_hit=3833820, wal_records=1949709, wal_fpi=2, wal_bytes=1109397278, wal_buffers_full=0, wal_write=66497, wal_sync=66497, wal_write_time=265.352, wal_sync_time=40499.829999999994, checkpoint_buffers=0, bgwriter_buffers=22000, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.865 to 41.559): {wow.transfer.account.state=138961, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.1 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
