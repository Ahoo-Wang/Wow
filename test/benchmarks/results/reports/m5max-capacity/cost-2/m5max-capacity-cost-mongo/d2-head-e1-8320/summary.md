# m5max-capacity-cost-mongo-d2-head-e1-8320: E1

deposit, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 8320.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 8320.0/s | 332800 | 0 | 5.5 ms | 11.8 ms | 17.0 ms | 82.4 ms | 123.5 ms | 105.0 ms |

Mode: clean.

Load generator: 1.67 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.15 | not read in clean mode (1407 MB at the end) | not read in clean mode (394 MB at the end) | 52 | 0.203 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 34.4% | not read in clean mode | 1846 MiB at the end, peak 1985 MiB |
| wow-e2e-bench-mongo | 133.7% | not read in clean mode | 2465 MiB at the end, peak 2550 MiB |

Store operations, mongo (seconds -3.788 to 40.499): {epoch=44.28699994087219, insert=364399, query=393, update=389241, delete=10, getmore=8, command=1667, log_sync=32043, log_sync_time_us=24330124, log_write=458091, transactions_committed=458086, wtime_waits=66926, wtime_ms=16027, write_ops=66926, write_latency_us=136934727, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.838 to 40.939): {wow.transfer.account.state=573212, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.9 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
