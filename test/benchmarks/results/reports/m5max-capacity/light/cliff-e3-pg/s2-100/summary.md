# cliff-e3-pg-s2-100: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 100.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 100.0/s | 6000 | 0 | 5.8 ms | 7.3 ms | 11.6 ms | 22.5 ms | 31.9 ms | 22.9 ms |

Mode: clean.

Load generator: 0.10 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.41 | not read in clean mode (1345 MB at the end) | not read in clean mode (402 MB at the end) | 3 | 0.043 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.1% | not read in clean mode | 804 MiB at the end, peak 1420 MiB |
| wow-e2e-bench-postgres | 13.2% | not read in clean mode | 598 MiB at the end, peak 954 MiB |

Store operations, postgres (seconds -4.779 to 60.177): {epoch=64.9556930065155, xact_commit=39283, xact_rollback=0, tup_inserted=19261, tup_updated=74712, tup_deleted=6, tup_fetched=121570, tup_returned=154283, blks_read=19, blks_hit=717892, wal_records=246100, wal_fpi=3, wal_bytes=29908867, wal_buffers_full=0, wal_write=19562, wal_sync=19562, wal_write_time=83.643, wal_sync_time=20857.359000000004, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -9.895 to 60.911): {wow.transfer.account.state=20800, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
