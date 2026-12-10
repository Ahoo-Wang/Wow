# m5max-capacity-cost-mongo-d5-head-e1-large-1390: E1-large

annotation of five ~2 KB notes, five events, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 1390.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1390.0/s | 55600 | 0 | 3.6 ms | 9.1 ms | 87.0 ms | 135.2 ms | 164.9 ms | 148.5 ms |

Mode: clean.

Load generator: 0.24 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.00 | not read in clean mode (1398 MB at the end) | not read in clean mode (483 MB at the end) | 21 | 0.124 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 28.2% | not read in clean mode | 1127 MiB at the end, peak 2482 MiB |
| wow-e2e-bench-mongo | 57.6% | not read in clean mode | 2376 MiB at the end, peak 3713 MiB |

Store operations, mongo (seconds -3.688 to 40.506): {epoch=44.194000005722046, insert=60731, query=393, update=84971, delete=10, getmore=8, command=473, log_sync=32321, log_sync_time_us=23886676, log_write=154139, transactions_committed=154134, wtime_waits=73096, wtime_ms=25819, write_ops=73098, write_latency_us=139133250, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.871 to 41.234): {wow.transfer.account.state=96144, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
