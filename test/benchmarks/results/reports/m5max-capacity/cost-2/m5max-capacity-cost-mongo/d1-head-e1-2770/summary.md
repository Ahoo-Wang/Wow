# m5max-capacity-cost-mongo-d1-head-e1-2770: E1

deposit, answered once stored; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2770.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2770.0/s | 110800 | 0 | 3.2 ms | 7.9 ms | 54.0 ms | 114.7 ms | 132.7 ms | 122.4 ms |

Mode: clean.

Load generator: 0.37 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 1.16 | not read in clean mode (1397 MB at the end) | not read in clean mode (777 MB at the end) | 20 | 0.073 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 29.5% | not read in clean mode | 1541 MiB at the end, peak 1666 MiB |
| wow-e2e-bench-mongo | 71.9% | not read in clean mode | 1686 MiB at the end, peak 1822 MiB |

Store operations, mongo (seconds -3.916 to 40.392): {epoch=44.30800008773804, insert=121667, query=393, update=146487, delete=10, getmore=8, command=717, log_sync=35043, log_sync_time_us=23876352, log_write=225100, transactions_committed=225095, wtime_waits=82294, wtime_ms=20457, write_ops=82294, write_latency_us=144196910, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.871 to 42.149): {wow.transfer.account.state=191692, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 193 entries behind at the drain's first read, the oldest waiting 0.9 s; caught up 1.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
