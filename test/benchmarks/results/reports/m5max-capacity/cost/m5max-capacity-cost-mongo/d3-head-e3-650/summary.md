# m5max-capacity-cost-mongo-d3-head-e3-650: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 650.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 650.0/s | 26000 | 0 | 6.1 ms | 12.0 ms | 25.0 ms | 136.2 ms | 155.6 ms | 152.6 ms |

Mode: clean.

Load generator: 0.14 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.09 | not read in clean mode (1384 MB at the end) | not read in clean mode (296 MB at the end) | 15 | 0.185 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.9% | not read in clean mode | 798 MiB at the end, peak 1598 MiB |
| wow-e2e-bench-mongo | 54.7% | not read in clean mode | 1402 MiB at the end, peak 1772 MiB |

Store operations, mongo (seconds -4.046 to 40.387): {epoch=44.43299984931946, insert=85911, query=396, update=110730, delete=10, getmore=8, command=588, log_sync=38636, log_sync_time_us=23816586, log_write=197696, transactions_committed=197691, wtime_waits=92111, wtime_ms=18132, write_ops=92111, write_latency_us=141873943, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.869 to 42.126): {wow.transfer.account.state=134971, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 212 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
