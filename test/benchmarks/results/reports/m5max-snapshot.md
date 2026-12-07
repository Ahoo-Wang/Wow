# Saturation snapshot on Apple M5 Max

The latest saturation snapshot of Wow 10 on the local Apple M5 Max (decision D391 keeps one). It has:

- single-node closed-loop ceilings on disk, PostgreSQL and MongoDB, with uniform, Zipf and one-hot-account keys for E1 and uniform keys for E3;
- three nodes on this one host.

Measured on 2026-12-07, from 11:07 to 12:37 (PST), at `385f3accbf` (10.0.0-rc.1), the benchmark's JVMs on JDK 25. It replaces the snapshot at [`103c8abfca`](https://github.com/Ahoo-Wang/Wow/blob/223ba089ca/test/benchmarks/results/reports/m5max-snapshot.md) (10.0.0-beta.23); no figure here is set beside that one's. The raw results and the scripts are in [`m5max-snapshot/`](m5max-snapshot/).

## Setup

| | |
| --- | --- |
| Commit measured | `385f3accbf51ef253547ae51a687a1b44f2e87f0` (10.0.0-rc.1); the server and the load generator are that commit's clean builds (`environment.txt`: no changed paths; each sweep's `install.txt`: `dirty=no`) |
| The JDK | Temurin 25.0.5+8 for the servers and the load generator (D393) |
| Machine | Apple M5 Max (`Mac17,14`), 18 cores (6 Super + 12 Performance), 64 GB, macOS 27.2.1 (26B131) |
| Container engine | OrbStack 2.2.5, Docker engine 29.8.2 with 16 CPUs and 48,159 MiB |
| Stores | PostgreSQL 17-alpine (`max_wal_size=8GB`, `checkpoint_timeout=15min`, `wal_compression=lz4`, `shared_buffers=512MB`), MongoDB 8.0.38 (a one-member replica set, WiredTiger cache 2 GB; upgraded from MongoDB 7.0 in #8251), Kafka 7.4.0 (KRaft); on the engine's disk, not tmpfs ([`compose.yml`](../../harness/compose.yml)) |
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
- **No kept measurement was disturbed or void**, and no other JVM ran (`SUMMARY.md`). One attempt of MongoDB's three-node E1 sweep (`3-N-mongo/e1-sweep.void-1`) had a disturbed 256-client step (`Other CPU` 2.09 cores on average, above the 2-core limit) and was rerun cleanly in the same session; the void attempt stays beside it and is excluded from `headline.json`.
- A dry run of one 10 s step before the window was clean.

## How to read the numbers

- A **peak** is the throughput of the best step that failed 1% of its commands or less. A step that failed more is listed apart, with its answered throughput and its failures by kind, and is not a peak:
  - 429 `wow.command.busy` is the node's admission refusing a command by its configured limits;
  - 504 `wow.wait.timeout` is a wait that ran out.
- A peak is a lower bound, written `≥`, only where the measurement could not go further: the sweep's last step, with the steps past it failed.
- E1 on a single node is measured to its limit. Where the throughput was still rising at the last step that failed 1% or less, the text says so. The noise band is the difference between the two runs of 4,096 clients that failed 1% or less, 3% at least.
- The **sustainable** throughput is that of the sweep's highest step with a p99 of 200 ms or less and no error.
- A step's p50 and p99 are of the answered commands: the load generator times only the commands that succeeded (`ClosedLoop.kt`). Past the failures, compare the answered rate, not the failed share, since a command refused at once comes back at once.
- Each number is one run. Within this snapshot, two measures of the same step differ by 2% to 3% on single-node E1 at 4,096 clients and by 2% to 16% between a three-node sweep's 1,024 step and its fixed 1,024-client run (next sections).
- A cause is stated only where a controlled run showed it; elsewhere the text says "correlates with" or "inferred" and gives the evidence.

## Single node: ceilings

| Measurement | PostgreSQL peak | PostgreSQL sustainable | MongoDB peak | MongoDB sustainable |
| --- | ---: | ---: | ---: | ---: |
| E1, uniform | 37,677.5/s at 1,024 | 37,677.5/s at 1,024, p99 49.4 ms | 14,022.2/s at 256 | 14,022.2/s at 256, p99 34.6 ms |
| E1, Zipf | 17,561.9/s at 256 | 17,561.9/s at 256, p99 36.6 ms | 14,040.0/s at 1,024 | 13,643.2/s at 256, p99 42.5 ms |
| E1, one hot account | 11,486.1/s at 256 | 11,486.1/s at 256, p99 71.7 ms | 9,204.7/s at 1,024 | 8,317.0/s at 256, p99 119.3 ms |
| E3, uniform | 9,491.7/s at 1,024 | 8,651.8/s at 256, p99 47.4 ms | 5,263.7/s at 256 | 5,263.7/s at 256, p99 91.6 ms |

- **PostgreSQL's uniform E1 peaked at 1,024 clients** (37,677.5/s, p99 49.4 ms). Its 4,096-client step sat right on the 200 ms line: 36,409.0/s at p99 202.8 ms in `e1-sweep`, and 37,471.8/s at p99 197.6 ms in the `e1-top` rerun (so `e1-peak.md` counts 4,096 clients as sustainable across both sweeps, while `SUMMARY.md` and `headline.json` quote `e1-sweep`'s 1,024-client step).
- **MongoDB's uniform E1 peaked at 256 clients** (14,022.2/s, p99 34.6 ms) and fell to 10,454.2/s at 1,024 clients (p99 337.9 ms) and 11,645.5/s at 4,096 (rerun 11,400.1/s). In [`1-S-mongo/e1-sweep/mongo-stats.tsv`](m5max-snapshot/1-S-mongo/e1-sweep/mongo-stats.tsv), that fall correlates with MongoDB's majority write-concern wait time rising from 0.15 ms at 1 client to 0.81 ms at 256 and 1.86 ms at 1,024 (mean write latency 28,916 µs, container CPU 6.71 cores). The harness upgraded the container image from `mongo:7.0` to `mongo:8.0.38` in #8251 between the beta.23 snapshot and this one; no controlled single-host A/B across MongoDB versions was run here.
- **Both stores sustain E3 up to 256 clients:** PostgreSQL at 8,651.8/s (p99 47.4 ms) and MongoDB at 5,263.7/s (p99 91.6 ms). At 1,024 clients both still answer with no error: PostgreSQL rises to 9,491.7/s (p99 589.8 ms) while MongoDB drops to 4,399.0/s (p99 501.8 ms).
- **Contended keys peak lower.** With Zipf keys PostgreSQL peaked at 256 clients (17,561.9/s) and answered nearly the same at 1,024 (17,293.4/s, p99 362.5 ms); MongoDB peaked at 1,024 clients (14,040.0/s, p99 460.8 ms). One hot account peaked at 256 clients on PostgreSQL (11,486.1/s) and at 1,024 clients on MongoDB (9,204.7/s, p99 337.9 ms; sustainable 8,317.0/s at 256). None was generator-bound.

