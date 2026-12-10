# m5max-capacity-sustainable-pg-e4-state-probe3: E4-state

state read by id from the snapshots; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 22960.1/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 22960.1/s | 688803 | 0 | 3.2 ms | 16.2 ms | 22.9 ms | 41.7 ms | 95.7 ms | 38.9 ms |

Mode: clean.

Load generator: 3.13 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.44 | not read in clean mode (1364 MB at the end) | not read in clean mode (753 MB at the end) | 49 | 0.053 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.9% | not read in clean mode | 589 MiB at the end, peak 1455 MiB |
| wow-e2e-bench-postgres | 94.3% | not read in clean mode | 545 MiB at the end, peak 975 MiB |

Store operations, postgres (seconds -4.752 to 30.137): {epoch=34.8895800113678, xact_commit=783883, xact_rollback=0, tup_inserted=13, tup_updated=777, tup_deleted=6, tup_fetched=788528, tup_returned=868132, blks_read=19, blks_hit=3339310, wal_records=22345, wal_fpi=0, wal_bytes=1780171, wal_buffers_full=0, wal_write=53, wal_sync=53, wal_write_time=0.9579999999999984, wal_sync_time=107.63500000000113, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.788 to 30.576): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.3 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
