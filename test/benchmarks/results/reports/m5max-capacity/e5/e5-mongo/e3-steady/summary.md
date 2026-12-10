# e5-mongo-e3-steady: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 7, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 14.1 ms | 21.9 ms | 24.8 ms | 29.6 ms | 45.0 ms | 45.0 ms |

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1263 MB at the end) | not read in clean mode (334 MB at the end) | 2 | 0.012 s |
| node-2 | 0.16 | not read in clean mode (1243 MB at the end) | not read in clean mode (639 MB at the end) | 1 | 0.002 s |
| node-3 | 0.18 | not read in clean mode (1286 MB at the end) | not read in clean mode (446 MB at the end) | 2 | 0.011 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 24.8% | not read in clean mode | 663 MiB at the end, peak 1467 MiB |
| wow-e2e-bench-mongo | 34.2% | not read in clean mode | 945 MiB at the end, peak 1303 MiB |

Store operations, mongo (seconds -4.607 to 90.307): {epoch=94.91400003433228, insert=14190, query=2486, update=57242, delete=53, getmore=0, command=706, log_sync=22287, log_sync_time_us=26336510, log_write=95688, transactions_committed=95683, wtime_waits=29026, wtime_ms=23980, write_ops=29026, write_latency_us=86968129, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.62 to 92.048): {wow.transfer.account.state=15609, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 5 entries behind at the drain's first read, the oldest waiting 0.8 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
