# m5max-capacity-cost-mongo-d6-head-e1-large-4160: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4160.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4160.0/s | 166400 | 0 | 5.4 ms | 58.1 ms | 165.9 ms | 436.2 ms | 496.0 ms | 469.0 ms |

Mode: clean.

Load generator: 0.67 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.60 | not read in clean mode (1470 MB at the end) | not read in clean mode (678 MB at the end) | 55 | 0.170 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 38.0% | not read in clean mode | 3493 MiB at the end, peak 3493 MiB |
| wow-e2e-bench-mongo | 104.3% | not read in clean mode | 4927 MiB at the end, peak 5048 MiB |

Store operations, mongo (seconds -3.442 to 41.197): {epoch=44.638999938964844, insert=180743, query=395, update=204992, delete=10, getmore=8, command=949, log_sync=26324, log_sync_time_us=28122492, log_write=261616, transactions_committed=261607, wtime_waits=57383, wtime_ms=40931, write_ops=57387, write_latency_us=140816355, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.852 to 41.929): {wow.transfer.account.state=287191, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 1.6 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
