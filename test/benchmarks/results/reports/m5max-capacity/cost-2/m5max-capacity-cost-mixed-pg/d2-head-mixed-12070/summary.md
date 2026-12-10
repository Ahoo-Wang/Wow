# m5max-capacity-cost-mixed-pg-d2-head-mixed-12070: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12070.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12068.8/s | 482751 | 49 | 2.2 ms | 8.1 ms | 55.8 ms | 111.1 ms | 132.8 ms | 113.7 ms |

Errors: {E4-list:read-http-429-wow.query.busy=49}

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 6035.0/s | 241400 | 0 | 3.6 ms | 87.0 ms | 116.7 ms |
| E4-list | 1205.8/s | 48231 | 49 | 1.2 ms | 3.5 ms | 9.1 ms |
| E4-state | 4828.0/s | 193120 | 0 | 0.7 ms | 2.8 ms | 12.9 ms |

Mode: clean.

Load generator: 2.74 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.58 | not read in clean mode (1406 MB at the end) | not read in clean mode (839 MB at the end) | 59 | 0.176 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 40.9% | not read in clean mode | 1773 MiB at the end, peak 2021 MiB |
| wow-e2e-bench-postgres | 127.7% | not read in clean mode | 1241 MiB at the end, peak 1315 MiB |

Store operations, postgres (seconds -3.551 to 40.195): {epoch=43.74607801437378, xact_commit=371728, xact_rollback=0, tup_inserted=260582, tup_updated=526024, tup_deleted=6, tup_fetched=1740807, tup_returned=1986040, blks_read=19, blks_hit=8338350, wal_records=2355175, wal_fpi=2, wal_bytes=291887166, wal_buffers_full=0, wal_write=36904, wal_sync=36904, wal_write_time=251.683, wal_sync_time=36540.326, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.789 to 41.911): {wow.transfer.account.state=414686, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 2755 entries behind at the drain's first read, the oldest waiting 0.8 s; caught up 1.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
