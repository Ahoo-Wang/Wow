# e5-mongo-e1-steady: E1

deposit, answered once stored; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 150.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150.0/s | 13500 | 0 | 5.6 ms | 9.3 ms | 11.3 ms | 16.6 ms | 36.1 ms | 30.0 ms |

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.14 | not read in clean mode (1270 MB at the end) | not read in clean mode (607 MB at the end) | 2 | 0.007 s |
| node-2 | 0.14 | not read in clean mode (1237 MB at the end) | not read in clean mode (649 MB at the end) | 4 | 0.016 s |
| node-3 | 0.16 | not read in clean mode (1271 MB at the end) | not read in clean mode (319 MB at the end) | 2 | 0.011 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.6% | not read in clean mode | 664 MiB at the end, peak 1422 MiB |
| wow-e2e-bench-mongo | 34.1% | not read in clean mode | 1273 MiB at the end, peak 1392 MiB |

Store operations, mongo (seconds -4.58 to 90.349): {epoch=94.92899990081787, insert=14187, query=2513, update=63552, delete=54, getmore=0, command=704, log_sync=26738, log_sync_time_us=30338502, log_write=106485, transactions_committed=106479, wtime_waits=29034, wtime_ms=19853, write_ops=29034, write_latency_us=78284888, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.633 to 92.12): {wow.transfer.account.state=15613, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 5 entries behind at the drain's first read, the oldest waiting 0.8 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
