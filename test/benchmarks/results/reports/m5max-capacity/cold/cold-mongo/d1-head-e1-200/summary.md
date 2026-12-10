# cold-mongo-d1-head-e1-200: E1

deposit, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed false, primeSeconds 0, settleSeconds 0, accounts 1000000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 200.0/s, uniform over 1000000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 200.0/s | 8000 | 0 | 3.7 ms | 6.2 ms | 7.8 ms | 20.7 ms | 34.2 ms | 22.5 ms |

Mode: clean.

Load generator: 0.10 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.38 | not read in clean mode (1575 MB at the end) | not read in clean mode (669 MB at the end) | 4 | 0.056 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 23.0% | not read in clean mode | 937 MiB at the end, peak 2109 MiB |
| wow-e2e-bench-mongo | 32.6% | not read in clean mode | 2601 MiB at the end, peak 3165 MiB |

Store operations, mongo (seconds -4.487 to 40.421): {epoch=44.908000230789185, insert=8897, query=23769, update=33244, delete=7, getmore=9, command=280, log_sync=17474, log_sync_time_us=17807758, log_write=60587, transactions_committed=60586, wtime_waits=17904, wtime_ms=9373, write_ops=17904, write_latency_us=29571357, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.869 to 40.804): {wow.transfer.account.state=13816, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
