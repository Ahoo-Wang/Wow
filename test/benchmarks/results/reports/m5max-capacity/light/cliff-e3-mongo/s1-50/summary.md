# cliff-e3-mongo-s1-50: E3

transfer, answered once the saga's entry is stored on the target; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 50.0/s, uniform over 100000 accounts, 10 s warm-up, 60 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50.0/s | 3000 | 0 | 10.2 ms | 15.5 ms | 18.0 ms | 26.0 ms | 46.2 ms | 46.2 ms |

Mode: clean.

Load generator: 0.07 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.29 | not read in clean mode (1370 MB at the end) | not read in clean mode (606 MB at the end) | 3 | 0.047 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 26.4% | not read in clean mode | 1024 MiB at the end, peak 1889 MiB |
| wow-e2e-bench-mongo | 30.7% | not read in clean mode | 1096 MiB at the end, peak 1524 MiB |

Store operations, mongo (seconds -4.596 to 60.339): {epoch=64.93499994277954, insert=9688, query=581, update=38954, delete=11, getmore=12, command=385, log_sync=15044, log_sync_time_us=18522270, log_write=65104, transactions_committed=65099, wtime_waits=19543, wtime_ms=17463, write_ops=19543, write_latency_us=50895123, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -9.891 to 60.736): {wow.transfer.account.state=10401, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
