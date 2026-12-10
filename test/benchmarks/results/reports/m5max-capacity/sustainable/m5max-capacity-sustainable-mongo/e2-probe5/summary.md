# m5max-capacity-sustainable-mongo-e2-probe5: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 9354.7/s, uniform over 100000 accounts, 30 s warm-up, 30 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 9354.7/s | 280640 | 0 | 19.5 ms | 40.7 ms | 89.6 ms | 234.5 ms | 627.0 ms | 153.6 ms |

Mode: clean.

Load generator: 2.57 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 4.03 | not read in clean mode (1509 MB at the end) | not read in clean mode (537 MB at the end) | 85 | 0.303 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 38.3% | not read in clean mode | 1981 MiB at the end, peak 2111 MiB |
| wow-e2e-bench-mongo | 260.0% | not read in clean mode | 2877 MiB at the end, peak 3039 MiB |

Store operations, mongo (seconds -3.638 to 30.392): {epoch=34.02999997138977, insert=314824, query=315306, update=333299, delete=6, getmore=6, command=1416, log_sync=18202, log_sync_time_us=22244174, log_write=371886, transactions_committed=371879, wtime_waits=35090, wtime_ms=33880, write_ops=35090, write_latency_us=106837297, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.756 to 31.171): {wow.transfer.account.state=548099, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
