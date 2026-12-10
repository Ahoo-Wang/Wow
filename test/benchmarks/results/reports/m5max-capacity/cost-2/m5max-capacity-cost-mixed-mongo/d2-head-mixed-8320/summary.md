# m5max-capacity-cost-mixed-mongo-d2-head-mixed-8320: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 4, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 8320.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 8320.0/s | 332800 | 0 | 1.8 ms | 7.5 ms | 74.2 ms | 245.8 ms | 289.4 ms | 256.0 ms |

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 4160.0/s | 166400 | 0 | 3.8 ms | 167.9 ms | 254.0 ms |
| E4-list | 832.0/s | 33280 | 0 | 0.6 ms | 2.3 ms | 10.4 ms |
| E4-state | 3328.0/s | 133120 | 0 | 0.5 ms | 2.1 ms | 10.2 ms |

Mode: clean.

Load generator: 1.78 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.21 | not read in clean mode (1453 MB at the end) | not read in clean mode (655 MB at the end) | 53 | 0.172 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 35.9% | not read in clean mode | 1467 MiB at the end, peak 1891 MiB |
| wow-e2e-bench-mongo | 143.5% | not read in clean mode | 1712 MiB at the end, peak 1862 MiB |

Store operations, mongo (seconds -3.545 to 40.4): {epoch=43.94500017166138, insert=181169, query=181553, update=204844, delete=9, getmore=8, command=949, log_sync=32574, log_sync_time_us=27562282, log_write=275943, transactions_committed=275941, wtime_waits=71169, wtime_ms=31045, write_ops=71169, write_latency_us=139607370, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.776 to 40.779): {wow.transfer.account.state=286335, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.8 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
