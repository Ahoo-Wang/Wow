# cliff-e3-pg-s5-400: E3

transfer, answered once the saga's entry is stored on the target; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 400.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 400.0/s | 24000 | 0 | 2.1 ms | 19.8 ms | 101.9 ms | 126.5 ms | 143.0 ms | 140.3 ms |

Mode: clean.

Load generator: 0.12 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.89 | not read in clean mode (1378 MB at the end) | not read in clean mode (390 MB at the end) | 12 | 0.132 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.1% | not read in clean mode | 1059 MiB at the end, peak 1452 MiB |
| wow-e2e-bench-postgres | 25.6% | not read in clean mode | 666 MiB at the end, peak 1026 MiB |

Store operations, postgres (seconds -4.713 to 60.235): {epoch=64.94812393188477, xact_commit=133806, xact_rollback=0, tup_inserted=77429, tup_updated=192475, tup_deleted=6, tup_fetched=284351, tup_returned=367771, blks_read=19, blks_hit=2194451, wal_records=805403, wal_fpi=3, wal_bytes=106588787, wal_buffers_full=0, wal_write=61219, wal_sync=61219, wal_write_time=177.67000000000002, wal_sync_time=43143.168999999994, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -9.877 to 60.688): {wow.transfer.account.state=83057, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
