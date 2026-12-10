# m5max-capacity-cost-mongo-d7-head-e2-1390: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1390.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1390.0/s | 55600 | 0 | 4.9 ms | 10.7 ms | 23.8 ms | 118.8 ms | 141.5 ms | 135.2 ms |

Mode: clean.

Load generator: 0.39 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.21 | not read in clean mode (1415 MB at the end) | not read in clean mode (253 MB at the end) | 21 | 0.169 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.7% | not read in clean mode | 846 MiB at the end, peak 1532 MiB |
| wow-e2e-bench-mongo | 61.0% | not read in clean mode | 1338 MiB at the end, peak 1558 MiB |

Store operations, mongo (seconds -4.224 to 40.397): {epoch=44.62100005149841, insert=61476, query=61875, update=86287, delete=10, getmore=8, command=484, log_sync=43842, log_sync_time_us=22871014, log_write=177757, transactions_committed=177752, wtime_waits=93143, wtime_ms=8114, write_ops=93145, write_latency_us=132015187, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.863 to 40.796): {wow.transfer.account.state=96062, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
