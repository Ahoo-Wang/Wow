# m5max-capacity-cost-mongo-d7-head-e2-1390: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1390.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1390.0/s | 55600 | 0 | 5.7 ms | 12.0 ms | 71.2 ms | 228.4 ms | 261.8 ms | 247.8 ms |

Mode: clean.

Load generator: 0.36 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.02 | not read in clean mode (1402 MB at the end) | not read in clean mode (347 MB at the end) | 20 | 0.075 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 28.4% | not read in clean mode | 807 MiB at the end, peak 1537 MiB |
| wow-e2e-bench-mongo | 70.4% | not read in clean mode | 1336 MiB at the end, peak 1575 MiB |

Store operations, mongo (seconds -4.138 to 40.377): {epoch=44.514999866485596, insert=61358, query=61757, update=86171, delete=8, getmore=8, command=482, log_sync=36284, log_sync_time_us=24359775, log_write=165274, transactions_committed=165269, wtime_waits=82503, wtime_ms=21873, write_ops=82503, write_latency_us=141620743, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.861 to 42.128): {wow.transfer.account.state=96015, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 238 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
