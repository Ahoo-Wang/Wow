# m5max-capacity-cost-mongo-d8-head-e2-4160: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4160.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4160.0/s | 166400 | 0 | 8.5 ms | 14.7 ms | 41.7 ms | 124.4 ms | 342.4 ms | 130.6 ms |

Mode: clean.

Load generator: 1.26 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.37 | not read in clean mode (1428 MB at the end) | not read in clean mode (738 MB at the end) | 51 | 0.160 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 34.5% | not read in clean mode | 1675 MiB at the end, peak 1806 MiB |
| wow-e2e-bench-mongo | 147.3% | not read in clean mode | 1929 MiB at the end, peak 2065 MiB |

Store operations, mongo (seconds -3.986 to 40.34): {epoch=44.32599997520447, insert=183005, query=183427, update=207830, delete=10, getmore=8, command=956, log_sync=33664, log_sync_time_us=26112830, log_write=281711, transactions_committed=281702, wtime_waits=74233, wtime_ms=23840, write_ops=74233, write_latency_us=140179968, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.828 to 42.064): {wow.transfer.account.state=286807, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 69 entries behind at the drain's first read, the oldest waiting 0.7 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
