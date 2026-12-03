# Saturation snapshot on Apple M5 Max

The latest saturation snapshot of Wow 10 on the local Apple M5 Max (decision D391 keeps one). It has:

- single-node closed-loop ceilings on disk, PostgreSQL and MongoDB, with uniform, Zipf and one-hot-account keys for E1 and uniform keys for E3;
- three nodes on this one host.

Measured on 2026-12-03, from 04:24 to 05:39 (PST), at `103c8abfca` (10.0.0-beta.23), the benchmark's JVMs on JDK 25. It replaces the snapshot at [`103f9b6746`](https://github.com/Ahoo-Wang/Wow/blob/d4c4db060f/test/benchmarks/results/reports/m5max-snapshot.md) (10.0.0-beta.5); no figure here is set beside that one's. The raw results and the scripts are in [`m5max-snapshot/`](m5max-snapshot/).

## Setup

| | |
| --- | --- |
| Commit measured | `103c8abfcafffffc5bcfabbc2529a3ee834629e1` (10.0.0-beta.23); the server and the load generator are that commit's clean builds (`environment.txt`: no changed paths; each sweep's `install.txt`: `dirty=no`) |
| The JDK | Temurin 25.0.5+8 for the servers and the load generator (D393) |
| Machine | Apple M5 Max (`Mac17,14`), 18 cores (6 Super + 12 Performance), 64 GB, macOS 27.2.1 (26B131) |
| Container engine | OrbStack 2.2.5, Docker engine 29.8.2 with 16 CPUs and 48,159 MiB |
| Stores | PostgreSQL 17-alpine (`max_wal_size=8GB`, `checkpoint_timeout=15min`, `wal_compression=lz4`, `shared_buffers=512MB`), MongoDB 7.0 (a one-member replica set, WiredTiger cache 2 GB), Kafka 7.4.0 (KRaft); on the engine's disk, not tmpfs ([`compose.yml`](../../harness/compose.yml)) |
| Nodes | One node, or three on this host; each `-Xms1g -Xmx1g -XX:+UseG1GC`; the server's defaults, its state stream published to Kafka |
| Data | 100,000 accounts, seeded and primed once a session (`--prime --seed-concurrency=128`) |
| Sweeps | Closed loop, 1, 4, 16, 64, 256, 1,024 and 4,096 clients (`--sweep --growth=4 --max-concurrency=4096`), 10 s of warm-up and 30 s measured a step; the load generator ends a sweep after a step that failed more than 1% of its commands. Three nodes also run E1 and E3 at a fixed 1,024 clients, 15 s of warm-up and 60 s measured |
| Past 4,096 clients | A single node's E1 sweeps whose 4,096-client step failed 1% or less go on: 4,096 clients again, then 8,192, then 12,288 if 8,192 still rose past the noise band and failed 1% or less ([`summarize.py --peak`](m5max-snapshot/scripts/summarize.py), `e1-peak.md`, `e1-zipf-peak.md`, `e1-hot-peak.md`). No sweep got to 12,288 |
| Load generator | No step was generator-bound (80% of its processors, or 0.9 of a core for its busiest thread; `SUMMARY.md`) |
| Host record | `host.txt` before and after each measurement, `host-load.tsv` every 10 s during it; on MongoDB, `mongo-stats.tsv` beside each sweep (the journal's syncs and their time, every second) |
| Scripts | [`run-all.sh`](m5max-snapshot/scripts/run-all.sh) as committed with the last snapshot, unchanged |

### The window

The machine is shared. The run ran under the batch lock (`bench.sh lock`) with no other session active. A step is **disturbed** when the other processes used 2 cores or more on average over it, or another container half a core. It is **void** when another JVM ran, or an allowed JVM used 5% of a core or more in two samples in a row, or an allowed Gradle daemon's log records a build request (`summarize.py`).

- **Allowed JVMs**: none (`environment.txt`); the Gradle daemon was stopped after building and no other JVM ran during the window.
- **No measurement was disturbed or void**, and no other JVM ran (`SUMMARY.md`).
- A dry run of one 10 s step before the window was clean.

## How to read the numbers

- A **peak** is the throughput of the best step that failed 1% of its commands or less. A step that failed more is listed apart, with its answered throughput and its failures by kind, and is not a peak:
  - 429 `wow.command.busy` is the node's admission refusing a command by its configured limits;
  - 504 `wow.wait.timeout` is a wait that ran out.
- A peak is a lower bound, written `≥`, only where the measurement could not go further: the sweep's last step, with the steps past it failed.
- E1 on a single node is measured to its limit. Where the throughput was still rising at the last step that failed 1% or less, the text says so. The noise band is the difference between the two runs of 4,096 clients that failed 1% or less, 3% at least.
- The **sustainable** throughput is that of the sweep's highest step with a p99 of 200 ms or less and no error.
- A step's p50 and p99 are of the answered commands: the load generator times only the commands that succeeded (`ClosedLoop.kt`). Past the failures, compare the answered rate, not the failed share, since a command refused at once comes back at once.
- Each number is one run. Within this snapshot, two measures of the same step differ by less than 0.2% on single-node E1 at 4,096 clients and by 5% to 15% between a three-node sweep's 1,024 step and its fixed 1,024-client run (next sections).
- A cause is stated only where a controlled run showed it; elsewhere the text says "correlates with" or "inferred" and gives the evidence.

## Single node: ceilings

| Measurement | PostgreSQL peak | PostgreSQL sustainable | MongoDB peak | MongoDB sustainable |
| --- | ---: | ---: | ---: | ---: |
| E1, uniform | 35,786.9/s at 1,024 | 34,316.4/s at 4,096, p99 199.7 ms | ≥ 23,903.0/s at 4,096 | 22,187.6/s at 1,024, p99 86.5 ms |
| E1, Zipf | 17,406.2/s at 256 | 17,406.2/s at 256, p99 32.1 ms | 14,312.2/s at 1,024 | 13,636.3/s at 256, p99 44.3 ms |
| E1, one hot account | 12,528.2/s at 256 | 12,528.2/s at 256, p99 50.9 ms | 9,311.3/s at 256 | 9,311.3/s at 256, p99 82.4 ms |
| E3, uniform | 9,253.6/s at 1,024 | 8,699.7/s at 256, p99 49.7 ms | 8,537.3/s at 1,024 | 6,104.9/s at 256, p99 76.3 ms |

- **PostgreSQL's uniform E1 peaked at 1,024 clients** (35,786.9/s, p99 53.8 ms); its 4,096-client step still stayed just under 200 ms (34,316.4/s, p99 199.7 ms; rerun 34,334.8/s, p99 217.1 ms). MongoDB's uniform E1 peak is a lower bound: throughput was still rising at 4,096 clients when 8,192 failed. None was generator-bound.
- **Both stores sustain E3 up to 256 clients:** PostgreSQL at 8,699.7/s (p99 49.7 ms) and MongoDB at 6,104.9/s (p99 76.3 ms). At 1,024 clients both still answer with no error, at p99 700.4 ms (PostgreSQL) and 262.1 ms (MongoDB).
- **Contended keys peak lower and earlier.** With Zipf keys PostgreSQL peaked at 256 clients (17,406.2/s) and its 1,024-client step answered nearly the same (17,385.0/s) at a p99 of 401.4 ms. MongoDB's Zipf throughput was still rising at 1,024 clients when the failures began at 4,096. One hot account peaked at 256 clients on both.

### E1 to its limit

| Sweep | Peak | Why it stopped | The steps past the peak |
| --- | ---: | --- | --- |
| PostgreSQL, uniform | 35,786.9/s at 1,024 | 8,192 clients failed 1.8% | 4,096: 34,316.4/s; 4,096 again: 34,334.8/s; 8,192: 21,831.6/s answered (12,150 × 429) |
| PostgreSQL, Zipf | 17,406.2/s at 256 | 4,096 clients failed 14.3% | 4,096: 20,776.3/s answered (104,008 × 429) |
| PostgreSQL, one hot account | 12,528.2/s at 256 | 4,096 clients failed 46.8% | 4,096: 19,834.5/s answered (523,437 × 429) |
| MongoDB, uniform | ≥ 23,903.0/s at 4,096 | 8,192 clients failed 5.9% | 4,096 again: 23,864.8/s; 8,192: 18,491.9/s answered (35,073 × 429) |
| MongoDB, Zipf | 14,312.2/s at 1,024 | 4,096 clients failed 14.6% | 4,096: 17,106.0/s answered (87,450 × 429) |
| MongoDB, one hot account | 9,311.3/s at 256 | 4,096 clients failed 49.4% | 4,096: 20,867.2/s answered (611,662 × 429) |

- Every failure of a single node's E1 is the admission's 429. The node refused what its limits did not admit.
- The noise bands are the 3% floor on both uniform sweeps (PostgreSQL 34,316.4/s and 34,334.8/s at 4,096, 0.05% apart; MongoDB 23,903.0/s and 23,864.8/s, 0.16% apart).
- A step that the admission cuts back answers more than the clean steps below it with contended keys (both stores' hot account at 4,096 clients, nearly half refused). That throughput is not a peak.

## Single node: E3 past its knee

| Session | E3 at 1,024 | p99 at 1,024 | E3 at 4,096, answered, p99 | Failed at 4,096 |
| --- | ---: | ---: | ---: | --- |
| PostgreSQL | 9,253.6/s | 700.4 ms | 6,185.8/s, 3,932.2 ms | 65.5%: 349,415 × 429, 2,557 × 504 |
| MongoDB | 8,537.3/s | 262.1 ms | 5,401.6/s, 4,980.7 ms | 72.7%: 429,266 × 429, 2,118 × 504 |

- Neither session failed a command at 1,024 clients or below.
- At 4,096 clients the admission refuses about two thirds to three quarters at once (429), and a few thousand waits run out after 10 s (504).
- The node logs (`log-digest.md`) count, in the 4,096-client step, 5,137 throttle warnings from the saga's subscriptions (`PartitionThrottle`, the downstream pushed back) on PostgreSQL, and 4,779 on MongoDB.

## Three nodes on one host

| Store | Measurement | Peak or result, p99 | At 4,096 clients, answered, p99 | Failed at 4,096 |
| --- | --- | ---: | ---: | --- |
| PostgreSQL | E1 sweep | 20,588.8/s at 1,024, 111.6 ms | 21,381.2/s, 540.7 ms | 8.7%: 60,845 × 429 |
| PostgreSQL | E3 sweep | 6,941.6/s at 1,024, 385.0 ms | 5,774.7/s, 5,799.9 ms | 7.5%: 12,962 × 429, 1,068 × 504 |
| PostgreSQL | E1, 1,024 clients, 60 s | 19,476.6/s, 119.3 ms | | |
| PostgreSQL | E3, 1,024 clients, 60 s | 5,896.3/s, 757.8 ms | | |
| MongoDB | E1 sweep | 16,356.4/s at 1,024, 151.6 ms | 16,482.4/s, 733.2 ms | 8.6%: 46,304 × 429 |
| MongoDB | E3 sweep | 5,338.3/s at 1,024, 512.0 ms | 4,315.2/s, 7,897.1 ms | 5.1%: 4,469 × 429, 2,441 × 504 |
| MongoDB | E1, 1,024 clients, 60 s | 15,352.9/s, 202.8 ms | | |
| MongoDB | E3, 1,024 clients, 60 s | 4,969.6/s, 598.0 ms | | |

- No command failed at 1,024 clients or below in either cluster. Each sweep's peak is at 1,024 clients.
- The sweep's 1,024 step and the fixed 60 s run at 1,024 differ by 5% (PostgreSQL E1) to 15% (PostgreSQL E3) within one session.
- The three nodes share the host with the stores and the load generator; the cluster's numbers are this host's, not a deployment's. They are not a measure of what a cluster gains over one node.

### The nodes' warnings

From each session's `log-digest.md` (the node logs are not committed):

- **Throttle warnings.** The saga's subscriptions throttled partitions whose downstream pushed back, in E3's 4,096-client step on every session and in its 1,024 step on three of them: 45,143 lines across PostgreSQL's three nodes in its 4,096 step, and 19,645 on MongoDB's. On a single PostgreSQL node the transport sink's subscription throttled too, 540 lines in the Zipf sweep's 4,096-client step and 2 in its 1,024 step.
- **The query store's admission.** A single PostgreSQL node logged twice that the query store ran as many queries as it allows and refused some (`wow.query.busy`), in the Zipf sweep's 1,024- and 4,096-client steps.
- **The internal channel.** The signal sender dropped two wait signals on each cluster in E3's 4,096-client step: on PostgreSQL one timed out (`HttpTimeoutException`) and one wait was already over; on MongoDB both waits were already over before the signal was sent.
- **Snapshot fallback.** On MongoDB's three-node cluster, node 1 logged twice in E3's 4,096-client step that loading a snapshot gave no answer within 2 s and replayed its log (`KernelSnapshots`).
- **Single node, MongoDB, E1's 4,096-client rerun.** 9 lines in which Netty could not set `TCP_NODELAY` on a connection being accepted (`SocketException: Invalid argument`, most carrying peer address `0.0.0.0:0`). No command failed in that step.
- **Connection resets** (`FluxReceive`, "observed post termination") as the load generator closes its connections at a step's end, on both single-node sessions and MongoDB's three-node cluster.
- **Startup.** Each node logs the anonymous caller warning and the single-broker command topic replication factor warning once.

## Limits

- One machine, one run each; no A/A pair in the snapshot itself. The noise band rests on one repeat of 4,096 clients a sweep.
- **A sweep's low steps cannot carry a comparison.** Each is one 30 s step in one session, and on this machine the stores' flush runs in one of two modes that change between two steps (the earlier snapshot's anomaly, in the [`d9b0781205` report](https://github.com/Ahoo-Wang/Wow/blob/e3a4e937aa/test/benchmarks/results/reports/m5max-snapshot.md#two-modes-at-4-to-16-clients-in-every-build-measured-the-stores-flush)). A comparison at 1–256 clients needs each low step repeated, or arms interleaved in one window, with the stores' flush time beside it.
- Three nodes share the host with the stores and the load generator, so the cluster's numbers are this host's, not a deployment's. Scaling across separate machines is not measured.
- Nothing checks the accounts' balances or the logs' continuity after a run.
- A sweep records no resources but the host's and, on MongoDB, the store's (`mongo-stats.tsv`): the node's CPU and GC are known only as the host's total (`host-load.tsv`).
- Only a single node's E1 goes past 4,096 clients; E3 and the clusters stop there.

## Reproduce

From a clean checkout at `103c8abfca` on this machine, with the builds of `bench.sh build` (`./gradlew :benchmark-server:installDist :benchmark-load:installDist`), JDK 25 (`JAVA_HOME=$(/usr/libexec/java_home -v 25)`), and no other JVM running:

```bash
test/benchmarks/results/reports/m5max-snapshot/scripts/run-all.sh
```

An idle JVM that cannot be stopped is allowed by its pid, `ALLOW_JVM_PIDS="<pid> …"`. `01-single-node.sh <backend>` or `02-three-nodes.sh <backend>` reruns one session. A measurement with a void or disturbed step runs again in its session once the host is quiet, at most twice, and the attempt stays as `<measurement>.void-<n>/`.

The scripts write the raw output under `test/benchmarks/results/e2e/` (ignored by git); `curate` in [`lib.sh`](m5max-snapshot/scripts/lib.sh) copies into [`m5max-snapshot/`](m5max-snapshot/) what this report rests on. The node logs are not committed; each session's `log-digest.md` counts their warnings and errors by message and by step.

| Path | What |
| --- | --- |
| [`SUMMARY.md`](m5max-snapshot/SUMMARY.md) | Every measurement's peak, sustainable throughput, the steps that failed more than 1%, the steps marked disturbed or void, the load before and after |
| [`summary.json`](m5max-snapshot/summary.json) | The same, with every step, as `bench-headline.mjs` reads it for [`headline.json`](m5max-snapshot/headline.json) |
| `1-S-<backend>/` | The single-node session: `up.log`, `up-prime.json`, `up-settle.json`, `host.txt`, `log-digest.md`, the three `*-peak.md`, and a directory per sweep (`saturation.json`, `summary.md`, `saturate.log`, `settle.*`, `install.txt`, `host.txt`, `host-load.tsv`, and on MongoDB `mongo-stats.tsv`), the steps past 4,096 clients in `<sweep>-top/` |
| `3-N-<backend>/` | The three-node session, likewise, with the fixed 1,024-client runs `e1-c1024/` and `e3-c1024/` |
| `0*-*.log`, `environment.txt` | Each script's output, and the window's record: the commit, the builds, the machine, the engine, the JDK and the allowed JVMs |
| [`scripts/`](m5max-snapshot/scripts/) | `run-all.sh`, `01-single-node.sh`, `02-three-nodes.sh`, `lib.sh`, `summarize.py`, `hostload.py`, `digest-logs.py`, and the earlier snapshot's `03-e1-hot-arms.sh`, `04-mongo-store-cost.sh`, `store-cost.py` and `arm-install.sh`, which this one did not run |
