# Axon Framework 4 comparison on Apple M5 Max

This is the latest comparison of Wow 10 with Axon Framework 4 on the local Apple M5 Max; decision D391 keeps one.

- **Arms**: Wow with no bus against Axon Framework 4, one node each, on one PostgreSQL.
- **Rules**: D392's fairness rules, through the sessions suites of [`bench.mjs`](../../../../.github/scripts/bench.mjs), with this machine's settings. The comparison is measured on this workstation only; GitHub Actions is the guard run (a head's paired ratios against a baseline), not a place this comparison runs. Each part answers one or more of three questions:
  - same rate: for the same work, whose latency and cost are lower;
  - peak: how much each handles at most;
  - own share: with the same headroom, each one's latency and cost per command.
- **Suites**:
  - `m5max-axon-peak`: E1 and E3 to their peaks, then each arm at half of its own sustainable rate;
  - `m5max-axon-same-rate`: E1 and E3 at one rate for both;
  - `m5max-axon-pool-32`: both connection pools at 32 instead of Spring Boot's 10;
  - `m5max-axon-contention`: Zipf keys and hot keys.
- **When and what**: measured on 2026-12-09 and 10, from 23:39 to 02:40 (PST), in the **clean** measurement mode: the Wow server built at `1e79800e1f` (`main`), the Axon server, the harness and the load generator from the checkout at `dff7918e2e`.
- **Runtime**: both servers and the load generator ran on JDK 25 (D393).
- **History**: it replaces the comparison of 2026-11-04 at `cc11b16aa8`, measured before the clean mode existed. The first comparison round on the M5 Max ran on JDK 21 and left the tree (D391).
- **Raw results**: in [`m5max-axon/`](m5max-axon/): each part's `suite.json` and `summary.md`, every run's results, the run's combined [`report.md`](m5max-axon/report.md), and the host around each measurement ([`window.md`](m5max-axon/window.md)).

## Setup

| | |
| --- | --- |
| Commits measured | Wow server `1e79800e1fbe164e2cb2c5ee35fbcb8684ced761` (`main`), as its build stamp in `environment.txt` records; harness and load generator `dff7918e2e50eeed16e6a945773893e4fd673c4d`, which `environment.txt` records with no changed paths; the Axon server built in that checkout (its install path in `run.log`), with no stamp of its own |
| Machine | Apple M5 Max (`Mac17,14`), 18 cores (6 Super + 12 Performance), 64 GB, macOS 27.2.1 (26B131); OrbStack 2.2.5, Docker engine 29.8.2 with 16 CPUs and 48,159 MiB |
| CPU layout | None: macOS has no `taskset`. The load generator, the node and OrbStack's VM, which runs PostgreSQL, see every core. No Kafka ran, as neither arm uses one (`--no-bus`) |
| JVM | Temurin 25.0.5+8 for both servers and the load generator; `-Xms1g -Xmx1g -XX:+UseG1GC` |
| Store | PostgreSQL 17-alpine on the engine's disk ([`compose.yml`](../../harness/compose.yml)), a fresh one each session; HikariCP at Spring Boot's default, 10 connections, for both, except in `m5max-axon-pool-32` |
| Wow | The benchmark server at `1e79800e1f` (Spring Boot 4.2.0, WebFlux), `--wow.transport=none`, its defaults otherwise |
| Axon | Axon Framework 4.13.2 (`axon-bom` 4.13.3) on Spring Boot 3.5.16, WebFlux, as its reference guide configures production without Axon Server: JDBC event storage engine and token store, Jackson; every account cached with strong references (131,072 entries); a snapshot every 100 events, on two threads of its own; commands sent from 200 platform threads; the transfer's reactions in a tracking processor of 16 segments and threads, retried when they fail (`PropagatingErrorHandler`). Why Axon Framework 4 and not 5: [the benchmark README](../../README.md#the-industry-comparison) |
| Data | 100,000 accounts, seeded at concurrency 128 and primed at each session's start |
| Parts | Each sweep runs in sessions of its own, W A A W (one session per arm and round, two rounds, the arms in turn), so that no sweep runs behind the backlog an earlier one left. A part's same-rate and own-share runs share its sessions |
| Same rate | E1 at 3,600/s and E3 at 1,100/s, in open loop, 20 s of warm-up and 40 s measured: half of the lower arm's peak measured here (D392 ①), Axon's 7,174/s and 2,203/s, the means of its two sessions in `m5max-axon-peak` ([`rates.json`](m5max-axon/rates.json)) |
| Peak | Closed-loop sweeps from 1 client, doubling a step (D392 ②: a step between the last clean one and the first failed one) to 4,096, then on while the top step still gains more than 5%, up to 12,288: the most the client's 16,384 ephemeral ports to the node's one port allow, with 4,096 kept for the connections still closing. Located with 8 s steps after 3 s of warm-up, then the steps around the peak and the sustainable rate measured at full length, 30 s after 10 s. A sweep ends after a step that failed more than 1% |
| Own share | Each arm in open loop at 50% of the sustainable rate its own sweep found in the session, after the sweeps |
| Checks | Each session's store inspected once its node is quiet (correctness, storage); every run's anomalies; the host sampled every 10 s for the whole run (`host-load.tsv`), and each measurement judged by the samples of its window (`window.py`, D392 ⑧) |

What each server does for a command, shortened from the run's report (`axonParity` in `bench.mjs`). The HTTP row's Spring Boot 4.2.0 is the version catalog's at `1e79800e1f` (`gradle/libs.versions.toml`); the raw results do not record it:

| | Wow | Axon |
| --- | --- | --- |
| Event store | Its PostgreSQL log: a row per command, its events in one jsonb array, 64 partitions | The JDBC event storage engine: a row per event (domainevententry), the payload JSON in bytea |
| Unit of work | A command's events committed with one append; an aggregate's commands queued behind it committed with it (up to 32), and appends of several partitions merged into one statement | A unit of work and a Spring transaction per command, an INSERT per event; the transfer handler's command joins the processor's unit of work |
| Idempotency | Each command stored with its request id under a unique key (tenant, request id), a new id per request here | None: a command sent again is handled again |
| Aggregate cache | The state cache: strong references, a tenth of the heap in estimated bytes (about 105,000 accounts at 1 GB) | BoundedCache: strong references, 131,072 aggregates, the first put out first |
| Snapshots | The built-in snapshot subscription keeps every account's latest state, on its partition's owner, after the commit | Every 100 events of an account, on two snapshotter threads, after the commit |
| Concurrency of commands | Coroutines: one lane per aggregate in arrival order, a bound on the commands waiting in a lane and on the node's commands in flight (429 past them) | The command bus handles a command on its sender's thread, one of 200 platform threads (Tomcat's default), an aggregate locked while it is handled; past them commands queue, no bound |
| Transfer (E3) | TransferSaga, the built-in subscription of the account's state events, on the partition owners, from the log's tail | An event handler in a tracking processor of 16 segments and threads, its tokens in PostgreSQL; a reaction that fails is retried |
| Answer | The wait of the request (`Wow-Wait`): E1 `committed`, E3 the target's entry committed; 504 after 10 s | The command's result: E1 once its unit of work committed, E3 once the target's entry committed with the processor's unit of work; 504 after 10 s |
| Serialization | Jackson, events and snapshots as JSON (jsonb) | Jackson for every message and snapshot (JSON in bytea) |
| Metrics and tracing | None on the server's classpath | None: its monitors and spans are no-ops |
| HTTP | Spring Boot 4.2.0, WebFlux on Reactor Netty | Spring Boot 3.5.16, WebFlux on Reactor Netty: other Spring, Reactor and Netty versions, the one difference that stays (Axon Framework 4 runs on Spring Boot 3) |

Three JVMs were allowed by their pids (`ALLOW_JVM_PIDS`, [`environment.txt`](m5max-axon/environment.txt)): 39568 and 11109, Gradle 9.9.3 daemons (their logs under `~/.gradle/daemon/9.9.3/`), and 95950, for which `environment.txt` lists no process at the start and [`allowed-jvms.txt`](m5max-axon/allowed-jvms.txt) finds no log. Together they reached 5% of a core in four samples, at most 0.27 of a core; every line their logs wrote beside those samples is routine (health checks, registry locks), and they received no command. No other JVM ran in any measurement. None of the 83 measurements was void or disturbed ([`window.md`](m5max-axon/window.md)): the other processes averaged at most 0.38 of a core over a measurement, and the busiest other container used less than 0.01 of a core.

## How to read the numbers

- **Peak**: the throughput of a sweep's best step that failed 1% of its commands or less.
  - It is a lower bound, written `≥`, at the sweep's top step or at the load generator's limit.
  - Two lower bounds do not compare.
- **Sustainable rate**: the throughput of the sweep's highest step with a p99 of 200 ms or less and no failure.
- **Ratios**: a ratio is written as a range, from the lowest Wow value over the highest Axon value to the highest over the lowest.
- **A/A spread**: each arm's spread between its own two sessions (the most over the least, less 1). The larger of the two arms' spreads is the band. A range within it is **level**; one beyond it names the arm that is higher.
- **Same-rate and own-share runs**: each is one run per session, so both values are given. They have no A/A threshold of their own, so a difference that the two sessions of one arm also show is not claimed.
- **Correctness**: a session whose store does not hold what its runs asked of it makes its arm **not comparable** in that suite (D392 ④).
- **Causes**: a cause is stated only where the evidence shows it; elsewhere the text says so.

## The comparison (`m5max-axon-peak`, `m5max-axon-same-rate`)

Every table below is the run's [`report.md`](m5max-axon/report.md)'s, as `bench.mjs` wrote it from the parts' `suite.json`.

**Peak**: each sweep's closed-loop peak and the clients it was at, in session order; the range is Wow's over Axon's, judged against the larger arm's A/A spread.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048; 46528/s at 2048 | 7221/s at 256; 7127/s at 128 | 6.35–6.53 | 1.4% | wow higher |
| E3 | 11975/s at 512; 13395/s at 1024 | 2205/s at 32; 2202/s at 32 | 5.43–6.08 | 11.9% | wow higher |

**Same rate**: both arms at one rate, half of the lower arm's peak measured here ([`rates.json`](m5max-axon/rates.json)).

| Scenario | Metric | wow | axon |
| --- | --- | --- | --- |
| E1 | Rate | 3600/s, 3600/s | 3600/s, 3600/s |
| E1 | Throughput | 3600.0/s, 3600.0/s | 3349.3/s, 3448.1/s |
| E1 | Kept up | yes, yes | **no**, **no** |
| E1 | Failed | 0, 0 | 10030, 6076 |
| E1 | p50 | 2.16 ms, 4.06 ms | 1.30 ms, 1.29 ms |
| E1 | p99 | 98.3 ms, 100.9 ms | 966.7 ms, 827.4 ms |
| E1 | Node CPU ms/op | 0.313, 0.284 | 0.286, 0.283 |
| E1 | PostgreSQL CPU ms/op | 0.158, 0.144 | 0.150, 0.146 |
| E1 | PostgreSQL transactions/op | 1.01, 0.85 | 1.61, 1.57 |
| E1 | PostgreSQL WAL bytes/op | 1.2 KB, 1.2 KB | 675 B, 681 B |
| E1 | Node alloc/op | 85.7 KB, 82.6 KB | 78.5 KB, 83.3 KB |
| E1 | Node GC time | 0.2%, 0.2% | 1.2%, 1.3% |
| E1 | Node RSS max | -, - | -, - |
| E3 | Rate | 1100/s, 1100/s | 1100/s, 1100/s |
| E3 | Throughput | 1100.0/s, 1100.0/s | 1100.0/s, 1100.0/s |
| E3 | Kept up | yes, yes | yes, yes |
| E3 | Failed | 0, 0 | 0, 0 |
| E3 | p50 | 3.68 ms, 3.38 ms | 2.91 ms, 2.94 ms |
| E3 | p99 | 96.3 ms, 30.6 ms | 798.7 ms, 1269.8 ms |
| E3 | Node CPU ms/op | 1.068, 1.124 | 0.853, 0.838 |
| E3 | PostgreSQL CPU ms/op | 0.562, 0.593 | 0.555, 0.546 |
| E3 | PostgreSQL transactions/op | 3.99, 4.55 | 5.71, 5.55 |
| E3 | PostgreSQL WAL bytes/op | 4.2 KB, 4.4 KB | 3.3 KB, 3.3 KB |
| E3 | Node alloc/op | 232.7 KB, 241.1 KB | 287.8 KB, 287.7 KB |
| E3 | Node GC time | 0.1%, 0.2% | 1.3%, 1.3% |
| E3 | Node RSS max | -, - | -, - |

**Own share**: each arm at 50% of the sustainable rate its own sweep found in the session.

| Scenario | Metric | wow | axon |
| --- | --- | --- | --- |
| E1 | Rate | 22933/s, 23264/s | 3611/s, 3564/s |
| E1 | Throughput | 22174.0/s, 22817.8/s | 3496.9/s, 3339.8/s |
| E1 | Kept up | **no**, **no** | **no**, **no** |
| E1 | Failed | 30358, 17855 | 4553, 8949 |
| E1 | p50 | 11.33 ms, 11.46 ms | 1.28 ms, 1.40 ms |
| E1 | p99 | 164.9 ms, 146.4 ms | 897.0 ms, 917.5 ms |
| E1 | Node CPU ms/op | 0.164, 0.165 | 0.272, 0.273 |
| E1 | PostgreSQL CPU ms/op | 0.058, 0.059 | 0.156, 0.151 |
| E1 | PostgreSQL transactions/op | 0.08, 0.08 | 1.65, 1.51 |
| E1 | PostgreSQL WAL bytes/op | 1.2 KB, 1.1 KB | 697 B, 679 B |
| E1 | Node alloc/op | 65.2 KB, 66.1 KB | 83.8 KB, 84.7 KB |
| E1 | Node GC time | 1.1%, 1.1% | 0.6%, 0.7% |
| E1 | Node RSS max | -, - | -, - |
| E3 | Rate | 5988/s, 6697/s | 1102/s, 1101/s |
| E3 | Throughput | 5263.9/s, 6146.6/s | 1102.3/s, 900.4/s |
| E3 | Kept up | **no**, **no** | yes, **no** |
| E3 | Failed | 28950, 22030 | 0, 8024 |
| E3 | p50 | 23.30 ms, 22.02 ms | 2.96 ms, 1613.82 ms |
| E3 | p99 | 835.6 ms, 622.6 ms | 610.3 ms, 9175.0 ms |
| E3 | Node CPU ms/op | 0.322, 0.321 | 0.911, 0.909 |
| E3 | PostgreSQL CPU ms/op | 0.180, 0.174 | 0.586, 0.493 |
| E3 | PostgreSQL transactions/op | 0.24, 0.23 | 5.87, 3.16 |
| E3 | PostgreSQL WAL bytes/op | 4.9 KB, 3.6 KB | 3.4 KB, 2.8 KB |
| E3 | Node alloc/op | 151.4 KB, 157.9 KB | 288.9 KB, 265.1 KB |
| E3 | Node GC time | 0.5%, 0.7% | 1.5%, 0.4% |
| E3 | Node RSS max | -, - | -, - |

### Correctness, storage and startup

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1) | 100000 (100000) | 9451930 (9451359–9454411) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1) | 100000 (100000) | 1925299 (1924982–1927797) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1) | 100000 (100000) | 2105892 (2105892–2106263) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1) | 100000 (100000) | 7832102 (7832102–7833352) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow (E3) | 100000 (100000) | 100001 (100001–100001) | 2514935 (2514243–2689527) | 2514935 (2514935) | 2514935 (2514935) | 2514935 (2514935) | 0 (0) |
| 1-axon (E3) | 100000 (100000) | 100001 (100001–100001) | 569156 (569132–569190) | 569156 (569156) | 569156 (569156) | 569156 (569156) | 0 (0) |
| 2-axon (E3) | 100000 (100000) | 100001 (100001–100001) | 664515 (663767–664741) | 664515 (664515) | 664515 (664515) | 664515 (664515) | 0 (0) |
| 2-wow (E3) | 100000 (100000) | 100001 (100001–100001) | 2307422 (2307279–2476561) | 2307422 (2307422) | 2307422 (2307422) | 2307422 (2307422) | 0 (0) |

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1) | 9551933 | 9551934 | 5203.8 MB | 571 | 100000 | 40.2 MB | 421 | 1.2 MB |
| 1-axon (E1) | 2025303 | 2025303 | 894.4 MB | 463 | 0 | 0.0 MB | - | 0.1 MB |
| 2-axon (E1) | 2205896 | 2205896 | 970.1 MB | 461 | 0 | 0.0 MB | - | 0.1 MB |
| 2-wow (E1) | 7932105 | 7932106 | 4340.9 MB | 574 | 100000 | 40.7 MB | 427 | 1.5 MB |
| 1-wow (E3) | 7744806 | 10259741 | 5616.6 MB | 574 | 100000 | 39.8 MB | 417 | 1.0 MB |
| 1-axon (E3) | 2476625 | 2476625 | 1184.8 MB | 502 | 32 | 0.1 MB | 2560 | 0.5 MB |
| 2-axon (E3) | 2858061 | 2858061 | 1363.6 MB | 500 | 84 | 0.1 MB | 1853 | 0.4 MB |
| 2-wow (E3) | 7122267 | 9429689 | 5152.4 MB | 573 | 100000 | 41.6 MB | 437 | 1.1 MB |

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow (E1) | 2.0 s | 504.1 MB | 1522.0 MB |
| 1-axon (E1) | 2.2 s | 383.6 MB | 1574.1 MB |
| 2-axon (E1) | 1.1 s | 376.5 MB | 1612.3 MB |
| 2-wow (E1) | 2.2 s | 528.8 MB | 1513.0 MB |
| 1-wow (E3) | 2.0 s | 538.8 MB | 1500.4 MB |
| 1-axon (E3) | 1.1 s | 374.7 MB | 1619.6 MB |
| 2-axon (E3) | 1.1 s | 361.6 MB | 1587.9 MB |
| 2-wow (E3) | 2.0 s | 502.7 MB | 1523.6 MB |

