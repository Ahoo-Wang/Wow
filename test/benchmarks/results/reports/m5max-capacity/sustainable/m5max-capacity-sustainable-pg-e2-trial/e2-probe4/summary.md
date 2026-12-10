# m5max-capacity-sustainable-pg-e2-trial-e2-probe4: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 15345.6/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 15345.6/s | 460368 | 0 | 71.2 ms | 107.0 ms | 128.0 ms | 154.6 ms | 232.8 ms | 159.7 ms |

Mode: clean.

Load generator: 3.54 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 5.67 | not read in clean mode (1519 MB at the end) | not read in clean mode (749 MB at the end) | 108 | 0.453 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 37.7% | not read in clean mode | 1992 MiB at the end, peak 2200 MiB |
| wow-e2e-bench-postgres | 152.4% | not read in clean mode | 2058 MiB at the end, peak 2466 MiB |

Store operations, postgres (seconds -4.421 to 30.453): {epoch=34.873204946517944, xact_commit=539958, xact_rollback=0, tup_inserted=524352, tup_updated=641720, tup_deleted=6, tup_fetched=1786076, tup_returned=1916875, blks_read=41351, blks_hit=13219726, wal_records=3714244, wal_fpi=3, wal_bytes=661102106, wal_buffers_full=0, wal_write=6324, wal_sync=6324, wal_write_time=79.34800000000001, wal_sync_time=9169.810999999998, checkpoint_buffers=0, bgwriter_buffers=15776, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.799 to 31.302): {wow.transfer.account.state=896044, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 3199 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 1.0 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
