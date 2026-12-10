# cliff-e3-mongo-s6-500: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 500.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 500.0/s | 30000 | 0 | 5.3 ms | 11.0 ms | 20.2 ms | 120.3 ms | 144.1 ms | 134.1 ms |

Mode: clean.

Load generator: 0.15 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.08 | not read in clean mode (1364 MB at the end) | not read in clean mode (700 MB at the end) | 18 | 0.197 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.7% | not read in clean mode | 813 MiB at the end, peak 1555 MiB |
| wow-e2e-bench-mongo | 51.2% | not read in clean mode | 1406 MiB at the end, peak 1598 MiB |

Store operations, mongo (seconds -4.562 to 60.346): {epoch=64.9079999923706, insert=96883, query=583, update=133240, delete=11, getmore=12, command=741, log_sync=61063, log_sync_time_us=32700152, log_write=269504, transactions_committed=269499, wtime_waits=144127, wtime_ms=14484, write_ops=144127, write_latency_us=201593528, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -9.887 to 60.737): {wow.transfer.account.state=103954, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
