# m5max-capacity-cost-mongo-d5-head-e1-large-1390: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1390.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1390.0/s | 55600 | 0 | 3.6 ms | 8.8 ms | 164.9 ms | 264.2 ms | 297.3 ms | 274.4 ms |

Mode: clean.

Load generator: 0.28 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.16 | not read in clean mode (1387 MB at the end) | not read in clean mode (243 MB at the end) | 21 | 0.226 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 27.6% | not read in clean mode | 1500 MiB at the end, peak 2577 MiB |
| wow-e2e-bench-mongo | 57.0% | not read in clean mode | 2423 MiB at the end, peak 3678 MiB |

Store operations, mongo (seconds -3.444 to 40.498): {epoch=43.94199991226196, insert=60394, query=392, update=84629, delete=9, getmore=8, command=466, log_sync=32179, log_sync_time_us=22202131, log_write=153650, transactions_committed=153645, wtime_waits=73708, wtime_ms=21365, write_ops=73708, write_latency_us=135253210, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.879 to 40.89): {wow.transfer.account.state=96244, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
