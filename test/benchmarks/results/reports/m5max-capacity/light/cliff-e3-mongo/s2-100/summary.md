# cliff-e3-mongo-s2-100: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 100.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 100.0/s | 6000 | 0 | 6.2 ms | 9.2 ms | 11.8 ms | 26.9 ms | 44.2 ms | 35.6 ms |

Mode: clean.

Load generator: 0.08 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.35 | not read in clean mode (1358 MB at the end) | not read in clean mode (200 MB at the end) | 5 | 0.053 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 23.2% | not read in clean mode | 617 MiB at the end, peak 1464 MiB |
| wow-e2e-bench-mongo | 24.1% | not read in clean mode | 1028 MiB at the end, peak 1301 MiB |

Store operations, mongo (seconds -4.659 to 60.325): {epoch=64.98400020599365, insert=19396, query=582, update=54844, delete=12, getmore=12, command=429, log_sync=32858, log_sync_time_us=29276372, log_write=108554, transactions_committed=108549, wtime_waits=38975, wtime_ms=16048, write_ops=38975, write_latency_us=66156027, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -9.893 to 61.045): {wow.transfer.account.state=20775, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
