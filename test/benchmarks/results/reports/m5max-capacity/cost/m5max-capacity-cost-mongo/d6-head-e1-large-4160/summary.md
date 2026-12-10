# m5max-capacity-cost-mongo-d6-head-e1-large-4160: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4160.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4160.0/s | 166400 | 0 | 5.2 ms | 38.9 ms | 108.0 ms | 178.2 ms | 216.0 ms | 200.7 ms |

Mode: clean.

Load generator: 0.77 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.61 | not read in clean mode (1416 MB at the end) | not read in clean mode (588 MB at the end) | 55 | 0.174 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 36.9% | not read in clean mode | 3569 MiB at the end, peak 3569 MiB |
| wow-e2e-bench-mongo | 105.3% | not read in clean mode | 4573 MiB at the end, peak 4741 MiB |

Store operations, mongo (seconds -3.361 to 41.491): {epoch=44.85199999809265, insert=180414, query=396, update=205258, delete=10, getmore=8, command=947, log_sync=26674, log_sync_time_us=28459892, log_write=262921, transactions_committed=262916, wtime_waits=59008, wtime_ms=40514, write_ops=59008, write_latency_us=139644155, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.839 to 41.889): {wow.transfer.account.state=286990, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
