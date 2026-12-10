# m5max-capacity-sustainable-pg-e4-state-probe5: E4-state

state read by id from the snapshots; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 25420.1/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 25238.5/s | 757155 | 5448 | 74.8 ms | 155.6 ms | 227.3 ms | 315.4 ms | 548.8 ms | 255.0 ms |

Errors: {generator-overload=5448}

Mode: clean.

Load generator: 3.64 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 4.31 | not read in clean mode (1400 MB at the end) | not read in clean mode (509 MB at the end) | 56 | 0.121 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 36.1% | not read in clean mode | 1018 MiB at the end, peak 1861 MiB |
| wow-e2e-bench-postgres | 112.6% | not read in clean mode | 547 MiB at the end, peak 1049 MiB |

Store operations, postgres (seconds -4.734 to 30.167): {epoch=34.9009690284729, xact_commit=883888, xact_rollback=0, tup_inserted=13, tup_updated=777, tup_deleted=6, tup_fetched=888381, tup_returned=972499, blks_read=19, blks_hit=3746569, wal_records=22300, wal_fpi=0, wal_bytes=1766973, wal_buffers_full=0, wal_write=53, wal_sync=53, wal_write_time=1.2309999999999945, wal_sync_time=102.6859999999997, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.79 to 30.607): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