## Both pools at 32 connections (`m5max-axon-pool-32`)

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 46260/s at 2048; 45593/s at 2048 | 14424/s at 512; 13130/s at 512 | 3.16–3.52 | 9.9% | wow-pool-32 higher |
| E3 | 12985/s at 1024; 11414/s at 512 | 3515/s at 128; 3324/s at 1024 | 3.25–3.91 | 13.8% | wow-pool-32 higher |

## Contention (`m5max-axon-contention`)

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 zipf | ≥ 31528/s at 2048 (top step); ≥ 31160/s at 2048 (top step) | 5834/s at 512; 5692/s at 256 | ≥ 5.34–5.54 | 2.5% | wow higher |
| E3 zipf | 2554/s at 4096; 2170/s at 4096 | 1696/s at 64; 1678/s at 64 | 1.28–1.52 | 17.7% | wow higher |
| E1 hot | ≥ 33733/s at 2048 (top step); ≥ 33770/s at 2048 (top step) | 2296/s at 256; 2359/s at 128 | ≥ 14.30–14.71 | 2.7% | wow higher |

## Anomalies

The run's report lists every anomaly ([`report.md`](m5max-axon/report.md#anomalies)). Among them:

- **Store checkpoint in one arm's window** in round 1 of the own-share runs: a PostgreSQL checkpoint fell inside Wow's window and not Axon's, for E1 and for E3 (`1-wow-e1-own`, `1-wow-e3-own`).
- **Store latency differs between the arms** in both E1 pairs of the same-rate runs (Wow 0.84 and 1.08 ms per WAL sync, Axon 0.61 ms). Pairs at rates of their own, the own-share runs, are left out of that check, since the store's latency moves with its load.
- **1-wow-e1-own** is marked unstable and generator-bound (30,358 operations not sent at the generator's in-flight cap), and its round is left out of that comparison.
- The host during each measurement: every one of the 83 measurements is judged ok by its window ([`window.md`](m5max-axon/window.md)).

## Limits

- One machine, two sessions per arm and part; the A/A spread rests on those two.
- No CPU sets: the load generator, the node and PostgreSQL share the 18 cores, so a ratio here includes how each server uses a machine whose other work is the load generator's.
- One node each; no multi-node, MongoDB, reads, rejections or long histories.
- Axon at its documented production settings with the default pool; a tuned Axon (`DisruptorCommandBus`, batching, thread counts, D392 ⑨) is not measured here.
- Wow's default configuration, publishing to Kafka, is not measured here (D392 ⑥).
- The window's rules came from the snapshot (`lib.sh`, `summarize.py`); each measurement is judged over its whole window, not step by step.

## Reproduce

From a clean checkout of `main` at or after `736073eaeb` (the store preflight per store), on this machine, with JDK 25 installed, the builds of `bench.sh build` and the Axon server's (`./gradlew -p test/benchmarks/axon-server test installDist`), and no other JVM running:

```bash
test/benchmarks/results/reports/m5max-axon/scripts/run-all.sh
```

An idle JVM that cannot be stopped is allowed by its pid, `ALLOW_JVM_PIDS="<pid>..."`. The script waits until the machine is quiet, runs [`run.mjs`](m5max-axon/scripts/run.mjs) (which adds this machine's suites to `bench.mjs` and runs them part by part), and judges each measurement by the host's samples (`window.py`). The raw output goes to `test/benchmarks/results/e2e/m5max-axon/` (ignored by git). `node run.mjs report <that directory>` writes `report.md` again.

| Path | What |
| --- | --- |
| [`report.md`](m5max-axon/report.md) | The combined report `bench.mjs` renders: anomalies, every part's views, correctness, storage and startup |
| [`window.md`](m5max-axon/window.md) | Each measurement's window: the other processes, the containers, the allowed JVMs, the verdict |
| [`rates.json`](m5max-axon/rates.json) | The same rate and the peaks it came from |
| `m5max-axon-<suite>-<part>/` | A part's `suite.json` and `summary.md`, and a directory per run (`result.json` or `saturation.json`, `settle.json`; the sessions' `prime.json`, `startup.json`, `inspect.json`) |
| `environment.txt`, `host.txt`, `host-load.tsv`, `allowed-jvms.txt` | The machine, the host before and after, the samples, the allowed JVMs' records |
| [`scripts/`](m5max-axon/scripts/) | `run-all.sh`, `run.mjs`, `window.py`; the host helpers are the snapshot's ([`lib.sh`](m5max-snapshot/scripts/lib.sh), [`summarize.py`](m5max-snapshot/scripts/summarize.py)) |
