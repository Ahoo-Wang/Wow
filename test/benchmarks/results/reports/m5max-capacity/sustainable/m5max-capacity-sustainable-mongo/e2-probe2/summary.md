# m5max-capacity-sustainable-mongo-e2-probe2: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 11816.4/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 11592.9/s | 347787 | 6705 | 37.4 ms | 143.4 ms | 309.2 ms | 524.3 ms | 758.3 ms | 626.7 ms |

Errors: {generator-overload=6705}

Mode: clean.

Load generator: 2.76 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 4.29 | not read in clean mode (1549 MB at the end) | not read in clean mode (932 MB at the end) | 105 | 0.421 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 35.9% | not read in clean mode | 2065 MiB at the end, peak 2182 MiB |
| wow-e2e-bench-mongo | 290.1% | not read in clean mode | 3079 MiB at the end, peak 3234 MiB |

Store operations, mongo (seconds -4.011 to 30.353): {epoch=34.36399984359741, insert=395667, query=396267, update=414841, delete=6, getmore=6, command=1729, log_sync=14452, log_sync_time_us=21382538, log_write=444733, transactions_committed=444731, wtime_waits=25732, wtime_ms=34987, write_ops=25732, write_latency_us=100293379, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.774 to 31.135): {wow.transfer.account.state=678417, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