### E1 to its limit

| Sweep | Peak | Why it stopped | The steps past the peak |
| --- | ---: | --- | --- |
| PostgreSQL, uniform | 37,677.5/s at 1,024 | 8,192 clients fell 45.4% below the peak (0.5% failed) | 4,096: 36,409.0/s; 4,096 again: 37,471.8/s; 8,192: 20,565.5/s answered (2,952 × 429) |
| PostgreSQL, Zipf | 17,561.9/s at 256 | 4,096 clients failed 14.4% | 4,096: 22,198.3/s answered (111,931 × 429) |
| PostgreSQL, one hot account | 11,486.1/s at 256 | 4,096 clients failed 46.4% | 4,096: 18,727.5/s answered (486,249 × 429) |
| MongoDB, uniform | 14,022.2/s at 256 | 8,192 clients failed 65.6% | 4,096: 11,645.5/s; 4,096 again: 11,400.1/s; 8,192: 9,021.3/s answered (515,370 × 429) |
| MongoDB, Zipf | 14,040.0/s at 1,024 | 4,096 clients failed 14.5% | 4,096: 16,733.7/s answered (84,922 × 429) |
| MongoDB, one hot account | 9,204.7/s at 1,024 | 4,096 clients failed 51.0% | 4,096: 10,412.8/s answered (324,537 × 429, 160 × 504) |

