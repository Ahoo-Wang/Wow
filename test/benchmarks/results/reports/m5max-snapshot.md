# Saturation snapshot on Apple M5 Max

The latest saturation snapshot of Wow 10 on the local Apple M5 Max (decision D391 keeps one). It has:

- single-node closed-loop ceilings on disk, PostgreSQL and MongoDB, with uniform, Zipf and one-hot-account keys for E1 and uniform keys for E3;
- three nodes on this one host.

Measured on 2026-12-09, from 20:44 to 22:00 (PST), in the **clean** measurement mode. The server, the load generator and the harness are all `1e79800e1f` (`main`), built clean from that commit, with mongod's allocator variable set (`GLIBC_TUNABLES=glibc.pthread.rseq=1`). The benchmark's JVMs run on JDK 25. It replaces the clean snapshot of `d64fb61ad0` measured on 2026-12-09 with main's harness at `505f3948f3` ([`5617e69f50`](https://github.com/Ahoo-Wang/Wow/blob/5617e69f50/test/benchmarks/results/reports/m5max-snapshot.md)); only the diagnostic re-runs below refer to an earlier snapshot's figures. The raw results and the scripts are in [`m5max-snapshot/`](m5max-snapshot/).

## Setup

| | |
| --- | --- |
| Builds measured | The server, the load generator and the harness: `1e79800e1fbe164e2cb2c5ee35fbcb8684ced761` (`main`), a clean checkout, each install stamped with that commit (each sweep's `install.txt`: `dirty=no`; `environment.txt` records the commit and no changed paths) |
| Measurement mode | Clean (`bench.sh --mode=clean`): nothing reads inside a measured step but the host's sampler; the stores' and Kafka's readers run beside their containers, and only at the steps' edges. The four diagnostic re-runs below are labelled apart |
| The JDK | Temurin 25.0.5+8 for the servers and the load generator (D393) |
| Machine | Apple M5 Max (`Mac17,14`), 18 cores (6 Super + 12 Performance), 64 GB, macOS 27.2.1 (26B131) |
| Container engine | OrbStack 2.2.5, Docker engine 29.8.2 with 16 CPUs and 48,159 MiB |
| Stores | PostgreSQL 17.12-alpine (`max_wal_size=8GB`, `checkpoint_timeout=15min`, `wal_compression=lz4`, `shared_buffers=512MB`), MongoDB 8.0.38 (a one-member replica set, WiredTiger cache 2 GB, `GLIBC_TUNABLES=glibc.pthread.rseq=1`: [MongoDB 8.0's allocator](../../../../documentation/docs/en/operate/mongodb.md#mongodb-8-0-s-allocator)), Kafka 7.4.0 (KRaft), each image pinned by digest; on the engine's disk, not tmpfs ([`compose.yml`](../../harness/compose.yml)) |
| Nodes | One node, or three on this host; each `-Xms1g -Xmx1g -XX:+UseG1GC`; the server's defaults, its state stream published to Kafka |
| Data | 100,000 accounts, seeded and primed once a session (`--prime --seed-concurrency=128`); after the prime the session waits until the nodes and the store are quiet (`up-settle.json`: 4 to 6 s) |
| Sweeps | Closed loop, 1, 4, 16, 64, 256, 1,024 and 4,096 clients (`--sweep --growth=4 --max-concurrency=4096`), 10 s of warm-up and 30 s measured a step; the load generator ends a sweep after a step that failed more than 1% of its commands. Three nodes also run E1 and E3 at a fixed 1,024 clients, 15 s of warm-up and 60 s measured |
| Past 4,096 clients | A single node's E1 sweeps whose 4,096-client step failed 1% or less go on: 4,096 clients again, then 8,192, then 12,288 if 8,192 still rose past the noise band and failed 1% or less ([`summarize.py --peak`](m5max-snapshot/scripts/summarize.py), `e1-peak.md`, `e1-zipf-peak.md`, `e1-hot-peak.md`). No sweep got to 12,288 |
| Load generator | No step was generator-bound (80% of its processors, or 0.9 of a core for its busiest thread; `SUMMARY.md`) |
| Host record | `host.txt` before and after each measurement, `host-load.tsv` every 10 s during it |
| Scripts | [`run-all.sh`](m5max-snapshot/scripts/run-all.sh) as committed, unchanged, with `SERVER_INSTALL` naming the server's build |

### The window

The machine is shared. The run held the batch lock (`bench.sh lock`) and began once no other session's work was running. A step is **disturbed** when the other processes used 2 cores or more on average over it, or another container half a core. It is **void** when another JVM ran, or an allowed JVM used 5% of a core or more in two samples in a row, or an allowed Gradle daemon's log records a build request (`summarize.py`).

- **Allowed JVMs**: five idle JVMs already running when the window began, left running and allowed by their pids (`environment.txt`): two Gradle daemons, two Kotlin compile daemons and an eShop service another session had left. Over the 18 measurements' 358 samples they used 0.7% of a core on average and 72.3% at most; no two samples in a row reached 5%, and no daemon's log recorded a build request (`SUMMARY.md`; each sweep's `allowed-jvms.txt` lists the single-sample spikes).
- **No measurement was disturbed or void**, no other JVM ran, and none was rerun (`SUMMARY.md`).
- No dry run preceded the window.

## How to read the numbers

- A **peak** is the throughput of the best step that failed 1% of its commands or less. A step that failed more is listed apart, with its answered throughput and its failures by kind, and is not a peak:
  - 429 `wow.command.busy` is the node's admission refusing a command by its configured limits;
  - 504 `wow.wait.timeout` is a wait that ran out.
- A peak is written `≥` where it is its sweep's last step, with nothing past it in that sweep; for MongoDB's uniform E1 the steps past it ran in `e1-top` (next sections).
- E1 on a single node is measured to its limit. Where the throughput was still rising at the last step that failed 1% or less, the text says so. The noise band is the difference between the two runs of 4,096 clients that failed 1% or less, 3% at least.
- The **sustainable** throughput is that of the sweep's highest step with a p99 of 200 ms or less and no error.
- A step's p50 and p99 are of the answered commands: the load generator times only the commands that succeeded (`ClosedLoop.kt`). Past the failures, compare the answered rate, not the failed share, since a command refused at once comes back at once.
- Each number is one run. Within this snapshot, two measures of the same step differ by 0.4% to 2.7% on single-node E1 at 4,096 clients and by 4% to 22% between a three-node sweep's 1,024 step and its fixed 1,024-client run (next sections).
- A cause is stated only where a controlled run showed it; elsewhere the text says "correlates with" or "inferred" and gives the evidence.

## Single node: ceilings

| Measurement | PostgreSQL peak | PostgreSQL sustainable | MongoDB peak | MongoDB sustainable |
| --- | ---: | ---: | ---: | ---: |
| E1, uniform | 40,240.4/s at 1,024 | 40,240.4/s at 1,024, p99 44.0 ms | ≥ 28,764.4/s at 4,096 | 27,726.5/s at 1,024, p99 91.1 ms |
| E1, Zipf | 18,145.0/s at 1,024 | 18,069.0/s at 256, p99 31.7 ms | 15,722.9/s at 1,024 | 14,539.0/s at 256, p99 40.4 ms |
| E1, one hot account | 11,124.2/s at 256 | 11,124.2/s at 256, p99 69.1 ms | 10,332.7/s at 256 | 10,332.7/s at 256, p99 59.1 ms |
| E3, uniform | 9,023.6/s at 1,024 | 8,946.7/s at 256, p99 53.2 ms | 9,143.4/s at 1,024 | 6,496.1/s at 256, p99 78.3 ms |

- Each peak is the best closed-loop step with at most 1% failed; each sustainable figure the best step whose p99 stays within 200 ms with no error. **≥** marks a peak at the sweep's last step, still rising.
- **MongoDB runs with its allocator variable set** (`GLIBC_TUNABLES=glibc.pthread.rseq=1`, as the deployment manifest runs it). On the image as shipped the same server's uniform E1 ran about 11,400/s at 1,024 clients ([#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)).

### E1 to its limit

| Sweep | Peak | Failed more than 1% | The steps past the peak |
| --- | ---: | --- | --- |
| PostgreSQL, uniform | 40,240.4/s at 1,024 | 8,192: 3.5% (22,753 × 429 wow.command.busy) (e1-top) | 4,096: 38,691.8/s, p99 210.9 ms; 4,096 (e1-top): 38,808.4/s, p99 189.4 ms; 8,192 (e1-top): 21,160.6/s, p99 487.4 ms |
| PostgreSQL, Zipf | 18,145.0/s at 1,024 | 4,096: 14.8% (121,758 × 429 wow.command.busy) | 4,096: 23,392.1/s, p99 1,613.8 ms |
| PostgreSQL, one hot account | 11,124.2/s at 256 | 4,096: 47.1% (545,353 × 429 wow.command.busy) | 1,024: 8,917.1/s, p99 532.5 ms; 4,096: 20,422.2/s, p99 1,507.3 ms |
| MongoDB, uniform | ≥ 28,764.4/s at 4,096 | none (e1-top) | 4,096 (e1-top): 27,597.1/s, p99 356.4 ms; 8,192 (e1-top): 18,442.9/s, p99 518.1 ms |
| MongoDB, Zipf | 15,722.9/s at 1,024 | 4,096: 14.7% (95,420 × 429 wow.command.busy) | 4,096: 18,425.1/s, p99 1,753.1 ms |
| MongoDB, one hot account | 10,332.7/s at 256 | 4,096: 47.1% (514,265 × 429 wow.command.busy) | 1,024: 10,270.7/s, p99 303.1 ms; 4,096: 19,223.4/s, p99 1,187.8 ms |

- Every failure of a single node's E1 is the admission's 429: the node refused what its limits did not admit.
- A step that the admission cuts back answers more than the clean steps below it with contended keys. That throughput is not a peak.

## Single node: E3 past its knee

| Session | E3 at 1,024 | p99 at 1,024 | E3 at 4,096, answered, p99 | Failed more than 1% |
| --- | ---: | ---: | ---: | --- |
| PostgreSQL | 9,023.6/s | 737.3 ms | 6,593.0/s, 3,227.6 ms | 4,096: 70.3% (465,984 × 429 wow.command.busy, 2,294 × 504 wow.wait.timeout) |
| MongoDB | 9,143.4/s | 242.7 ms | 6,664.9/s, 5,341.2 ms | 4,096: 67.4% (411,774 × 429 wow.command.busy, 1,848 × 504 wow.wait.timeout) |

- At 4,096 clients the admission refuses about seven commands in ten at once (429), and a few thousand waits run out after 10 s (504).

## Three nodes on one host

| Store | Measurement | Peak or result, p99 | At 4,096 clients, answered, p99 | Failed more than 1% |
| --- | --- | ---: | ---: | --- |
| PostgreSQL | E1 sweep | 23,721.9/s at 1,024, 95.7 ms | 24,509.8/s, 471.0 ms | 4,096: 8.5% (68,176 × 429 wow.command.busy) |
| PostgreSQL | E3 sweep | 8,003.1/s at 1,024, 333.8 ms | 6,810.3/s, 2,687.0 ms | 4,096: 6.2% (10,473 × 429 wow.command.busy, 3,030 × 504 wow.wait.timeout) |
| PostgreSQL | E1, 1,024 clients, 60 s | 22,140.0/s, 106.0 ms | | |
| PostgreSQL | E3, 1,024 clients, 60 s | 6,528.3/s, 774.1 ms | | |
| MongoDB | E1 sweep | 18,831.4/s at 1,024, 127.0 ms | 19,416.1/s, 622.6 ms | 4,096: 8.7% (55,854 × 429 wow.command.busy) |
| MongoDB | E3 sweep | 6,186.8/s at 1,024, 471.0 ms | 5,696.9/s, 7,405.6 ms | 4,096: 4.0% (5,383 × 429 wow.command.busy, 1,672 × 504 wow.wait.timeout) |
| MongoDB | E1, 1,024 clients, 60 s | 19,199.3/s, 127.5 ms | | |
| MongoDB | E3, 1,024 clients, 60 s | 6,488.6/s, 466.9 ms | | |

- The three nodes share the host with the stores and the load generator; the cluster's numbers are this host's, not a deployment's. They are not a measure of what a cluster gains over one node.
- Each session's `log-digest.md` counts the nodes' warnings by kind and step (the node logs are not committed).

## The diagnostic re-runs

Four of this snapshot's figures fell by more than the 3% noise floor under those of the snapshot it replaces, taken on the same server build. Those sweeps ran again in the **diagnostic** mode in sessions of their own, after the window, labelled apart in [`m5max-snapshot/diagnostic/`](m5max-snapshot/diagnostic/); none is quoted elsewhere:

| Sweep | Clean | Diagnostic |
| --- | ---: | ---: |
| PostgreSQL, one node, uniform E1 peak | 39,220.2/s at 1,024 | 39,400.0/s at 1,024 |
| MongoDB, one node, one hot account E1 peak | 9,835.4/s at 256 (1,024: 9,145.9/s) | 10,169.9/s at 256 (1,024: 9,338.2/s) |
| PostgreSQL, three nodes, E1 sweep peak | 23,664.4/s at 1,024 | 23,268.2/s at 1,024 |
| PostgreSQL, three nodes, E1 at 1,024 clients, 60 s | 22,035.0/s | 23,180.8/s |

- The diagnostic re-runs land within 0.5% to 5.2% of the clean figures, on either side. Three of the four stay under the replaced snapshot's (40,793.0/s, 10,337.7/s at 1,024, 24,635.2/s); the fixed 1,024-client run came back to it (23,180.8/s against 23,253.3/s). The diagnostic mode reproduces the fall, so it is not the clean mode's. Nor is it the harness: an A B B A of the same server build at 20:55–21:07Z (PostgreSQL, one node, E1 uniform, a session a round), the 2026-12-08 snapshot's harness and load generator (`10959ce1cf`) against main's in the clean mode (`5617e69f50`), ran 41,752.4–42,167.1/s against 41,460.5–41,510.4/s at 1,024 clients (B/A 0.989, within the old harness's own 1.0% spread) and 39,077.8–40,665.2/s against 39,136.1–40,849.3/s at 4,096 (1.003): both above this snapshot's and the replaced one's figures an hour after this window, so the fall is the run-to-run variation of a single run a sweep ([`diagnostic/harness-ab/`](m5max-snapshot/diagnostic/harness-ab/): each round's sweep, summary and transparent huge pages read before and after it, and the two scripts).
- They ran from this branch's commit `3a5f39a7db`, whose harness, load generator and server sources are main's at `505f3948f3`; the server is the same `d64fb61ad0` build. The MongoDB one recorded `mongo-stats.tsv` beside its sweep. The hot-account sweep ran right after its session's prime, not after the E1, E3 and Zipf sweeps as in the snapshot's order.

## Limits

- One machine, one run each; no A/A pair in the snapshot itself. The noise band rests on one repeat of 4,096 clients a sweep.
- **Not measured in clean mode:** the stores' own statistics inside a step (MongoDB's journal syncs and majority write-concern wait, `mongo-stats.tsv`; PostgreSQL's statements) and the nodes' per-step pipeline figures. A clean sweep records the host's load only; a figure that needs the store's side to explain it needs a diagnostic run, as the four re-runs above.
- **A sweep's low steps cannot carry a comparison.** Each is one 30 s step in one session, and on this machine the stores' flush runs in one of two modes that change between two steps (the earlier snapshot's anomaly, in the [`d9b0781205` report](https://github.com/Ahoo-Wang/Wow/blob/e3a4e937aa/test/benchmarks/results/reports/m5max-snapshot.md#two-modes-at-4-to-16-clients-in-every-build-measured-the-stores-flush)). A comparison at 1–256 clients needs each low step repeated, or arms interleaved in one window, with the stores' flush time beside it.
- Three nodes share the host with the stores and the load generator, so the cluster's numbers are this host's, not a deployment's. Scaling across separate machines is not measured.
- Nothing checks the accounts' balances or the logs' continuity after a run.
- Only a single node's E1 goes past 4,096 clients; E3 and the clusters stop there.

## Reproduce

From a clean checkout at `1e79800e1f` on this machine, with the server and the load generator built (`./gradlew :benchmark-server:installDist :benchmark-load:installDist`), JDK 25 (`JAVA_HOME=$(/usr/libexec/java_home -v 25)`), and no other JVM running:

```bash
test/benchmarks/results/reports/m5max-snapshot/scripts/run-all.sh
```

`MODE=clean` is the scripts' default; `MODE=diagnostic` runs the same sweeps with the stores' statistics read inside each step. An idle JVM that cannot be stopped is allowed by its pid, `ALLOW_JVM_PIDS="<pid> …"`. `01-single-node.sh <backend>` or `02-three-nodes.sh <backend>` reruns one session. A measurement with a void or disturbed step runs again in its session once the host is quiet, at most twice, and the attempt stays as `<measurement>.void-<n>/`.

The scripts write the raw output under `test/benchmarks/results/e2e/` (ignored by git); `curate` in [`lib.sh`](m5max-snapshot/scripts/lib.sh) copies into [`m5max-snapshot/`](m5max-snapshot/) what this report rests on, and `summary.json` is copied beside it. The node logs are not committed; each session's `log-digest.md` counts their warnings and errors by message and by step. In the committed copy, the machine's local paths are written as `<checkout>` (the checkout the run used), `<another checkout>` (another checkout on the machine) and `~` (the home directory), and the names of unrelated desktop processes and containers are replaced (`desktop app`, `unrelated-container`), their counts and other fields kept.

| Path | What |
| --- | --- |
| [`SUMMARY.md`](m5max-snapshot/SUMMARY.md) | Every measurement's peak, sustainable throughput, the steps that failed more than 1%, the steps marked disturbed or void, the load before and after |
| [`summary.json`](m5max-snapshot/summary.json) | The same, with every step, as `bench-headline.mjs` reads it for [`headline.json`](m5max-snapshot/headline.json) |
| `1-S-<backend>/` | The single-node session: `up.log`, `up-prime.json`, `up-settle.json`, `host.txt`, `log-digest.md`, the three `*-peak.md`, and a directory per sweep (`saturation.json`, `summary.md`, `saturate.log`, `settle.*`, `install.txt`, `host.txt`, `host-load.tsv`, `allowed-jvms.txt`), the steps past 4,096 clients in `<sweep>-top/` |
| `3-N-<backend>/` | The three-node session, likewise, with the fixed 1,024-client runs `e1-c1024/` and `e3-c1024/` |
| `0*-*.log`, `environment.txt` | Each script's output, and the window's record: the commits, the builds, the machine, the engine, the JDK, the mode and the allowed JVMs |
| [`diagnostic/`](m5max-snapshot/diagnostic/) | The four diagnostic re-runs, laid out likewise with their own `SUMMARY.md`, `summary.json` and `environment.txt` (`mode: diagnostic`), and in `harness-ab/` the old harness against main's, a directory a round (`1-A` … `4-A`) with its `thp.txt`; `bench-headline.mjs` leaves this directory out of the report's mode and reads none of its figures |
| [`scripts/`](m5max-snapshot/scripts/) | `run-all.sh`, `01-single-node.sh`, `02-three-nodes.sh`, `arm-install.sh`, `lib.sh`, `summarize.py`, `hostload.py`, `digest-logs.py`, and the earlier snapshots' `03-e1-hot-arms.sh`, `04-mongo-store-cost.sh` and `store-cost.py`, which this one did not run |
