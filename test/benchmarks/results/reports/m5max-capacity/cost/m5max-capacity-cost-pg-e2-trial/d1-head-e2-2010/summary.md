# m5max-capacity-cost-pg-e2-trial-d1-head-e2-2010: E2

deposit answered at the snapshot, then a state read that shows it; backend postgres, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka postgres, storeWriteIops , primed true, primeSeconds 4, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2010.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2010.0/s | 80400 | 0 | 2.3 ms | 8.6 ms | 75.8 ms | 111.6 ms | 133.0 ms | 117.2 ms |

Mode: clean.

Load generator: 0.44 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.36 | not read in clean mode (1390 MB at the end) | not read in clean mode (552 MB at the end) | 21 | 0.065 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 32.4% | not read in clean mode | 785 MiB at the end, peak 1495 MiB |
| wow-e2e-bench-postgres | 55.8% | not read in clean mode | 733 MiB at the end, peak 1065 MiB |

Store operations, postgres (seconds -3.196 to 40.219): {epoch=43.41489601135254, xact_commit=226582, xact_rollback=0, tup_inserted=87049, tup_updated=198279, tup_deleted=6, tup_fetched=374358, tup_returned=465129, blks_read=19, blks_hit=2590380, wal_records=881628, wal_fpi=2, wal_bytes=119240005, wal_buffers_full=0, wal_write=62751, wal_sync=62751, wal_write_time=269.43600000000004, wal_sync_time=40947.38500000001, checkpoint_buffers=0, bgwriter_buffers=0, checkpoints_timed=0, checkpoints_requested=0, autovacuums=5, autoanalyzes=6}
Store operations, kafkaEndOffsets (seconds -29.857 to 40.675): {wow.transfer.account.state=138760, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.4 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
