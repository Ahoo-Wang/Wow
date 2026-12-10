# m5max-capacity-cost-mongo-d5-head-e1-large-1390: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1390.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1390.0/s | 55600 | 0 | 3.4 ms | 7.6 ms | 64.0 ms | 194.6 ms | 250.9 ms | 228.4 ms |

Mode: clean.

Load generator: 0.24 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.00 | not read in clean mode (1388 MB at the end) | not read in clean mode (418 MB at the end) | 21 | 0.147 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.8% | not read in clean mode | 1700 MiB at the end, peak 2362 MiB |
| wow-e2e-bench-mongo | 59.9% | not read in clean mode | 2610 MiB at the end, peak 3549 MiB |

Store operations, mongo (seconds -3.703 to 40.53): {epoch=44.23300004005432, insert=60754, query=393, update=85566, delete=10, getmore=8, command=478, log_sync=33930, log_sync_time_us=21157808, log_write=158765, transactions_committed=158760, wtime_waits=78017, wtime_ms=13016, write_ops=78019, write_latency_us=136610048, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.881 to 41.239): {wow.transfer.account.state=96234, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.0 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
