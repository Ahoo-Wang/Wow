# e5-mongo-e1-steady: E1

deposit, answered once stored; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 150.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150.0/s | 13500 | 0 | 5.7 ms | 9.5 ms | 12.5 ms | 23.2 ms | 48.1 ms | 44.0 ms |

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.14 | not read in clean mode (1258 MB at the end) | not read in clean mode (590 MB at the end) | 2 | 0.007 s |
| node-2 | 0.14 | not read in clean mode (1232 MB at the end) | not read in clean mode (529 MB at the end) | 1 | 0.004 s |
| node-3 | 0.16 | not read in clean mode (1259 MB at the end) | not read in clean mode (377 MB at the end) | 2 | 0.020 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.3% | not read in clean mode | 681 MiB at the end, peak 1470 MiB |
| wow-e2e-bench-mongo | 34.3% | not read in clean mode | 1107 MiB at the end, peak 1484 MiB |

Store operations, mongo (seconds -4.571 to 90.343): {epoch=94.91400003433228, insert=14186, query=2512, update=62962, delete=56, getmore=0, command=700, log_sync=26714, log_sync_time_us=31320909, log_write=105847, transactions_committed=105842, wtime_waits=29026, wtime_ms=21867, write_ops=29026, write_latency_us=79814705, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.625 to 90.753): {wow.transfer.account.state=15608, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
