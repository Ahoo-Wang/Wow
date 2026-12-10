# m5max-capacity-cost-mixed-mongo-d2-head-mixed-8320: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 5, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 8320.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 8320.0/s | 332800 | 0 | 1.7 ms | 6.6 ms | 12.1 ms | 190.5 ms | 325.2 ms | 288.8 ms |

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 4160.0/s | 166400 | 0 | 3.6 ms | 35.1 ms | 228.4 ms |
| E4-list | 832.0/s | 33280 | 0 | 0.6 ms | 2.0 ms | 24.1 ms |
| E4-state | 3328.0/s | 133120 | 0 | 0.5 ms | 1.9 ms | 24.7 ms |

Mode: clean.

Load generator: 1.78 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 2.25 | not read in clean mode (1434 MB at the end) | not read in clean mode (807 MB at the end) | 53 | 0.157 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 36.8% | not read in clean mode | 1773 MiB at the end, peak 1773 MiB |
| wow-e2e-bench-mongo | 142.3% | not read in clean mode | 1980 MiB at the end, peak 2123 MiB |

Store operations, mongo (seconds -3.988 to 40.365): {epoch=44.3529999256134, insert=183020, query=183401, update=207844, delete=9, getmore=8, command=953, log_sync=34398, log_sync_time_us=26954397, log_write=283126, transactions_committed=283122, wtime_waits=76016, wtime_ms=24193, write_ops=76016, write_latency_us=138168372, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.766 to 40.734): {wow.transfer.account.state=285808, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
