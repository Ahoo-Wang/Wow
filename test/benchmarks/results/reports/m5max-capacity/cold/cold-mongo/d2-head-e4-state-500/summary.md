# cold-mongo-d2-head-e4-state-500: E4-state

state read by id from the snapshots; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed false, primeSeconds 0, settleSeconds 0, accounts 1000000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 500.0/s, uniform over 1000000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 500.0/s | 20000 | 0 | 1.1 ms | 1.4 ms | 1.9 ms | 7.6 ms | 16.6 ms | 7.0 ms |

Mode: clean.

Load generator: 0.11 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.17 | not read in clean mode (1538 MB at the end) | not read in clean mode (692 MB at the end) | 2 | 0.029 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 22.8% | not read in clean mode | 1020 MiB at the end, peak 2289 MiB |
| wow-e2e-bench-mongo | 21.2% | not read in clean mode | 2191 MiB at the end, peak 2968 MiB |

Store operations, mongo (seconds -4.548 to 40.356): {epoch=44.90400004386902, insert=0, query=22697, update=45, delete=7, getmore=9, command=243, log_sync=41, log_sync_time_us=90482, log_write=1031, transactions_committed=1031, wtime_waits=52, wtime_ms=80, write_ops=52, write_latency_us=210136, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.874 to 41.097): {wow.transfer.account.state=0, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
