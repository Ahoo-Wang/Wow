# e5-mongo-e3-handover: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 12.0 ms | 19.2 ms | 24.7 ms | 557.1 ms | 782.0 ms | 782.0 ms |

Rerouted: 25 operations a node refused ran on the next node.

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.17 | not read in clean mode (1271 MB at the end) | not read in clean mode (431 MB at the end) | 2 | 0.006 s |
| node-2 | -1.07 | - | - | - | - |
| node-3 | 0.19 | not read in clean mode (1278 MB at the end) | not read in clean mode (633 MB at the end) | 2 | 0.012 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.6% | not read in clean mode | 811 MiB at the end, peak 1585 MiB |
| wow-e2e-bench-mongo | 33.8% | not read in clean mode | 1057 MiB at the end, peak 1300 MiB |

Store operations, mongo (seconds -4.584 to 90.278): {epoch=94.86199998855591, insert=14236, query=8690, update=57226, delete=54, getmore=1, command=959, log_sync=23018, log_sync_time_us=25883932, log_write=96478, transactions_committed=96473, wtime_waits=29315, wtime_ms=21409, write_ops=29305, write_latency_us=78142571, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.603 to 90.67): {wow.transfer.account.state=15608, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
