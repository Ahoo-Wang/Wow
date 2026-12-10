# Sizing measurements on Apple M5 Max

The figures the performance pages size a deployment with, measured on the local Apple M5 Max (#8744): E3 at light fixed rates, a cold cache, sustainable rates found by bisection in open loop, each scenario's CPU per command and store counters at stated rates, read twice, and three nodes with one stopped under steady load, read twice.

- **Items**, each a run of [`run-all.sh`](m5max-capacity/scripts/run-all.sh) through [`run.mjs`](m5max-capacity/scripts/run.mjs), in this order:
  - `light`: `cliff-e3-pg` and `cliff-e3-mongo` of [`bench.mjs`](../../../../.github/scripts/bench.mjs), unchanged: E3 in open loop at 50, 100, 200, 300, 400 and 500/s, 10 s of warm-up and 60 s measured a step;
  - `cold`: `cold-pg` and `cold-mongo`, unchanged: a million accounts with uniform keys, E1 at 200/s and E4's point read at 500/s;
  - `sustainable`: local `capacity` suites, the highest open-loop rate with at most 1% errors and p99 within 200 ms, by bisection (six probes of 30 s after 30 s of warm-up): E4's point read on both stores, E2 on MongoDB, and E2 on PostgreSQL as a trial;
  - `cost` and `cost-2`: local `fixed` suites, the same runs twice: E1, E3, E1 with a large payload, the mix and, on MongoDB, E2, each at two stated rates, 30 s of warm-up and 40 s measured; E2 on PostgreSQL as a trial. Each rate and why it was chosen is written beside its definition in `run.mjs`: 10% and 30% of the snapshot's single-node sustainable rate for that store and scenario, half of E1's for E2 and the large payload, E1's for the mix.
  - `e5` and `e5-2`: `e5-pg` and `e5-mongo` of `bench.mjs`, unchanged, run twice: three nodes on this host, requests round-robin, E1 at 150/s and E3 at 50/s, 15 s of warm-up and 90 s measured, once steady and once with node 2 stopped (SIGTERM) 25 s into the measured phase and restarted 20 s later from its own command line; `e5-trial` is `e5-pg` once, the run that showed the hand-over works on this host before the readings. The runner reads the host's processes for the hand-over through `ps`, `pgrep` and `lsof` (`MACOS_PROCESSES` in `run.mjs`), since `bench.mjs`'s own reader uses `/proc`.
- **When and what**: on 2026-12-10, the first four items from 03:53 to 06:01 and `cost-2` from 06:53 to 07:33 (PST), in the **clean** measurement mode, under the batch lock; the servers and the load generator built at `ae85af0c93`, which each item's `environment.txt` records with no changed paths. `ae85af0c93` is main's `919832b0f8` with this report's runner scripts added, so its server and load generator sources are `919832b0f8`'s. The first four items ran the runner at `ae85af0c93`; `cost-2` ran it at `b17c55fb31`, which adds [`bench-guard.sh`](m5max-capacity/scripts/bench-guard.sh): it calls `bench.sh` only while the installs are the tree's build, so that a rebuild inside the batch stops the item. That commit changes only this report's directory, which the build stamp leaves out, so `cost-2` measured the same installs.
- **The `e5` items**: on 2026-12-10 from 14:24 to 15:26 (PST), in the clean mode, under the batch lock, through `bench-guard.sh`; the servers, the load generator and the runner built at `87533e27d1`, which each item's `environment.txt` records with no changed paths: main's `15fcad98ed` with the runner's process reader added, whose server and load generator sources are `919832b0f8`'s, as for the other items.
- **Runtime**: Temurin 25.0.5+8 for the servers and the load generator.
- **Raw results**: in [`m5max-capacity/`](m5max-capacity/), one directory an item, each with its suites' `suite.json` and runs, its `report.md` as `bench.mjs` renders it, its `environment.txt`, and the host around each measurement (`window.md`).

## Setup

| | |
| --- | --- |
| Builds measured | `ae85af0c933308d11b9368647b19c5a91c3e6014`: servers, load generator and harness (`environment.txt`, `changed paths: 0`) |
| Machine | Apple M5 Max (`Mac17,14`), 18 cores (6 Super + 12 Performance), 64 GB, macOS 27.2.1 (26B131); OrbStack 2.2.5, Docker engine 29.8.2 with 16 CPUs and 48,159 MiB |
| CPU layout | None: macOS has no `taskset`. The load generator, the node, the stores and Kafka see every core |
| Nodes | One, the server's defaults, its state stream published to Kafka |

## How to read the numbers

- **CPU per command**: the node's CPU over the measured window (its process), the store's and Kafka's (their containers' cgroups at the window's edges), each divided by the commands answered. The three share one host, so each includes what sharing the cores costs it.
- **Store counters per command**: the store's own counters over the window divided by the commands answered: PostgreSQL's `xact_commit` and `wal_bytes`, MongoDB's `transactions_committed` (MongoDB counts no journal bytes).
- **A measurement is quoted** only when its window is ok and it lost no command but to the load generator's in-flight cap, at most 0.1% of those it scheduled; a command the node's admission refused leaves its reading out. A cost row gives the range of its quoted readings and how many there are; the readings left out are named with why.
- **Sustainable rates by bisection** are of open loop, at fixed offered rates; the snapshot's are of closed-loop sweeps. The two do not compare.

## Results

The tables the performance pages print, as `docs-capacity.mjs` writes them from this report's [`headline.json`](m5max-capacity/headline.json).

### Unit costs per command

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `ae85af0c93`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
CPU in milliseconds per command over the measured window; commits and WAL bytes per command from the store's own counters (PostgreSQL `xact_commit` and `wal_bytes`, MongoDB `transactions_committed`; MongoDB counts no journal bytes). A row with two readings gives their range. No latency is quoted from these runs: p99 at a stated rate moved between two readings of one build.

| Store | Scenario | Rate | Readings | Node | Database | Kafka | All three | Commits | WAL bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 4,020/s | 2 | 0.483–0.503 | 0.182–0.185 | 0.084–0.085 | 0.749–0.773 | 1.17–1.22 | 1,266–1,281 |
| PostgreSQL | E1 write | 12,070/s | 2 | 0.245–0.265 | 0.066–0.074 | 0.031–0.032 | 0.342–0.371 | 0.17–0.2 | 1,185–1,190 |
| PostgreSQL | E3 saga step | 890/s | 2 | 1.443–1.519 | 0.52–0.614 | 0.312–0.343 | 2.275–2.476 | 3.56–4.49 | 4,363–4,468 |
| PostgreSQL | E3 saga step | 2,680/s | 2 | 0.797–0.966 | 0.26–0.334 | 0.127–0.133 | 1.184–1.433 | 1.02–1.55 | 4,207–4,259 |
| PostgreSQL | E1, large payload | 2,010/s | 1 | 0.582 | 0.309 | 0.159 | 1.05 | 1.45 | 13,654 |
| PostgreSQL | Mixed | 4,020/s | 1 | 0.346 | 0.147 | 0.081 | 0.574 | 1.4 | 614 |
| MongoDB | E1 write | 2,770/s | 2 | 0.421–0.428 | 0.25–0.26 | 0.105–0.107 | 0.783–0.787 | 2.03–2.09 | - |
| MongoDB | E1 write | 8,320/s | 2 | 0.25–0.256 | 0.153–0.162 | 0.04–0.041 | 0.443–0.459 | 1.36–1.38 | - |
| MongoDB | E2 write, then read | 1,390/s | 2 | 0.735–0.867 | 0.439–0.507 | 0.192–0.204 | 1.446–1.499 | 2.97–3.2 | - |
| MongoDB | E2 write, then read | 4,160/s | 2 | 0.559–0.569 | 0.354–0.355 | 0.083 | 0.996–1.006 | 1.68–1.69 | - |
| MongoDB | E3 saga step | 650/s | 2 | 1.477–1.67 | 0.824–0.842 | 0.395–0.399 | 2.695–2.911 | 6.92–7.6 | - |
| MongoDB | E3 saga step | 1,950/s | 2 | 0.761–0.798 | 0.436–0.47 | 0.144–0.146 | 1.377–1.378 | 4.47–4.51 | - |
| MongoDB | E1, large payload | 1,390/s | 2 | 0.719–0.834 | 0.41–0.414 | 0.199–0.203 | 1.337–1.443 | 2.76–2.77 | - |
| MongoDB | E1, large payload | 4,160/s | 2 | 0.387–0.403 | 0.253–0.26 | 0.089 | 0.729–0.752 | 1.58–1.62 | - |
| MongoDB | Mixed | 2,770/s | 2 | 0.334–0.349 | 0.239–0.25 | 0.101–0.102 | 0.675–0.702 | 1.47–1.54 | - |
| MongoDB | Mixed | 8,320/s | 2 | 0.25–0.265 | 0.16–0.172 | 0.043 | 0.452–0.481 | 0.8–0.83 | - |

Commands the load generator did not send (its in-flight cap full), in a quoted reading: PostgreSQL E1 write 12,070/s (183 of 482,800); MongoDB E1 write 8,320/s (155 of 332,800).

Readings left out (a row without a quoted reading is not in the table): PostgreSQL E1, large payload 2,010/s, first: its window was void; PostgreSQL E1, large payload 6,040/s, first: the load generator did not send 2,393 of 241,600, more than 0.1%, second: the load generator did not send 1,357 of 241,600, more than 0.1%; PostgreSQL Mixed 4,020/s, second: the node refused 6 commands (its admission); PostgreSQL Mixed 12,070/s, first: its window was void, second: the node refused 68 commands (its admission).

### Sustainable rates in open loop

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `ae85af0c93`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
Open loop, by bisection: the highest offered rate with at most 1% errors and p99 within 200 ms. Not comparable with the closed-loop table of E1 and E3.

| Store | Scenario | Sustainable rate | p50 | p99 | CPU per command |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E4 point read | 24,600.1/s | 6.97 ms | 50.94 ms | 0.21 ms |
| MongoDB | E2 write, then read | 9,354.7/s | 19.45 ms | 89.6 ms | 0.749 ms |
| MongoDB | E4 point read | 35,167.7/s | 34.56 ms | 117.25 ms | 0.236 ms |

### A cold cache

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `ae85af0c93`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
1,000,000 accounts with uniform keys, so the caches miss; open loop at fixed rates.

| Store | Operation | Rate | p50 | p99 | CPU per command |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 200/s | 3.68 ms | 6.97 ms | 4.381 ms |
| PostgreSQL | E4 point read | 500/s | 0.92 ms | 1.55 ms | 0.888 ms |
| MongoDB | E1 write | 200/s | 3.73 ms | 7.78 ms | 4.667 ms |
| MongoDB | E4 point read | 500/s | 1.05 ms | 1.89 ms | 1.228 ms |

### At light load

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `ae85af0c93`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
E3 saga steps in open loop at fixed light rates, 60 s each.

| Store | Rate | p50 | p99 |
| --- | ---: | ---: | ---: |
| PostgreSQL | 50/s | 8.89 ms | 16.06 ms |
| PostgreSQL | 100/s | 5.76 ms | 11.58 ms |
| PostgreSQL | 200/s | 3.5 ms | 17.66 ms |
| PostgreSQL | 300/s | 2.42 ms | 16.06 ms |
| PostgreSQL | 400/s | 2.14 ms | 101.89 ms |
| PostgreSQL | 500/s | 1.95 ms | 34.81 ms |
| MongoDB | 50/s | 10.24 ms | 18.05 ms |
| MongoDB | 100/s | 6.21 ms | 11.78 ms |
| MongoDB | 200/s | 4.99 ms | 95.23 ms |
| MongoDB | 300/s | 4.29 ms | 19.84 ms |
| MongoDB | 400/s | 4.83 ms | 18.69 ms |
| MongoDB | 500/s | 5.34 ms | 20.22 ms |

### Three nodes, and a node stopped

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `87533e27d1`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
Three nodes on this one host, requests round-robin, 90 s measured a run; in the hand-over run node 2 is stopped (SIGTERM) 25 s into the measured phase, its partitions taken over by the other two, and restarted 20 s later. A row with two readings gives their range. The three nodes, the stores and the load generator share the cores: the figures say what a hand-over costs here, not what a cluster on separate machines gains.

| Store | Scenario | Rate | Run | Readings | p50 | p99 | Worst second's p99 | Seconds below half the rate | Failed |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 150/s | steady | 2 | 4.42–4.45 ms | 7.42–7.52 ms | 40.7–40.96 ms | 0 | 0 |
| PostgreSQL | E1 write | 150/s | node 2 stopped and restarted | 2 | 5.05–5.09 ms | 9.28–9.34 ms | 147.46–148.48 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 50/s | steady | 2 | 11.65–11.9 ms | 20.35–20.61 ms | 53.63–56.36 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 50/s | node 2 stopped and restarted | 2 | 11.97–12.1 ms | 21.25–21.5 ms | 819.06–909.16 ms | 0 | 0 |
| MongoDB | E1 write | 150/s | steady | 2 | 5.6–5.66 ms | 11.33–12.48 ms | 29.95–44.03 ms | 0 | 0 |
| MongoDB | E1 write | 150/s | node 2 stopped and restarted | 2 | 4.86–5.73 ms | 12.35–12.73 ms | 93.69–144.38 ms | 0 | 0 |
| MongoDB | E3 saga step | 50/s | steady | 2 | 11.84–14.14 ms | 20.48–24.83 ms | 44.53–44.96 ms | 0 | 0 |
| MongoDB | E3 saga step | 50/s | node 2 stopped and restarted | 2 | 12.03–14.21 ms | 24.7–28.03 ms | 719.09–781.98 ms | 0 | 0 |

## The window

Each item's `window.md` judges every measurement by the host's samples over it (the Axon comparison's `window.py`, with the snapshot's rules):

| Item | Measurements | Void or disturbed |
| --- | ---: | --- |
| `light` | 12 | none |
| `cold` | 4 | none |
| `sustainable` | 24 | none |
| `cost` | 20 | 2: `m5max-capacity-cost-pg/d5-head-e1-large-2010` and `m5max-capacity-cost-mixed-pg/d2-head-mixed-12070`, each "other JVMs ran" (pids 69792 and 80603, each in one sample; their command lines were not recorded) |
| `cost-2` | 20 | none |
| `e5-trial` | 4 | none |
| `e5` | 8 | none |
| `e5-2` | 8 | none |

- **Allowed JVMs**, by pid in each item's `environment.txt`: 21695, a Gradle 9.9.3 daemon (its log under `~/.gradle/daemon/9.9.3/`), in every item; 88551, another Gradle 9.9.3 daemon, in `cost-2`; and 21861 (the first four items) and 18683 (`cost-2`), for which `environment.txt` lists no process at the start and `allowed-jvms.txt` finds no log. Together they used at most 0.51 of a core in any measurement's highest sample. In the `e5` items: 71652, a Gradle 9.9.3 daemon, in all three; 71798 (`e5-trial`) and 81409 (`e5`, `e5-2`), for which `allowed-jvms.txt` finds no log; together at most 0.02 of a core. The other processes averaged at most 0.28 of a core over an `e5` measurement.
- **The rest of the host**: the other processes averaged at most 0.79 of a core over a measurement, and no other container used 0.01 of a core.
- **A first attempt at `cost-2`** (`1e4b82a7fc` on the results branch) was void in 19 of its 20 windows: the measuring checkout changed during it, so `bench.sh` rebuilt the installs before each run, and the Gradle daemon of those builds (88551) ran beside the measurements. It was run again from a clean checkout with `bench-guard.sh`; this directory holds that run.

## Limits

- One machine; each cost row and each three-node row read twice, every other figure once.
- No CPU sets: the load generator, the node, the stores and Kafka share the 18 cores.
- **A hand-over on one host**: the three nodes, the stores and the load generator share the 18 cores, so a stopped node's CPU goes to the two that remain and to the stores at once, and a restarted node competes with the load it rejoins. The runs say how long a hand-over takes here, what latency the commands see during it and that none fails at these rates; they do not say how a cluster of separate machines behaves, nor what it gains over one node. The rates are light (150/s and 50/s): the hand-over is measured, not the cluster's capacity.
- Which partitions moved is not recorded: the nodes' signals count the tail reads each node started in the measured phase (the stopped node's partitions taken over, then taken back by the restarted node), and the logs carry no partition ids.
- The trials (E2 on PostgreSQL) are in the raw output and are quoted nowhere.

## Reproduce

From a clean checkout at `ae85af0c93` on this machine, with the server and the load generator built (`./gradlew :benchmark-server:installDist :benchmark-load:installDist`), JDK 25, and no other JVM running, one item at a time:

```bash
test/benchmarks/results/reports/m5max-capacity/scripts/run-all.sh light
```

An idle JVM that cannot be stopped is allowed by its pid, `ALLOW_JVM_PIDS="<pid>..."`. The raw output goes to `test/benchmarks/results/e2e/m5max-capacity/<item>/` (ignored by git).
