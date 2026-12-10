# m5max-capacity-sustainable-mongo-e4-state-probe2: E4-state

state read by id from the snapshots; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 32462.5/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 32427.1/s | 972813 | 1062 | 30.6 ms | 45.6 ms | 102.9 ms | 235.5 ms | 770.7 ms | 220.2 ms |

Errors: {generator-overload=1062}

Mode: clean.

Load generator: 3.07 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 4.59 | not read in clean mode (1435 MB at the end) | not read in clean mode (241 MB at the end) | 129 | 0.169 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 30.5% | not read in clean mode | 998 MiB at the end, peak 1882 MiB |
| wow-e2e-bench-mongo | 273.7% | not read in clean mode | 951 MiB at the end, peak 1451 MiB |

Store operations, mongo (seconds -4.554 to 30.277): {epoch=34.831000089645386, insert=0, query=1121858, update=33, delete=6, getmore=6, command=186, log_sync=47, log_sync_time_us=167908, log_write=838, transactions_committed=833, wtime_waits=39, wtime_ms=97, write_ops=39, write_latency_us=159812, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.767 to 31.021): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
