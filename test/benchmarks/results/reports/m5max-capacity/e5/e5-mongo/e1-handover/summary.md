# e5-mongo-e1-handover: E1

deposit, answered once stored; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 150.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150.0/s | 13500 | 0 | 5.7 ms | 10.1 ms | 12.7 ms | 38.9 ms | 205.0 ms | 144.4 ms |

Rerouted: 25 operations a node refused ran on the next node.

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1202 MB at the end) | not read in clean mode (399 MB at the end) | 2 | 0.006 s |
| node-2 | -1.07 | - | - | - | - |
| node-3 | 0.17 | not read in clean mode (1262 MB at the end) | not read in clean mode (625 MB at the end) | 2 | 0.006 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.8% | not read in clean mode | 648 MiB at the end, peak 1431 MiB |
| wow-e2e-bench-mongo | 35.4% | not read in clean mode | 1024 MiB at the end, peak 1312 MiB |

Store operations, mongo (seconds -4.575 to 90.298): {epoch=94.87299990653992, insert=14236, query=11250, update=63077, delete=55, getmore=1, command=977, log_sync=26715, log_sync_time_us=28944489, log_write=106047, transactions_committed=106042, wtime_waits=29362, wtime_ms=17636, write_ops=29352, write_latency_us=76815047, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.623 to 92.05): {wow.transfer.account.state=15608, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 12 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
