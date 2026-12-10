# e5-mongo-e3-steady: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 3, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 7, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 15 s warm-up, 90 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 4500 | 0 | 11.8 ms | 18.2 ms | 20.5 ms | 27.4 ms | 44.5 ms | 44.5 ms |

Mode: clean.

Load generator: 0.05 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.16 | not read in clean mode (1270 MB at the end) | not read in clean mode (596 MB at the end) | 2 | 0.012 s |
| node-2 | 0.15 | not read in clean mode (1262 MB at the end) | not read in clean mode (640 MB at the end) | 1 | 0.008 s |
| node-3 | 0.18 | not read in clean mode (1282 MB at the end) | not read in clean mode (587 MB at the end) | 2 | 0.012 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 25.5% | not read in clean mode | 805 MiB at the end, peak 1584 MiB |
| wow-e2e-bench-mongo | 33.0% | not read in clean mode | 1069 MiB at the end, peak 1337 MiB |

Store operations, mongo (seconds -4.535 to 90.344): {epoch=94.87899994850159, insert=14181, query=2498, update=57298, delete=55, getmore=0, command=690, log_sync=22970, log_sync_time_us=26835298, log_write=96433, transactions_committed=96428, wtime_waits=29021, wtime_ms=23263, write_ops=29021, write_latency_us=79482967, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -14.624 to 92.109): {wow.transfer.account.state=15609, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 9 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
