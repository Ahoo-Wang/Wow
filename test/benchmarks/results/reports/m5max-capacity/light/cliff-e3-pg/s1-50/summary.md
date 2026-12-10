# cliff-e3-pg-s1-50: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 3000 | 0 | 8.9 ms | 12.6 ms | 16.1 ms | 43.3 ms | 59.1 ms | 59.1 ms |

Mode: clean.

Load generator: 0.07 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.29 | not read in clean mode (1345 MB at the end) | not read in clean mode (592 MB at the end) | 2 | 0.027 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.8% | not read in clean mode | 672 MiB at the end, peak 1398 MiB |
| wow-e2e-bench-postgres | 15.3% | not read in clean mode | 560 MiB at the end, peak 968 MiB |

Store operations, postgres (seconds -4.801 to 60.239): {epoch=65.04061913490295, xact_commit=20330, xact_rollback=0, tup_inserted=9723, tup_updated=50254, tup_deleted=6, tup_fetched=80681, tup_returned=117854, blks_read=19, blks_hit=498576, wal_records=150399, wal_fpi=3, wal_bytes=17088535, wal_buffers_full=0, wal_write=10056, wal_sync=10056, wal_write_time=111.39200000000001, wal_sync_time=13233.850999999999, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -9.883 to 60.983): {wow.transfer.account.state=10396, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 70 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
