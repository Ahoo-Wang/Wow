# m5max-capacity-cost-mixed-pg-d2-head-mixed-12070: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12070.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12068.6/s | 482745 | 55 | 2.2 ms | 8.3 ms | 54.5 ms | 111.6 ms | 137.3 ms | 111.6 ms |

Errors: {E4-list:read-http-429-wow.query.busy=55}

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 6035.0/s | 241400 | 0 | 3.7 ms | 89.6 ms | 116.2 ms |
| E4-list | 1205.6/s | 48225 | 55 | 1.2 ms | 3.7 ms | 10.6 ms |
| E4-state | 4828.0/s | 193120 | 0 | 0.7 ms | 3.0 ms | 14.2 ms |

Mode: clean.

Load generator: 2.71 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.64 | not read in clean mode (1428 MB at the end) | not read in clean mode (454 MB at the end) | 60 | 0.192 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 43.1% | not read in clean mode | 1729 MiB at the end, peak 1876 MiB |
| wow-e2e-bench-postgres | 129.4% | not read in clean mode | 1111 MiB at the end, peak 1249 MiB |

Store operations, postgres (seconds -3.936 to 40.236): {epoch=44.172410011291504, xact_commit=379528, xact_rollback=0, tup_inserted=264749, tup_updated=535227, tup_deleted=6, tup_fetched=1781535, tup_returned=1947922, blks_read=19, blks_hit=8396383, wal_records=2393977, wal_fpi=2, wal_bytes=296131794, wal_buffers_full=0, wal_write=38781, wal_sync=38781, wal_write_time=265.36799999999994, wal_sync_time=36803.888999999996, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.762 to 40.678): {wow.transfer.account.state=414569, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
