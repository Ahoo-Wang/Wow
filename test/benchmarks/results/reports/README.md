# Benchmark reports

Every report names the commit, command, environment and raw results that reproduce it. How the benchmark is run and read is in [the benchmark README](../../README.md).

Before GA the tree keeps the latest report of each kind on the active environment (**GCP C3 multi-VM**, Intel Xeon Platinum 8481C, dedicated VMs over single-zone VPC), and no older one (D391). GitHub Actions (`test/benchmarks/noise.json` and `noise-history.json`) is the Track A CI regression guard (a head's paired ratios against a baseline); no documentation page cites it for absolute product numbers. Each committed report has a fixed name without a version — `gcp-snapshot`, `gcp-capacity`, `gcp-axon`, `gcp-recovery`, `gcp-idle`, `gcp-ha` — a `.md` and a directory of the same name; single-mechanism threshold checks may also be committed as `actions-<mechanism>` (currently `actions-dataset-access-inlined`) and quoted only as paired ratios on design pages. A new report replaces the one before it in the same pull request, by updating the same files; raw node logs are not committed.

## Current (GCP C3 Multi-VM, clean mode, JDK `25.0.5.1+2`; `gcp-snapshot` & `gcp-axon` 100% on single commit `826f205a09`, `gcp-capacity` / `gcp-recovery` / `gcp-idle` / `gcp-ha` on `fdbd9dd709`)

| Kind | Report | Summary |
| --- | --- | --- |
| Saturation & Scaling | [gcp-snapshot](gcp-snapshot.md) | 100% on single commit `826f205a09` (PR #9644 Wave 5): 1-node & 3-node multi-VM standard sweeps on `c3-standard-8-lssd` PostgreSQL 17 (`pool=10` 1N `28.8k/s` E1 / `8.7k/s` E3, 3N `57.9k/s` E1 / `17.3k/s` E3; `pool=32` 1N `47.9k/s` E1 / `16.7k/s` E3, 3N `57.8k/s` E1 / `17.7k/s` E3) & MongoDB 8.0.38 (`rseq=1` 1N `26.0k/s` E1 / `7.9k/s` E3, 3N `30.8k/s` E1 / `8.3k/s` E3), `T2-Scale` 1→2→3 horizontal scaling on `c3-standard-22-lssd` 4×NVMe RAID-0 (exact `64` / `32/32` / `22/21/21` leases: 1N PG+Kafka `50.3k/s` E1 [`p99 24.7 ms`] / `17.5k/s` E3; 2N PA `93.9k/s` E1 [`1.87×`] / `21.4k/s` E3 [`1.23×`]; blind round-robin 3N `81.1k/s` 0-err E1 [`1.61×`] / `21.4k/s` 0-err E3 [`1.23×`, `23.9k/s` `<=1%` peak]; partition-aware 3N `132.1k/s` 0-err E1 [`2.63×`, `p99 77.8 ms`] / `31.6k/s` 0-err E3 [`1.81×`, `p99 163.8 ms`, 0 err thru `c=4,096`] & open-loop `15k/s` & `25k/s` 0-err / `50k/s` (`0.22%` 429) / `70k/s` (`0.54%` 429) with 0 `stateRebuilt` and 0 `overflow`), **`4N/6N/8N` single-PG scale-out ceiling on `c3-standard-44-lssd` 8×NVMe RAID-0** (`4N→6N→8N` E1 `165.1k → 223.4k → 225.2k/s` 0-err / `225.4k/s` `<=1%` peak [`4.48×` vs 1N, `p99 72.7 ms`, 8N app 36% idle at the single-PG WAL sync wall], E3 `39.1k → 55.2k → 66.3k/s` 0-err [`3.79×` vs 1N, `~199k` committed event streams/s / `~265k` domain events/s; `59.5k/s` sustainable], and 8N open-loop `98.8k/s` / `148.0k/s` at `100k` / `150k` targets), plus historical `fdbd9dd709` native Linux `rseq=0` vs `rseq=1` (`-45.6%`) and Phase 1 A/A calibration (`1.67%–5.00%` p50 noise). |
| Capacity, Storage & Ecosystem | [gcp-capacity](gcp-capacity.md) | Open-loop unit costs (`cost` ×2, all 5 scenarios PG & Mongo, 0 failed / 0 dropped rows), open-loop bisection sustainable rates (E1/E2/E3/E4-state), light E3 (50–500/s), cold 1M accounts (`--wow.state-cache.capacity=100000`), PG & Mongo storage footprints, Hyperdisk Balanced (10k IOPS) vs Local NVMe calibration (`wal_sync` `0.645 vs 0.156 ms`), 3-node E5 steady vs SIGTERM handover (light & production rates), and Phase 3C ecosystem suites (Subscriptions `+10.6 µs/op/proj`, Elasticsearch 9.2.6 Sink 0 lag to `8k/s`, ClickHouse 25.3 Sink `41.2 B/row` `9.41×` ZSTD+Delta & `access-dataset-ch` ABBA). |
| Axon Comparison | [gcp-axon](gcp-axon.md) | Strict W A A W Wow 10.x (`--no-bus`, Wave 5 `826f205a09`) vs Axon Framework 4.13.2 on dedicated `T4` VMs (PG 17, `pool=10` & `pool=32`, uniform / Zipf / hot, `same-rate` & `own-share`, `inspect.sql` 8/8 conserved, `0` failures across all 16 open-loop runs, startup & storage footprint). Peaks: `pool=10` Wow `2.11–2.27×` E1, `2.38–2.40×` E3, `≥ 6.17–6.50×` E1 hot, `≥ 1.05–1.08×` E3 Zipf (sustainable level `0.88–0.98×`); `pool=32` Wow `2.28–2.53×` E1 (`52.3–56.4k/s`) and `3.13–3.21×` E3 (`17.4–17.5k/s`). |
| Recovery & Handover | [gcp-recovery](gcp-recovery.md) | 3-node MongoDB `lost-leases` (20.1 s store pause × 3: all 64/64 leases re-acquired in `1.20–1.44 s`, live serving resumed in `1.81–2.07 s`) and 3-node PostgreSQL & MongoDB planned `SIGTERM` handover (`0, 0` timed-out saga waits at light rates; `99.997–100%` ok at production rates). |
| Idle Overhead | [gcp-idle](gcp-idle.md) | 1-node & 3-node idle store overhead on PostgreSQL (`+0.11%` / `+0.43%` CPU, `15.48` / `46.17 stmt/s`) and MongoDB (`+0.18%` / `+1.18%` CPU, `8.66` / `25.84 query/s`), exact `2.98×` linear scaling. |
| Distributed HA | [gcp-ha](gcp-ha.md) | Decoupled single-zone distributed HA on 3 Wow nodes (`us-central1-a`, ~0.22 ms VPC RTT): 3-broker KRaft Kafka `RF=3, min.ISR=2` (zero command-path regression, E1 `23.7k/s`, E1@10k `p50 3.05 ms`), 3-member data-bearing MongoDB 8 RS `w:majority` (peak parity `23.3k/s` E1 / `6.5k/s` E3, `wtime ~1.0 ms`), and PostgreSQL 17 Primary + Sync Standby (`sync_state=sync`, E1 peak parity `22.7k/s`, E1@10k `p50 +1.03 ms`, standby replay CPU `23.1–24.5%` with 0-byte WAL lag). |

## Mechanism threshold checks (Track A paired ABBA on GitHub Actions)

Paired ratios measured on one Actions runner to verify a mechanism's design-page threshold (not quoted as absolute product numbers on user documentation pages):

| Mechanism | Report | Summary |
| --- | --- | --- |
| Inlined `__access_*` view columns (#10382) | [actions-dataset-access-inlined](actions-dataset-access-inlined.md) | `access-dataset-ch-inlined@100k` ABBA on `AMD EPYC 9B14` (8 cores, JDK 25, commit `93fde38bc4`, 0 errors, A/A `0.1%–0.9%`): `account_rows_inlined` vs `account_rows_joined` (`semi-join`) medians **0.77×** list (`50.3` vs `65.5 ms`), **0.59×** count (`27.0` vs `45.5 ms`), **0.78×** aggregate (`44.0` vs `56.5 ms`) — all clear the `≤ 0.85×` threshold. |

## Headline figures

The documentation's [Performance](../../../../documentation/docs/en/guide/performance.md) and [Capacity Planning](../../../../documentation/docs/en/operate/performance.md) pages quote the reports' figures from `<report>/headline.json` (schema `wow-headline/1`), which [`bench-headline.mjs`](../../../../.github/scripts/bench-headline.mjs) writes from each report's own data, so that no figure reaches a page by hand:

- **The snapshot & scaling report (`gcp-snapshot`):** its `summary.json` (1-node and 3-node sweeps, `T2-Scale` 1N–3N horizontal scaling, and `4N/6N/8N` single-PG scale-out ceiling).
- **The Axon comparison (`gcp-axon`):** each suite's `suite.json`, through `bench.mjs`'s own views: the Wow-over-Axon ranges with their A/A spread and verdict, and each session's storage and startup.
- **The capacity report (`gcp-capacity`):** each item's `suite.json`, `window.md` verdicts, and compact store counter deltas (`light`, `cold`, `sustainable`, `cost`/`cost-2`, `e5`/`e5-2`, `hyperdisk`).
- **The recovery report (`gcp-recovery`):** its `summary.json` (3-node `lost-leases` and planned `handover` rounds).
- **The idle report (`gcp-idle`):** each session's `idle.json` (`wow-idle/1`), generated by `bench-idle.mjs`.
- **The distributed HA report (`gcp-ha`):** its `summary.json` (decoupled Kafka RF=3 bus replication, 3-member MongoDB RS `w:majority`, and PostgreSQL 17 Primary + Synchronous Standby comparisons).

Each figure carries its build (`commit`), CPU model (`cpu`), JDK (`jdk`), and the file it comes from (`source`), along with multi-VM topology metadata. None is computed across two reports, so none across two builds.

A page quotes them two ways, and any page of the documentation may:

- **A named block**, a table between `<!-- performance:begin <name> -->` and `<!-- performance:end -->`. `BLOCKS` in `docs-performance.mjs` names every block (`snapshots`, `gcp`, `gcp-scaling`, `gcp-scaleout`, `gcp-ha`, `capacity-*`, `recovery-*`).
- **An inline span**, one figure's number in the prose: `<!-- perf:<report>/<figure id>:<field> --><!-- /perf -->`, the field a dotted path for a nested one (`sustainable.value`). A rate prints as `16,242.2/s`, a time (`…Ms`) as `139.3 ms`, and a peak that is a lower bound with `≥`. A span whose report, figure or number the headlines do not hold fails the check.

`pnpm docs:reference` writes the headlines, the pages' blocks and their spans together. The documentation checks fail while either is not what the data gives ([`docs-performance.mjs`](../../../../.github/scripts/docs-performance.mjs)). A report that replaces another changes its data, and its headline and the pages with it, in the same pull request.

## Reading a comparison

A paired Track A CI run calls a latency ratio beyond noise when its 95% interval clears the suite's A/A threshold (`test/benchmarks/noise.json`, written from `noise-history.json`; the [benchmark guide](../../README.md) gives the rule). One L3 run on shared 4-vCPU runners can flag only a large latency change (median ~83% at p50, ~51% at p99). Dedicated GCP C3 multi-VM A/A calibration (`gcp-snapshot.md`) reduces p50 noise to `1.67%–5.00%` on 4 of 5 suites and node CPU/op noise to `1.19%–3.30%`.

## History

Earlier single-host Apple M5 Max reports (`m5max-*`, including historical Nov 2026 before/after recovery fix pairs) and earlier Actions reports left the tree per D391 and remain in git history at commit [`fdbd9dd709`](https://github.com/Ahoo-Wang/Wow/tree/fdbd9dd7095b1ccfa039299a4694c80e8960a296/test/benchmarks/results/reports) and [`1357642891`](https://github.com/Ahoo-Wang/Wow/tree/1357642891a5a458bdb8fc7adc364af7bcb8ee21/test/benchmarks/results/reports).
