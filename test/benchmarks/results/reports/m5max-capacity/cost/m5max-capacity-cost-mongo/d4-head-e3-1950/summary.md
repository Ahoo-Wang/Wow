# m5max-capacity-cost-mongo-d4-head-e3-1950: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1950.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1950.0/s | 78000 | 0 | 9.6 ms | 26.1 ms | 109.1 ms | 137.2 ms | 153.7 ms | 143.4 ms |

Mode: clean.

Load generator: 0.32 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.56 | not read in clean mode (1414 MB at the end) | not read in clean mode (701 MB at the end) | 34 | 0.334 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 28.0% | not read in clean mode | 1760 MiB at the end, peak 1908 MiB |
| wow-e2e-bench-mongo | 85.1% | not read in clean mode | 2185 MiB at the end, peak 2353 MiB |

Store operations, mongo (seconds -3.859 to 40.452): {epoch=44.31099987030029, insert=257291, query=393, update=282129, delete=9, getmore=8, command=1244, log_sync=32273, log_sync_time_us=28029642, log_write=351625, transactions_committed=351622, wtime_waits=69692, wtime_ms=33596, write_ops=69692, write_latency_us=139043259, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.859 to 40.842): {wow.transfer.account.state=404470, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
