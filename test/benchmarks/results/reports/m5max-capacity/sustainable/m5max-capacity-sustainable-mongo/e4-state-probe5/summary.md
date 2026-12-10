# m5max-capacity-sustainable-mongo-e4-state-probe5: E4-state

state read by id from the snapshots; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 36520.3/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 36140.0/s | 1084200 | 11409 | 38.4 ms | 61.4 ms | 131.1 ms | 245.8 ms | 670.9 ms | 197.6 ms |

Errors: {generator-overload=11409}

Mode: clean.

Load generator: 3.31 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 5.11 | not read in clean mode (1399 MB at the end) | not read in clean mode (665 MB at the end) | 143 | 0.208 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.2% | not read in clean mode | 775 MiB at the end, peak 1561 MiB |
| wow-e2e-bench-mongo | 294.3% | not read in clean mode | 1024 MiB at the end, peak 1293 MiB |

Store operations, mongo (seconds -4.502 to 30.271): {epoch=34.77300000190735, insert=0, query=1250372, update=31, delete=6, getmore=6, command=185, log_sync=45, log_sync_time_us=170122, log_write=771, transactions_committed=766, wtime_waits=37, wtime_ms=107, write_ops=37, write_latency_us=150038, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.734 to 30.663): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
