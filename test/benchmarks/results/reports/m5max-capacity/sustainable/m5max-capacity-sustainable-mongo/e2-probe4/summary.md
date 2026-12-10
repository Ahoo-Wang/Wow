# m5max-capacity-sustainable-mongo-e2-probe4: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 8862.3/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 8862.3/s | 265869 | 0 | 16.8 ms | 29.6 ms | 41.2 ms | 147.5 ms | 338.4 ms | 148.5 ms |

Mode: clean.

Load generator: 2.53 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 3.92 | not read in clean mode (1493 MB at the end) | not read in clean mode (781 MB at the end) | 81 | 0.283 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 39.4% | not read in clean mode | 1800 MiB at the end, peak 2090 MiB |
| wow-e2e-bench-mongo | 257.5% | not read in clean mode | 2706 MiB at the end, peak 2706 MiB |

Store operations, mongo (seconds -3.712 to 30.497): {epoch=34.20899987220764, insert=298909, query=299329, update=318010, delete=6, getmore=6, command=1354, log_sync=19694, log_sync_time_us=21902933, log_write=359778, transactions_committed=359777, wtime_waits=38430, wtime_ms=30537, write_ops=38431, write_latency_us=106979749, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.826 to 31.24): {wow.transfer.account.state=519209, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
