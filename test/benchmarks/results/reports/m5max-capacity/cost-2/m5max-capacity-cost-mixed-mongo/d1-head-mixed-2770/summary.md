# m5max-capacity-cost-mixed-mongo-d1-head-mixed-2770: E1:50,E4-state:40,E4-list:10

mix of E1 50/100, E4-state 40/100, E4-list 10/100; backend mongo, nodes 1, heap 1g, gc G1, serverJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), loadJvm openjdk version "25.0.5" 2026-10-20 LTS OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS) OpenJDK 64-Bit Server VM Temurin-25.0.5+8 (build 25.0.5+8-LTS, mixed mode, sharing), stores kafka mongo, storeWriteIops , primed true, primeSeconds 6, settleSeconds 5, accounts 100000, tmpfs false, mongoCacheGb 2, mode clean.

Open loop at 2770.0/s, uniform over 100000 accounts, 30 s warm-up, 40 s measured.

| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2770.0/s | 110800 | 0 | 1.0 ms | 7.4 ms | 78.3 ms | 111.6 ms | 200.7 ms | 200.7 ms |

| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | 1385.0/s | 55400 | 0 | 3.4 ms | 92.7 ms | 112.1 ms |
| E4-list | 277.0/s | 11080 | 0 | 0.4 ms | 1.5 ms | 98.8 ms |
| E4-state | 1108.0/s | 44320 | 0 | 0.3 ms | 1.5 ms | 102.4 ms |

Mode: clean.

Load generator: 0.39 cores of 18 available to it.

| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |
| --- | --- | --- | --- | --- | --- |
| node-1 | 0.94 | not read in clean mode (1403 MB at the end) | not read in clean mode (233 MB at the end) | 21 | 0.062 s |

| Container | CPU avg | CPU max | Memory |
| --- | --- | --- | --- |
| wow-e2e-bench-kafka | 28.4% | not read in clean mode | 891 MiB at the end, peak 1553 MiB |
| wow-e2e-bench-mongo | 65.4% | not read in clean mode | 1546 MiB at the end, peak 1605 MiB |

Store operations, mongo (seconds -3.784 to 40.328): {epoch=44.11199998855591, insert=60645, query=61038, update=85457, delete=10, getmore=8, command=485, log_sync=32026, log_sync_time_us=29932095, log_write=154107, transactions_committed=154100, wtime_waits=70742, wtime_ms=48792, write_ops=70742, write_latency_us=144704626, transaction_ops=0, transaction_latency_us=0, transactions_aborted=0, retried_commands=0, write_conflicts=0, server_status_commands=1, checkpoints=0}
Store operations, kafkaEndOffsets (seconds -29.852 to 41.028): {wow.transfer.account.state=95633, wow.transfer.commands=0}

Published stream transfer.account (read from the drain on, clean mode): 0 entries behind at the drain's first read, the oldest waiting 0.0 s; caught up 0.7 s after the load

Not read in clean mode: the containers' CPU and memory each second, and their peaks.

Not read in clean mode: the stores' counters each second (their series).

Not read in clean mode: the servers' CPU and resident memory each second, and their peaks.

Not read in clean mode: the servers' heap each second (its peak and mean).

Not read in clean mode: the disks' writes and flushes each second.

Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, series and lags there).
