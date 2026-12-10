# m5max-capacity-cost-mongo-d3-head-e3-650: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 650.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 650.0/s | 26000 | 0 | 6.9 ms | 14.8 ms | 60.9 ms | 116.7 ms | 135.0 ms | 117.2 ms |

Mode: clean.

Load generator: 0.13 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.01 | not read in clean mode (1372 MB at the end) | not read in clean mode (721 MB at the end) | 14 | 0.098 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.7% | not read in clean mode | 1451 MiB at the end, peak 1874 MiB |
| wow-e2e-bench-mongo | 57.0% | not read in clean mode | 1399 MiB at the end, peak 1729 MiB |

Store operations, mongo (seconds -4.166 to 40.427): {epoch=44.593000173568726, insert=86142, query=397, update=111531, delete=10, getmore=8, command=593, log_sync=37291, log_sync_time_us=24286358, log_write=195220, transactions_committed=195216, wtime_waits=88146, wtime_ms=20443, write_ops=88146, write_latency_us=144614821, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.879 to 42.166): {wow.transfer.account.state=135024, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 320 entries behind at the drain's first read, the oldest waiting 1.0 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
