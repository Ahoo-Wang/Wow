# m5max-capacity-cost-mongo-d4-head-e3-1950: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1950.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1950.0/s | 78000 | 0 | 12.2 ms | 85.0 ms | 132.1 ms | 220.2 ms | 251.5 ms | 235.5 ms |

Mode: clean.

Load generator: 0.30 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.42 | not read in clean mode (1429 MB at the end) | not read in clean mode (502 MB at the end) | 33 | 0.200 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.5% | not read in clean mode | 1850 MiB at the end, peak 2032 MiB |
| wow-e2e-bench-mongo | 88.4% | not read in clean mode | 2581 MiB at the end, peak 2581 MiB |

Store operations, mongo (seconds -4.013 to 40.464): {epoch=44.47699999809265, insert=257597, query=394, update=281312, delete=10, getmore=8, command=1249, log_sync=26653, log_sync_time_us=32385395, log_write=338412, transactions_committed=338407, wtime_waits=56665, wtime_ms=57345, write_ops=56665, write_latency_us=147834332, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.851 to 41.23): {wow.transfer.account.state=404772, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
