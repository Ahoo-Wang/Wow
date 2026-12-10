# m5max-capacity-cost-mongo-d2-head-e1-8320: E1

deposit, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 8320.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 8316.1/s | 332645 | 155 | 6.0 ms | 37.4 ms | 218.1 ms | 266.2 ms | 293.9 ms | 270.3 ms |

Errors: {generator-overload=155}

Mode: clean.

Load generator: 1.68 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.08 | not read in clean mode (1436 MB at the end) | not read in clean mode (359 MB at the end) | 52 | 0.209 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 33.6% | not read in clean mode | 1850 MiB at the end, peak 2013 MiB |
| wow-e2e-bench-mongo | 127.1% | not read in clean mode | 2506 MiB at the end, peak 2664 MiB |

Store operations, mongo (seconds -3.886 to 40.482): {epoch=44.36800003051758, insert=365007, query=393, update=388708, delete=9, getmore=8, command=1661, log_sync=29184, log_sync_time_us=26452073, log_write=451376, transactions_committed=451370, wtime_waits=60883, wtime_ms=31176, write_ops=60883, write_latency_us=142055408, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.799 to 41.248): {wow.transfer.account.state=573338, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
