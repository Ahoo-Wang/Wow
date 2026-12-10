# m5max-capacity-cost-mixed-pg-d1-head-mixed-4020: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4020.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4019.9/s | 160794 | 6 | 1.1 ms | 8.8 ms | 85.0 ms | 113.2 ms | 139.2 ms | 120.8 ms |

Errors: {E4-list:read-http-429-wow.query.busy=6}

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 2010.0/s | 80400 | 0 | 3.7 ms | 98.3 ms | 118.8 ms |
| E4-list | 401.9/s | 16074 | 6 | 0.6 ms | 1.6 ms | 23.6 ms |
| E4-state | 1608.0/s | 64320 | 0 | 0.3 ms | 1.0 ms | 22.9 ms |

Mode: clean.

Load generator: 0.57 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.31 | not read in clean mode (1388 MB at the end) | not read in clean mode (619 MB at the end) | 22 | 0.066 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 31.1% | not read in clean mode | 888 MiB at the end, peak 1669 MiB |
| wow-e2e-bench-postgres | 51.9% | not read in clean mode | 763 MiB at the end, peak 1026 MiB |

Store operations, postgres (seconds -4.507 to 40.214): {epoch=44.721874952316284, xact_commit=199409, xact_rollback=0, tup_inserted=89536, tup_updated=200335, tup_deleted=7, tup_fetched=587270, tup_returned=701816, blks_read=19, blks_hit=2872040, wal_records=891576, wal_fpi=4, wal_bytes=101756170, wal_buffers_full=0, wal_write=42084, wal_sync=42084, wal_write_time=195.674, wal_sync_time=42894.176999999996, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.837 to 40.65): {wow.transfer.account.state=138682, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
