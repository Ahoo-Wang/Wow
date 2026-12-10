# m5max-capacity-cost-mongo-d1-head-e1-2770: E1

deposit, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 5, settleSeconds 8, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2770.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2770.0/s | 110800 | 0 | 3.0 ms | 7.0 ms | 11.6 ms | 89.6 ms | 124.4 ms | 113.2 ms |

Mode: clean.

Load generator: 0.37 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.15 | not read in clean mode (1402 MB at the end) | not read in clean mode (398 MB at the end) | 21 | 0.082 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 29.4% | not read in clean mode | 1653 MiB at the end, peak 1791 MiB |
| wow-e2e-bench-mongo | 72.1% | not read in clean mode | 1679 MiB at the end, peak 1833 MiB |

Store operations, mongo (seconds -3.938 to 40.424): {epoch=44.36199998855591, insert=121730, query=410, update=146547, delete=10, getmore=9, command=716, log_sync=36366, log_sync_time_us=22599437, log_write=228156, transactions_committed=228151, wtime_waits=85660, wtime_ms=14772, write_ops=85660, write_latency_us=143592164, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.868 to 42.176): {wow.transfer.account.state=191800, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 340 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
