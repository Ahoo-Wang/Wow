# m5max-capacity-sustainable-mongo-e4-state-probe4: E4-state

state read by id from the snapshots; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 35167.7/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 35058.1/s | 1051742 | 3289 | 34.6 ms | 54.3 ms | 117.2 ms | 240.6 ms | 773.7 ms | 187.4 ms |

Errors: {generator-overload=3289}

Mode: clean.

Load generator: 3.20 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 5.11 | not read in clean mode (1420 MB at the end) | not read in clean mode (632 MB at the end) | 139 | 0.195 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 30.9% | not read in clean mode | 649 MiB at the end, peak 1348 MiB |
| wow-e2e-bench-mongo | 285.9% | not read in clean mode | 953 MiB at the end, peak 1352 MiB |

Store operations, mongo (seconds -4.271 to 30.281): {epoch=34.55200004577637, insert=0, query=1203330, update=32, delete=6, getmore=6, command=185, log_sync=46, log_sync_time_us=156000, log_write=837, transactions_committed=832, wtime_waits=38, wtime_ms=73, write_ops=38, write_latency_us=127957, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.775 to 31.026): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
