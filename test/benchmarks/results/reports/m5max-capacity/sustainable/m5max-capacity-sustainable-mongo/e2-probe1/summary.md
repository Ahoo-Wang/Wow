# m5max-capacity-sustainable-mongo-e2-probe1: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 7877.6/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 7877.6/s | 236328 | 0 | 15.7 ms | 31.7 ms | 122.4 ms | 274.4 ms | 527.4 ms | 305.2 ms |

Mode: clean.

Load generator: 2.32 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.67 | not read in clean mode (1468 MB at the end) | not read in clean mode (449 MB at the end) | 73 | 0.254 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 38.3% | not read in clean mode | 1777 MiB at the end, peak 2082 MiB |
| wow-e2e-bench-mongo | 228.6% | not read in clean mode | 2470 MiB at the end, peak 2637 MiB |

Store operations, mongo (seconds -3.685 to 30.463): {epoch=34.14800000190735, insert=265511, query=265971, update=284597, delete=6, getmore=6, command=1233, log_sync=20374, log_sync_time_us=21158973, log_write=328497, transactions_committed=328491, wtime_waits=41519, wtime_ms=30152, write_ops=41519, write_latency_us=106055964, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.839 to 31.183): {wow.transfer.account.state=462950, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
