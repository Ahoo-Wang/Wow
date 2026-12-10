# m5max-capacity-cost-mixed-pg-d1-head-mixed-4020: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4020.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4020.0/s | 160800 | 0 | 0.9 ms | 4.9 ms | 17.3 ms | 101.9 ms | 124.0 ms | 111.1 ms |

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 2010.0/s | 80400 | 0 | 1.6 ms | 61.7 ms | 107.5 ms |
| E4-list | 402.0/s | 16080 | 0 | 0.6 ms | 1.4 ms | 9.4 ms |
| E4-state | 1608.0/s | 64320 | 0 | 0.3 ms | 0.8 ms | 7.3 ms |

Mode: clean.

Load generator: 0.60 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.43 | not read in clean mode (1404 MB at the end) | not read in clean mode (242 MB at the end) | 22 | 0.064 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.2% | not read in clean mode | 1063 MiB at the end, peak 1494 MiB |
| wow-e2e-bench-postgres | 60.6% | not read in clean mode | 796 MiB at the end, peak 1044 MiB |

Store operations, postgres (seconds -4.105 to 40.218): {epoch=44.32308793067932, xact_commit=237818, xact_rollback=0, tup_inserted=88692, tup_updated=201959, tup_deleted=6, tup_fetched=554238, tup_returned=653166, blks_read=19, blks_hit=2791658, wal_records=897091, wal_fpi=3, wal_bytes=100694968, wal_buffers_full=0, wal_write=68118, wal_sync=68118, wal_write_time=288.678, wal_sync_time=41743.625, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.82 to 41.948): {wow.transfer.account.state=138515, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 850 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
