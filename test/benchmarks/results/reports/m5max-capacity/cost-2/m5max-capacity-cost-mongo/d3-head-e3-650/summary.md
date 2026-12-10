# m5max-capacity-cost-mongo-d3-head-e3-650: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 650.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 650.0/s | 26000 | 0 | 8.0 ms | 74.2 ms | 174.1 ms | 201.7 ms | 213.7 ms | 205.8 ms |

Mode: clean.

Load generator: 0.14 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.96 | not read in clean mode (1403 MB at the end) | not read in clean mode (721 MB at the end) | 13 | 0.093 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.7% | not read in clean mode | 1413 MiB at the end, peak 1594 MiB |
| wow-e2e-bench-mongo | 53.6% | not read in clean mode | 1608 MiB at the end, peak 1775 MiB |

Store operations, mongo (seconds -4.013 to 40.371): {epoch=44.384000062942505, insert=85843, query=395, update=109511, delete=10, getmore=8, command=584, log_sync=31744, log_sync_time_us=28814284, log_write=179941, transactions_committed=179935, wtime_waits=73445, wtime_ms=46218, write_ops=73445, write_latency_us=149519899, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.873 to 40.77): {wow.transfer.account.state=135002, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
