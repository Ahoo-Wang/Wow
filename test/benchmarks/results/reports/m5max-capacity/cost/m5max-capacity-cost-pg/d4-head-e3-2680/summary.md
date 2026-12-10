# m5max-capacity-cost-pg-d4-head-e3-2680: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2680.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2680.0/s | 107200 | 0 | 5.0 ms | 16.4 ms | 72.2 ms | 121.9 ms | 144.4 ms | 127.5 ms |

Mode: clean.

Load generator: 0.49 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.59 | not read in clean mode (1430 MB at the end) | not read in clean mode (717 MB at the end) | 45 | 0.146 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 35.6% | not read in clean mode | 1806 MiB at the end, peak 2066 MiB |
| wow-e2e-bench-postgres | 89.4% | not read in clean mode | 1537 MiB at the end, peak 1547 MiB |

Store operations, postgres (seconds -3.544 to 40.203): {epoch=43.74743604660034, xact_commit=166018, xact_rollback=0, tup_inserted=347734, tup_updated=700558, tup_deleted=6, tup_fetched=1310429, tup_returned=3694303, blks_read=264, blks_hit=12087940, wal_records=3162134, wal_fpi=3, wal_bytes=456557281, wal_buffers_full=0, wal_write=54338, wal_sync=54338, wal_write_time=236.889, wal_sync_time=36884.556, checkpoint_buffers=0, bgwriter_buffers=5753, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.843 to 40.909): {wow.transfer.account.state=554205, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 4778 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 0.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
