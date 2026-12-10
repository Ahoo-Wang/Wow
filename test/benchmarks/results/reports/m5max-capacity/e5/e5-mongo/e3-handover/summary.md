# e5-mongo-e3-handover: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 8, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 14.2 ms | 23.0 ms | 28.0 ms | 593.9 ms | 719.1 ms | 719.1 ms |

Rerouted: 25 operations a node refused ran on the next node.

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.18 | not read in clean mode (1209 MB at the end) | not read in clean mode (507 MB at the end) | 2 | 0.009 s |
| node-2 | -1.07 | - | - | - | - |
| node-3 | 0.19 | not read in clean mode (1269 MB at the end) | not read in clean mode (546 MB at the end) | 2 | 0.007 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.5% | not read in clean mode | 654 MiB at the end, peak 1477 MiB |
| wow-e2e-bench-mongo | 34.3% | not read in clean mode | 1013 MiB at the end, peak 1344 MiB |

Store operations, mongo (seconds -4.594 to 90.275): {epoch=94.86900019645691, insert=14239, query=8671, update=57316, delete=55, getmore=1, command=956, log_sync=22444, log_sync_time_us=25638262, log_write=96001, transactions_committed=95995, wtime_waits=29323, wtime_ms=22202, write_ops=29313, write_latency_us=84143929, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.623 to 92.038): {wow.transfer.account.state=15610, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 19 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 1.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
