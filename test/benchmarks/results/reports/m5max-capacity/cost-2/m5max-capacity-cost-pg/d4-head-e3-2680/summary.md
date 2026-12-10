# m5max-capacity-cost-pg-d4-head-e3-2680: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2680.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2680.0/s | 107200 | 0 | 11.3 ms | 135.2 ms | 191.5 ms | 214.0 ms | 235.0 ms | 219.1 ms |

Mode: clean.

Load generator: 0.43 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.14 | not read in clean mode (1409 MB at the end) | not read in clean mode (664 MB at the end) | 42 | 0.143 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.9% | not read in clean mode | 1795 MiB at the end, peak 2136 MiB |
| wow-e2e-bench-postgres | 69.6% | not read in clean mode | 1487 MiB at the end, peak 1631 MiB |

Store operations, postgres (seconds -3.828 to 40.213): {epoch=44.0405650138855, xact_commit=108956, xact_rollback=0, tup_inserted=349995, tup_updated=649999, tup_deleted=6, tup_fetched=1228215, tup_returned=1415929, blks_read=282, blks_hit=9411447, wal_records=3012369, wal_fpi=3, wal_bytes=450947853, wal_buffers_full=0, wal_write=32487, wal_sync=32487, wal_write_time=158.07, wal_sync_time=39434.119999999995, checkpoint_buffers=0, bgwriter_buffers=5863, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.848 to 40.653): {wow.transfer.account.state=555052, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
