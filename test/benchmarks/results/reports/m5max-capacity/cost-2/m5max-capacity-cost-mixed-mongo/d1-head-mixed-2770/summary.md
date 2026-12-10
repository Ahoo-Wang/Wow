# m5max-capacity-cost-mixed-mongo-d1-head-mixed-2770: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2770.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2770.0/s | 110800 | 0 | 0.9 ms | 4.7 ms | 6.7 ms | 41.2 ms | 110.5 ms | 96.3 ms |

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 1385.0/s | 55400 | 0 | 2.2 ms | 8.1 ms | 79.4 ms |
| E4-list | 277.0/s | 11080 | 0 | 0.4 ms | 1.0 ms | 12.1 ms |
| E4-state | 1108.0/s | 44320 | 0 | 0.3 ms | 0.9 ms | 13.2 ms |

Mode: clean.

Load generator: 0.32 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.97 | not read in clean mode (1400 MB at the end) | not read in clean mode (297 MB at the end) | 21 | 0.061 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 28.4% | not read in clean mode | 1152 MiB at the end, peak 1621 MiB |
| wow-e2e-bench-mongo | 69.4% | not read in clean mode | 1396 MiB at the end, peak 1565 MiB |

Store operations, mongo (seconds -4.217 to 40.354): {epoch=44.57100009918213, insert=61253, query=61647, update=86532, delete=10, getmore=8, command=487, log_sync=39002, log_sync_time_us=22182669, log_write=170972, transactions_committed=170966, wtime_waits=88355, wtime_ms=11156, write_ops=88357, write_latency_us=136353749, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.832 to 41.097): {wow.transfer.account.state=95809, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
