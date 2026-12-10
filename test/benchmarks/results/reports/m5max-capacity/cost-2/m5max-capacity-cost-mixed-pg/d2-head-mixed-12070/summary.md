# m5max-capacity-cost-mixed-pg-d2-head-mixed-12070: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 12070.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12068.3/s | 482732 | 68 | 2.3 ms | 8.4 ms | 62.7 ms | 109.6 ms | 134.3 ms | 113.2 ms |

Errors: {E4-list:read-http-429-wow.query.busy=68}

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 6035.0/s | 241400 | 0 | 3.8 ms | 91.6 ms | 113.2 ms |
| E4-list | 1205.3/s | 48212 | 68 | 1.2 ms | 3.9 ms | 12.0 ms |
| E4-state | 4828.0/s | 193120 | 0 | 0.7 ms | 3.3 ms | 17.7 ms |

Mode: clean.

Load generator: 2.74 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.64 | not read in clean mode (1441 MB at the end) | not read in clean mode (313 MB at the end) | 63 | 0.201 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 40.2% | not read in clean mode | 1710 MiB at the end, peak 1960 MiB |
| wow-e2e-bench-postgres | 129.7% | not read in clean mode | 1019 MiB at the end, peak 1270 MiB |

Store operations, postgres (seconds -4.277 to 40.226): {epoch=44.503257036209106, xact_commit=380272, xact_rollback=0, tup_inserted=265982, tup_updated=538629, tup_deleted=6, tup_fetched=1794781, tup_returned=1934228, blks_read=20, blks_hit=8453754, wal_records=2405888, wal_fpi=3, wal_bytes=297657689, wal_buffers_full=0, wal_write=38105, wal_sync=38105, wal_write_time=266.617, wal_sync_time=37181.486, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.709 to 41.965): {wow.transfer.account.state=413367, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 1199 entries behind at the drain's first read, the oldest waiting 0.6 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
