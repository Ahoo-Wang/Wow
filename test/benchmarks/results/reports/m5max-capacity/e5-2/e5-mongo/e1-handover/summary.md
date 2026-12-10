# e5-mongo-e1-handover: E1

deposit, answered once stored; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 150.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150.0/s | 13500 | 0 | 4.9 ms | 8.9 ms | 12.4 ms | 30.5 ms | 146.6 ms | 93.7 ms |

Rerouted: 25 operations a node refused ran on the next node.

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1260 MB at the end) | not read in clean mode (495 MB at the end) | 2 | 0.015 s |
| node-2 | -1.06 | - | - | - | - |
| node-3 | 0.17 | not read in clean mode (1231 MB at the end) | not read in clean mode (509 MB at the end) | 2 | 0.007 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.8% | not read in clean mode | 678 MiB at the end, peak 1467 MiB |
| wow-e2e-bench-mongo | 34.2% | not read in clean mode | 1062 MiB at the end, peak 1313 MiB |

Store operations, mongo (seconds -4.544 to 90.304): {epoch=94.84800004959106, insert=14231, query=11215, update=62928, delete=56, getmore=1, command=971, log_sync=27322, log_sync_time_us=29541561, log_write=106511, transactions_committed=106506, wtime_waits=29347, wtime_ms=17689, write_ops=29337, write_latency_us=72013359, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.626 to 92.05): {wow.transfer.account.state=15609, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 10 entries behind at the drain's first read, the oldest waiting 0.8 s; caught up 1.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
