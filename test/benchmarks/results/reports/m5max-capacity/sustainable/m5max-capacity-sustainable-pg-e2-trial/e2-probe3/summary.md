# m5max-capacity-sustainable-pg-e2-trial-e2-probe3: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 14322.5/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 14309.0/s | 429269 | 406 | 54.8 ms | 79.4 ms | 105.5 ms | 183.3 ms | 274.5 ms | 199.7 ms |

Errors: {generator-overload=406}

Mode: clean.

Load generator: 3.33 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 5.50 | not read in clean mode (1551 MB at the end) | not read in clean mode (904 MB at the end) | 100 | 0.393 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 40.6% | not read in clean mode | 2272 MiB at the end, peak 2400 MiB |
| wow-e2e-bench-postgres | 151.1% | not read in clean mode | 2653 MiB at the end, peak 2654 MiB |

Store operations, postgres (seconds -4.434 to 30.298): {epoch=34.731706857681274, xact_commit=511656, xact_rollback=0, tup_inserted=489180, tup_updated=649404, tup_deleted=6, tup_fetched=1761032, tup_returned=1905952, blks_read=32999, blks_hit=12619106, wal_records=3581327, wal_fpi=2, wal_bytes=623385291, wal_buffers_full=0, wal_write=9244, wal_sync=9244, wal_write_time=85.258, wal_sync_time=12078.308, checkpoint_buffers=0, bgwriter_buffers=14687, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.819 to 31.01): {wow.transfer.account.state=833483, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.5 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