- Nearly every failure of a single node's E1 is the admission's 429, with 160 wait timeouts (504) in MongoDB's one-hot-account 4,096-client step. The node refused what its limits did not admit.
- The noise bands stay at the 3% floor on both uniform sweeps (PostgreSQL 36,409.0/s and 37,471.8/s at 4,096, 2.9% apart; MongoDB 11,645.5/s and 11,400.1/s, 2.1% apart).
- A step that the admission cuts back answers more than the clean steps below it with contended keys (both stores' Zipf and hot-account sweeps at 4,096 clients). That throughput is not a peak.

## Single node: E3 past its knee

| Session | E3 at 1,024 | p99 at 1,024 | E3 at 4,096, answered, p99 | Failed at 4,096 |
| --- | ---: | ---: | ---: | --- |
| PostgreSQL | 9,491.7/s | 589.8 ms | 6,321.5/s, 6,160.4 ms | 68.8%: 417,117 × 429, 770 × 504 |
| MongoDB | 4,399.0/s | 501.8 ms | 3,585.9/s, 6,225.9 ms | 79.2%: 408,247 × 429, 2,493 × 504 |

- Neither session failed a command at 1,024 clients or below. MongoDB's E3 peaked earlier, at 256 clients (5,263.7/s, p99 91.6 ms).
- At 4,096 clients the admission refuses about two thirds to four fifths at once (429), and a few hundred to a few thousand waits run out after 10 s (504).
- The node logs (`log-digest.md`) count, in the 4,096-client step, 6,246 throttle warnings from the saga's subscriptions (`PartitionThrottle`, the downstream pushed back) on PostgreSQL (plus 613 in the 1,024-client step), and 4,006 on MongoDB (plus 93 in the 1,024-client step).

## Three nodes on one host

| Store | Measurement | Peak or result, p99 | At 4,096 clients, answered, p99 | Failed at 4,096 |
| --- | --- | ---: | ---: | --- |
| PostgreSQL | E1 sweep | 21,417.7/s at 1,024, 107.5 ms | 22,038.9/s, 520.2 ms | 8.5%: 61,296 × 429 |
| PostgreSQL | E3 sweep | 7,221.8/s at 1,024, 389.1 ms | 6,422.9/s, 6,553.6 ms | 8.2%: 17,087 × 429, 148 × 504 |
| PostgreSQL | E1, 1,024 clients, 60 s | 20,435.7/s, 115.7 ms | | |
| PostgreSQL | E3, 1,024 clients, 60 s | 6,087.9/s, 745.5 ms | | |
| MongoDB | E1 sweep | 13,204.0/s at 1,024, 205.8 ms | 13,215.4/s, 999.4 ms | 10.1%: 44,381 × 429 |
| MongoDB | E3 sweep | 4,160.6/s at 256, 107.0 ms | 3,731.8/s, 6,750.2 ms | 7.2%: 4,758 × 429, 3,989 × 504 |
| MongoDB | E1, 1,024 clients, 60 s | 12,887.0/s, 204.8 ms | | |
| MongoDB | E3, 1,024 clients, 60 s | 4,193.6/s, 737.3 ms | | |

- No command failed at 1,024 clients or below in either cluster. Three sweeps peaked at 1,024 clients; MongoDB's E3 sweep peaked at 256 clients (4,160.6/s, p99 107.0 ms; its 1,024-client step answered 4,057.3/s at p99 749.6 ms).
- The sweep's 1,024 step and the fixed 60 s run at 1,024 differ by 2% (MongoDB E1) to 16% (PostgreSQL E3) within one session.
- The three nodes share the host with the stores and the load generator; the cluster's numbers are this host's, not a deployment's. They are not a measure of what a cluster gains over one node.

### The nodes' warnings

From each session's `log-digest.md` (the node logs are not committed):

- **Throttle warnings.** The saga's subscriptions throttled partitions whose downstream pushed back, in E3's 4,096-client step on every session and in its 1,024 step on three of them: 54,704 lines across PostgreSQL's three nodes in its 4,096 step (plus 355 in 1,024), and 20,123 on MongoDB's. On a single PostgreSQL node the transport sink's subscription throttled too, 1,143 lines in the Zipf sweep's 4,096-client step.
- **The query store's admission.** A single PostgreSQL node logged once that the query store ran as many queries as it allows and refused some (`wow.query.busy`), in the Zipf sweep's 4,096-client step.
- **The internal channel.** The signal sender dropped one wait signal on each cluster in E3's 4,096-client step; in both cases the wait was already over before the signal was sent.
- **Single node, PostgreSQL, high-concurrency E1 steps.** 34 lines in which Netty could not set `TCP_NODELAY` on a connection being accepted (`SocketException: Invalid argument`: 13 in `e1-top`'s 4,096-client rerun and 21 in Zipf's 1,024-client step). No command failed in those steps.
- **Connection resets** (`FluxReceive`, "observed post termination") as the load generator closes its connections at a step's end, on both single-node sessions (95 lines on PostgreSQL, 71 on MongoDB).
- **Startup.** Each node logs the anonymous caller warning and the single-broker command topic replication factor warning once. No snapshot fallback warnings (`KernelSnapshots`) appeared in any session.

## Limits

- One machine, one run each; no A/A pair in the snapshot itself. The noise band rests on one repeat of 4,096 clients a sweep.
- **A sweep's low steps cannot carry a comparison.** Each is one 30 s step in one session, and on this machine the stores' flush runs in one of two modes that change between two steps (the earlier snapshot's anomaly, in the [`d9b0781205` report](https://github.com/Ahoo-Wang/Wow/blob/e3a4e937aa/test/benchmarks/results/reports/m5max-snapshot.md#two-modes-at-4-to-16-clients-in-every-build-measured-the-stores-flush)). A comparison at 1–256 clients needs each low step repeated, or arms interleaved in one window, with the stores' flush time beside it.
- Three nodes share the host with the stores and the load generator, so the cluster's numbers are this host's, not a deployment's. Scaling across separate machines is not measured.
- Nothing checks the accounts' balances or the logs' continuity after a run.
- A sweep records no resources but the host's and, on MongoDB, the store's (`mongo-stats.tsv`): the node's CPU and GC are known only as the host's total (`host-load.tsv`).
- Only a single node's E1 goes past 4,096 clients; E3 and the clusters stop there.

## Reproduce

From a clean checkout at `385f3accbf` on this machine, with the builds of `bench.sh build` (`./gradlew :benchmark-server:installDist :benchmark-load:installDist`), JDK 25 (`JAVA_HOME=$(/usr/libexec/java_home -v 25)`), and no other JVM running:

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
