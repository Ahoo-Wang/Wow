# Saturation snapshot on Apple M5 Max

The latest saturation snapshot of Wow 10 on the local Apple M5 Max (decision D391 keeps one). It has:

- single-node closed-loop ceilings on disk, PostgreSQL and MongoDB, with uniform, Zipf and one-hot-account keys for E1 and uniform keys for E3;
- three nodes on this one host.

Measured on 2026-12-08, from 20:09 to 21:26 (PST), at `d64fb61ad0`, the code baseline of 10.0.0-rc.2, the benchmark's JVMs on JDK 25. It replaces the snapshot at [`385f3accbf`](https://github.com/Ahoo-Wang/Wow/blob/12258d5b48/test/benchmarks/results/reports/m5max-snapshot.md) (10.0.0-rc.1); no figure here is set beside that one's. The raw results and the scripts are in [`m5max-snapshot/`](m5max-snapshot/).

## Setup

| | |
| --- | --- |
| Commit measured | `d64fb61ad0aed5bdc21811d9956df5b8b9ebd131` (the code baseline of 10.0.0-rc.2); the server and the load generator are that commit's clean builds (`environment.txt`: no changed paths; each sweep's `install.txt`: `dirty=no`) |
| The JDK | Temurin 25.0.5+8 for the servers and the load generator (D393) |
| Machine | Apple M5 Max (`Mac17,14`), 18 cores (6 Super + 12 Performance), 64 GB, macOS 27.2.1 (26B131) |
| Container engine | OrbStack 2.2.5, Docker engine 29.8.2 with 16 CPUs and 48,159 MiB |
| Stores | PostgreSQL 17.12-alpine (`max_wal_size=8GB`, `checkpoint_timeout=15min`, `wal_compression=lz4`, `shared_buffers=512MB`), MongoDB 8.0.38 (a one-member replica set, WiredTiger cache 2 GB), Kafka 7.4.0 (KRaft), each image pinned by digest; on the engine's disk, not tmpfs ([`compose.yml`](../../harness/compose.yml)) |
| Nodes | One node, or three on this host; each `-Xms1g -Xmx1g -XX:+UseG1GC`; the server's defaults, its state stream published to Kafka |
| Data | 100,000 accounts, seeded and primed once a session (`--prime --seed-concurrency=128`) |
| Sweeps | Closed loop, 1, 4, 16, 64, 256, 1,024 and 4,096 clients (`--sweep --growth=4 --max-concurrency=4096`), 10 s of warm-up and 30 s measured a step; the load generator ends a sweep after a step that failed more than 1% of its commands. Three nodes also run E1 and E3 at a fixed 1,024 clients, 15 s of warm-up and 60 s measured |
| Past 4,096 clients | A single node's E1 sweeps whose 4,096-client step failed 1% or less go on: 4,096 clients again, then 8,192, then 12,288 if 8,192 still rose past the noise band and failed 1% or less ([`summarize.py --peak`](m5max-snapshot/scripts/summarize.py), `e1-peak.md`, `e1-zipf-peak.md`, `e1-hot-peak.md`). No sweep got to 12,288 |
| Load generator | No step was generator-bound (80% of its processors, or 0.9 of a core for its busiest thread; `SUMMARY.md`) |
| Host record | `host.txt` before and after each measurement, `host-load.tsv` every 10 s during it; on MongoDB, `mongo-stats.tsv` beside each sweep (the journal's syncs and their time, every second) |
| Scripts | [`run-all.sh`](m5max-snapshot/scripts/run-all.sh) as committed with the last snapshot, unchanged |

### The window

The machine is shared. The run held the batch lock (`bench.sh lock`) and began once no other session's work was running. A step is **disturbed** when the other processes used 2 cores or more on average over it, or another container half a core. It is **void** when another JVM ran, or an allowed JVM used 5% of a core or more in two samples in a row, or an allowed Gradle daemon's log records a build request (`summarize.py`).

- **Allowed JVMs**: five idle JVMs already running when the window began, left running and allowed by their pids (`environment.txt`): two Gradle daemons, two Kotlin compile daemons and an eShop service another session had left. Over the 18 measurements' 354 samples they used 0.6% of a core on average and 77.4% at most; no two samples in a row reached 5%, and no daemon's log recorded a build request (`SUMMARY.md`; each sweep's `allowed-jvms.txt` lists the single-sample spikes).
- **No measurement was disturbed or void**, no other JVM ran, and none was rerun (`SUMMARY.md`).
- A dry run on each store before the window (1,000 accounts) was clean.

## How to read the numbers

- A **peak** is the throughput of the best step that failed 1% of its commands or less. A step that failed more is listed apart, with its answered throughput and its failures by kind, and is not a peak:
  - 429 `wow.command.busy` is the node's admission refusing a command by its configured limits;
  - 504 `wow.wait.timeout` is a wait that ran out.
- A peak is a lower bound, written `≥`, only where the measurement could not go further: the sweep's last step, with the steps past it failed.
- E1 on a single node is measured to its limit. Where the throughput was still rising at the last step that failed 1% or less, the text says so. The noise band is the difference between the two runs of 4,096 clients that failed 1% or less, 3% at least.
- The **sustainable** throughput is that of the sweep's highest step with a p99 of 200 ms or less and no error.
- A step's p50 and p99 are of the answered commands: the load generator times only the commands that succeeded (`ClosedLoop.kt`). Past the failures, compare the answered rate, not the failed share, since a command refused at once comes back at once.
- Each number is one run. Within this snapshot, two measures of the same step differ by 0.1% to 0.4% on single-node E1 at 4,096 clients and by 1% to 21% between a three-node sweep's 1,024 step and its fixed 1,024-client run (next sections).
- A cause is stated only where a controlled run showed it; elsewhere the text says "correlates with" or "inferred" and gives the evidence.

## Single node: ceilings

| Measurement | PostgreSQL peak | PostgreSQL sustainable | MongoDB peak | MongoDB sustainable |
| --- | ---: | ---: | ---: | ---: |
| E1, uniform | 40,793.0/s at 1,024 | 38,888.5/s at 4,096, p99 198.7 ms | 14,709.1/s at 256 | 14,709.1/s at 256, p99 31.5 ms |
| E1, Zipf | 18,694.6/s at 256 | 18,694.6/s at 256, p99 35.3 ms | 14,921.7/s at 1,024 | 14,243.3/s at 256, p99 42.5 ms |
| E1, one hot account | 10,295.7/s at 1,024 | 10,085.1/s at 256, p99 155.6 ms | 10,337.7/s at 1,024 | 9,727.9/s at 256, p99 90.6 ms |
| E3, uniform | 8,837.8/s at 1,024 | 8,436.3/s at 256, p99 69.1 ms | 5,482.5/s at 256 | 5,482.5/s at 256, p99 81.9 ms |

- **PostgreSQL's uniform E1 peaked at 1,024 clients** (40,793.0/s, p99 44.8 ms). Its 4,096-client step stayed just within the 200 ms line, so the sustainable throughput is that step's: 38,888.5/s at p99 198.7 ms in `e1-sweep`, and 38,737.9/s at p99 188.4 ms in the `e1-top` rerun.
- **MongoDB's figures were measured on the `mongo:8.0.38` image as shipped** (`GLIBC_TUNABLES=glibc.pthread.rseq=0`): with `rseq=1` the same build's uniform E1 ran 29,109.7–29,359.9/s at 1,024 clients against 11,367.6–11,370.1/s (#8681, MongoDB 8.0's allocator in the MongoDB operations page). The next snapshot measures with the variable set.
- **MongoDB's uniform E1 peaked at 256 clients** (14,709.1/s, p99 31.5 ms) and fell to 11,084.3/s at 1,024 clients (p99 329.7 ms) and 12,488.0/s at 4,096 (rerun 12,474.7/s). In [`1-S-mongo/e1-sweep/mongo-stats.tsv`](m5max-snapshot/1-S-mongo/e1-sweep/mongo-stats.tsv), that fall correlates with MongoDB's majority write-concern wait time rising from 0.16 ms at 1 client to 0.73 ms at 256 and 2.25 ms at 1,024, its mean write latency from 5,579 µs at 256 clients to 28,781 µs at 1,024, and its container's CPU from 3.39 cores to 6.80.
- **Both stores sustain E3 up to 256 clients:** PostgreSQL at 8,436.3/s (p99 69.1 ms) and MongoDB at 5,482.5/s (p99 81.9 ms). At 1,024 clients both still answer with no error: PostgreSQL rises to 8,837.8/s (p99 757.8 ms) while MongoDB drops to 4,480.8/s (p99 518.1 ms).
- **Contended keys peak lower.** With Zipf keys PostgreSQL peaked at 256 clients (18,694.6/s) and answered nearly the same at 1,024 (18,514.6/s, p99 350.2 ms); MongoDB peaked at 1,024 clients (14,921.7/s, p99 428.0 ms), still rising when its 4,096-client step failed. One hot account peaked at 1,024 clients on both: PostgreSQL 10,295.7/s (p99 413.7 ms; sustainable 10,085.1/s at 256) and MongoDB 10,337.7/s (p99 245.8 ms; sustainable 9,727.9/s at 256), MongoDB's still rising. None was generator-bound.

### E1 to its limit

| Sweep | Peak | Why it stopped | The steps past the peak |
| --- | ---: | --- | --- |
| PostgreSQL, uniform | 40,793.0/s at 1,024 | 8,192 clients failed 3.2% | 4,096: 38,888.5/s; 4,096 again: 38,737.9/s; 8,192: 21,879.5/s answered (21,743 × 429) |
| PostgreSQL, Zipf | 18,694.6/s at 256 | 4,096 clients failed 14.7% | 4,096: 24,514.9/s answered (126,740 × 429) |
| PostgreSQL, one hot account | 10,295.7/s at 1,024 | 4,096 clients failed 46.9% | 4,096: 20,740.4/s answered (548,970 × 429) |
| MongoDB, uniform | 14,709.1/s at 256 | 8,192 clients failed 68.2% | 4,096: 12,488.0/s; 4,096 again: 12,474.7/s; 8,192: 9,494.6/s answered (610,271 × 429) |
| MongoDB, Zipf | 14,921.7/s at 1,024 | 4,096 clients failed 14.9% | 4,096: 17,494.9/s answered (91,534 × 429) |
| MongoDB, one hot account | 10,337.7/s at 1,024 | 4,096 clients failed 52.0% | 4,096: 10,853.5/s answered (352,196 × 429, 320 × 504) |

- Nearly every failure of a single node's E1 is the admission's 429, with 320 wait timeouts (504) in MongoDB's one-hot-account 4,096-client step. The node refused what its limits did not admit.
- The noise bands stay at the 3% floor on both uniform sweeps (PostgreSQL 38,888.5/s and 38,737.9/s at 4,096, 0.4% apart; MongoDB 12,488.0/s and 12,474.7/s, 0.1% apart).
- A step that the admission cuts back answers more than the clean steps below it with contended keys (both stores' Zipf and hot-account sweeps at 4,096 clients). That throughput is not a peak.

## Single node: E3 past its knee

| Session | E3 at 1,024 | p99 at 1,024 | E3 at 4,096, answered, p99 | Failed at 4,096 |
| --- | ---: | ---: | ---: | --- |
| PostgreSQL | 8,837.8/s | 757.8 ms | 6,222.6/s, 7,503.9 ms | 69.4%: 422,730 × 429, 488 × 504 |
| MongoDB | 4,480.8/s | 518.1 ms | 3,903.5/s, 6,717.4 ms | 71.9%: 297,196 × 429, 2,778 × 504 |

- Neither session failed a command at 1,024 clients or below. MongoDB's E3 peaked earlier, at 256 clients (5,482.5/s, p99 81.9 ms).
- At 4,096 clients the admission refuses about seven commands in ten at once (429), and a few hundred to a few thousand waits run out after 10 s (504).
- The node logs (`log-digest.md`) count, in the 4,096-client step, 7,594 throttle warnings from the saga's subscriptions (`PartitionThrottle`, the downstream pushed back) on PostgreSQL, and 3,687 on MongoDB (plus 15 in the 1,024-client step).

## Three nodes on one host

| Store | Measurement | Peak or result, p99 | At 4,096 clients, answered, p99 | Failed at 4,096 |
| --- | --- | ---: | ---: | --- |
| PostgreSQL | E1 sweep | 24,635.2/s at 1,024, 93.7 ms | 25,176.9/s, 458.8 ms | 8.3%: 68,773 × 429 |
| PostgreSQL | E3 sweep | 8,116.2/s at 1,024, 374.8 ms | 6,999.9/s, 6,225.9 ms | 7.1%: 14,812 × 429, 1,177 × 504 |
| PostgreSQL | E1, 1,024 clients, 60 s | 23,253.3/s, 102.9 ms | | |
| PostgreSQL | E3, 1,024 clients, 60 s | 6,437.0/s, 786.4 ms | | |
| MongoDB | E1 sweep | 12,970.1/s at 256, 36.4 ms | 11,566.0/s, 1,327.1 ms | 12.0%: 47,135 × 429 |
| MongoDB | E3 sweep | 4,415.9/s at 256, 154.6 ms | 3,913.7/s, 8,355.8 ms | 5.6%: 5,629 × 429, 1,298 × 504 |
| MongoDB | E1, 1,024 clients, 60 s | 12,106.9/s, 342.0 ms | | |
| MongoDB | E3, 1,024 clients, 60 s | 4,182.8/s, 745.5 ms | | |

- No command failed at 1,024 clients or below in either cluster. PostgreSQL's two sweeps peaked at 1,024 clients; MongoDB's two peaked at 256 clients (their 1,024-client steps answered 11,883.6/s at p99 387.1 ms on E1 and 4,243.4/s at p99 704.5 ms on E3).
- The sweep's 1,024 step and the fixed 60 s run at 1,024 differ by 1% (MongoDB E3) to 21% (PostgreSQL E3) within one session.
- The three nodes share the host with the stores and the load generator; the cluster's numbers are this host's, not a deployment's. They are not a measure of what a cluster gains over one node.

### The nodes' warnings

From each session's `log-digest.md` (the node logs are not committed):

- **Throttle warnings.** The saga's subscriptions throttled partitions whose downstream pushed back, in E3's 4,096-client step on every session and in its 1,024 step on both MongoDB sessions: 54,668 lines across PostgreSQL's three nodes in its 4,096 step, and 21,056 on MongoDB's (plus 34 in 1,024). On a single PostgreSQL node the transport sink's subscription throttled too, 1,667 lines in the Zipf sweep (3 in its 1,024-client step, 1,664 in its 4,096).
- **The query store's admission.** A single PostgreSQL node logged once that the query store ran as many queries as it allows and refused some (`wow.query.busy`), in the Zipf sweep's 1,024-client step.
- **The internal channel.** The signal sender dropped one wait signal on each cluster in E3's 4,096-client step; in both cases the wait was already over before the signal was sent.
- **Single node, the 4,096-client rerun of E1 (`e1-top`).** Lines in which Netty could not set `TCP_NODELAY` on a connection being accepted (`SocketException: Invalid argument`): 15 on PostgreSQL, 31 on MongoDB. No command failed in those steps.
- **Connection resets** (`FluxReceive`, "observed post termination") as the load generator closes its connections at a step's end, on both single-node sessions (143 lines on PostgreSQL, 174 on MongoDB).
- **Startup.** Each node logs the anonymous caller warning and the single-broker command topic replication factor warning once. No snapshot fallback warnings (`KernelSnapshots`) appeared in any session.

## Limits

- One machine, one run each; no A/A pair in the snapshot itself. The noise band rests on one repeat of 4,096 clients a sweep.
- **A sweep's low steps cannot carry a comparison.** Each is one 30 s step in one session, and on this machine the stores' flush runs in one of two modes that change between two steps (the earlier snapshot's anomaly, in the [`d9b0781205` report](https://github.com/Ahoo-Wang/Wow/blob/e3a4e937aa/test/benchmarks/results/reports/m5max-snapshot.md#two-modes-at-4-to-16-clients-in-every-build-measured-the-stores-flush)). A comparison at 1–256 clients needs each low step repeated, or arms interleaved in one window, with the stores' flush time beside it.
- Three nodes share the host with the stores and the load generator, so the cluster's numbers are this host's, not a deployment's. Scaling across separate machines is not measured.
- Nothing checks the accounts' balances or the logs' continuity after a run.
- A sweep records no resources but the host's and, on MongoDB, the store's (`mongo-stats.tsv`): the node's CPU and GC are known only as the host's total (`host-load.tsv`).
- Only a single node's E1 goes past 4,096 clients; E3 and the clusters stop there.

## Reproduce

From a clean checkout at `d64fb61ad0` on this machine, with the builds of `bench.sh build` (`./gradlew :benchmark-server:installDist :benchmark-load:installDist`), JDK 25 (`JAVA_HOME=$(/usr/libexec/java_home -v 25)`), and no other JVM running:

```bash
test/benchmarks/results/reports/m5max-snapshot/scripts/run-all.sh
```

An idle JVM that cannot be stopped is allowed by its pid, `ALLOW_JVM_PIDS="<pid> …"`. `01-single-node.sh <backend>` or `02-three-nodes.sh <backend>` reruns one session. A measurement with a void or disturbed step runs again in its session once the host is quiet, at most twice, and the attempt stays as `<measurement>.void-<n>/`.

The scripts write the raw output under `test/benchmarks/results/e2e/` (ignored by git); `curate` in [`lib.sh`](m5max-snapshot/scripts/lib.sh) copies into [`m5max-snapshot/`](m5max-snapshot/) what this report rests on. The node logs are not committed; each session's `log-digest.md` counts their warnings and errors by message and by step. In the committed copy, the machine's local paths are written as `<checkout>` (the checkout the run used) and `~` (the home directory), and the names of unrelated desktop processes and containers are replaced (`desktop app`, `unrelated-container`), their counts and other fields kept.

| Path | What |
| --- | --- |
| [`SUMMARY.md`](m5max-snapshot/SUMMARY.md) | Every measurement's peak, sustainable throughput, the steps that failed more than 1%, the steps marked disturbed or void, the load before and after |
| [`summary.json`](m5max-snapshot/summary.json) | The same, with every step, as `bench-headline.mjs` reads it for [`headline.json`](m5max-snapshot/headline.json) |
| `1-S-<backend>/` | The single-node session: `up.log`, `up-prime.json`, `up-settle.json`, `host.txt`, `log-digest.md`, the three `*-peak.md`, and a directory per sweep (`saturation.json`, `summary.md`, `saturate.log`, `settle.*`, `install.txt`, `host.txt`, `host-load.tsv`, `allowed-jvms.txt`, and on MongoDB `mongo-stats.tsv`), the steps past 4,096 clients in `<sweep>-top/` |
| `3-N-<backend>/` | The three-node session, likewise, with the fixed 1,024-client runs `e1-c1024/` and `e3-c1024/` |
| `0*-*.log`, `environment.txt` | Each script's output, and the window's record: the commit, the builds, the machine, the engine, the JDK and the allowed JVMs |
| [`scripts/`](m5max-snapshot/scripts/) | `run-all.sh`, `01-single-node.sh`, `02-three-nodes.sh`, `lib.sh`, `summarize.py`, `hostload.py`, `digest-logs.py`, and the earlier snapshot's `03-e1-hot-arms.sh`, `04-mongo-store-cost.sh`, `store-cost.py` and `arm-install.sh`, which this one did not run |
