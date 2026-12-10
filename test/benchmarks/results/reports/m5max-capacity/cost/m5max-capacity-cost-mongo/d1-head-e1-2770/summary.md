# m5max-capacity-cost-mongo-d1-head-e1-2770: E1

deposit, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2770.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2770.0/s | 110800 | 0 | 3.1 ms | 6.8 ms | 11.9 ms | 72.7 ms | 96.9 ms | 85.5 ms |

Mode: clean.

Load generator: 0.46 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.19 | not read in clean mode (1384 MB at the end) | not read in clean mode (589 MB at the end) | 21 | 0.111 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 29.1% | not read in clean mode | 1728 MiB at the end, peak 1942 MiB |
| wow-e2e-bench-mongo | 69.1% | not read in clean mode | 1687 MiB at the end, peak 1855 MiB |

Store operations, mongo (seconds -4.175 to 40.406): {epoch=44.58099985122681, insert=122384, query=395, update=147212, delete=7, getmore=8, command=723, log_sync=37516, log_sync_time_us=21985082, log_write=231857, transactions_committed=231853, wtime_waits=89510, wtime_ms=11517, write_ops=89510, write_latency_us=142712434, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.868 to 41.165): {wow.transfer.account.state=191134, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
