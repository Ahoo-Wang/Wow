# m5max-capacity-cost-mongo-d8-head-e2-4160: E2

deposit answered at the snapshot, then a state read that shows it; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 4160.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 4160.0/s | 166400 | 0 | 8.9 ms | 15.7 ms | 29.3 ms | 95.7 ms | 316.5 ms | 113.7 ms |

Mode: clean.

Load generator: 1.15 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.32 | not read in clean mode (1432 MB at the end) | not read in clean mode (624 MB at the end) | 51 | 0.161 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 34.3% | not read in clean mode | 1590 MiB at the end, peak 1779 MiB |
| wow-e2e-bench-mongo | 147.5% | not read in clean mode | 2079 MiB at the end, peak 2228 MiB |

Store operations, mongo (seconds -3.847 to 40.357): {epoch=44.2039999961853, insert=182437, query=182853, update=207260, delete=10, getmore=8, command=956, log_sync=33093, log_sync_time_us=24814288, log_write=280203, transactions_committed=280199, wtime_waits=73325, wtime_ms=20075, write_ops=73325, write_latency_us=139935984, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.802 to 41.133): {wow.transfer.account.state=286483, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
