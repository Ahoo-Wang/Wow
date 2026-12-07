# Wow 10 on GitHub Actions at 10.0.0-rc.1: L3 and L4

The L3 and L4 runs at `10.0.0-rc.1` (`385f3accbf`), on GitHub Actions on 2026-12-07. This report quotes `385f3accbf`'s
own figures:

- the unit costs of each L3 suite, at a rate calibrated from `385f3accbf`'s own saturation;
- the rate each scenario sustains with p99 within 200 ms (L4);
- E3 in fixed steps up to 500/s (L4);
- a three-node cluster, steady and with a node's hand-over (L4);
- a cold cache over a million accounts (L4).

L3 also ran `v10.0.0-beta.26` (`387b4633e6`) as its base arm, alternating with `385f3accbf` on each runner (0 of 40
latency ratios beyond noise; all 10 calibrated 100k suites within noise on p50 and p99). Those pairs and their ratios
stay in the run's artifact and are not quoted in the tables below. Every figure below is `385f3accbf`'s, on JDK
25.0.5.1+2, with PostgreSQL 17-alpine, MongoDB 8.0.38 and Kafka 7.4.0, and names its runner's CPU. Each suite ran on a
runner of its own, and the CPU model changes between them, so no two rows are compared.

## Summary

- **Three nodes, steady and hand-over (E5):** every run carried the full rate on both stores with **0 failures** —
  including both E3 hand-over runs (4,500 commands each), after `#6412` landed.
  - PostgreSQL (EPYC 9V74): E1 steady p99 156.7 ms, E1 hand-over p99 489.5 ms (worst second 2.1 s), E3 steady p99
    311.3 ms, E3 hand-over p99 745.5 ms (worst second 1.8 s), 0 failed across all four.
  - MongoDB (Xeon 8573C): E1 steady p99 21.1 ms, E1 hand-over p99 1,040.4 ms (worst second 3.6 s), E3 steady p99
    35.8 ms, E3 hand-over p99 720.9 ms (worst second 2.8 s), 0 failed across all four.
- **No cliff up to 500/s.** E3 kept up at every step from 50/s to 500/s on both stores (EPYC 9V45 for PostgreSQL, EPYC
  7763 for MongoDB), with 0 failures, 0 commands refused, and 0 tail fallbacks to the store. PostgreSQL stayed under
  200 ms p99 through 500/s (p99 150.5 ms); MongoDB stayed under 200 ms p99 through 300/s (p99 107.0 ms).
- **Cold cache, a million accounts:**
  - On PostgreSQL (EPYC 9V74), E1 at 200/s has p99 6.2 ms and E4 point reads at 500/s 3.2 ms, 0 failed.
  - On MongoDB (Xeon 6975P-C), E1 at 200/s has p50 3.2 ms and p99 25.3 ms, and E4 point reads at 500/s 4.6 ms, 0
    failed.
- **Sustainable rates (≤ 1% errors, p99 ≤ 200 ms), one node on a 4-core runner, 100k accounts:**
  - PostgreSQL, on an EPYC 9V74: E1 1,701/s (closed-loop saturation 3,401/s), E3 114/s (saturation 1,818/s).
  - MongoDB, on an EPYC 9V74: E1 304/s (saturation 3,241/s), E2 115/s (saturation ≥ 1,835/s), E3 103/s (saturation
    1,103/s).
  - Both capacity suites landed on EPYC 9V74 runners where individual 30 s bisection probes saw p99 spikes above 200 ms
    at under half CPU utilization (for example, PostgreSQL E3 at 227/s hit p99 274.4 ms while 455/s was 215.0 ms, and
    the same commit's `cliff-e3-pg` on EPYC 9V45 held 500/s at p99 150.5 ms; MongoDB E3 at 138/s hit p99 446.5 ms while
    `cliff-e3-mongo` on EPYC 7763 held 300/s at p99 107.0 ms). Each bisection is one run with no retry; see "L4:
    sustainable rates" below.
- **L3 at 100k accounts:** every non-mixed suite had 0 failures across all three rounds. In mixed load, the only
  failures were list reads refused by the query bulkhead (`429 wow.query.busy`): 72 of 145,248 on MongoDB and 37 of
  131,064 on PostgreSQL.
- **L3 at 1k accounts (unprimed):** `e1-mongo-uniform`, `e1-pg-uniform`, `e2-mongo`, `e3-mongo`, `e3-pg`, `mixed-pg`,
  `large-mongo` and `large-pg` all completed with 0 failures. On `e1-mongo-zipf` (3,560 of 90,216) and `mixed-mongo`
  (4,255 of 166,521), cold-start calibration on an unprimed node still produced `429`/`504`/generator-overload in both
  arms. The earlier beta.6 120 s warm-up A/A follow-up (`44198387310`) is retained in `followups/44198387310/` as the
  controlled measurement of a cold node's first half minute.

## Setup

| | |
| --- | --- |
| Runs | L3 [47898189756](https://github.com/Ahoo-Wang/Wow/actions/runs/47898189756) (`tier=L3`) and L4 [47898291909](https://github.com/Ahoo-Wang/Wow/actions/runs/47898291909) (`tier=L4`), dispatched from `main`. Retained cold-start follow-up from beta.6 (`e3a4e937aa`): [44198387310](https://github.com/Ahoo-Wang/Wow/actions/runs/44198387310) (`suites=e1-mongo-uniform,e3-mongo dataset=1k aa=true warm_up=120`) |
| Build | `10.0.0-rc.1`, `385f3accbf51ef253547ae51a687a1b44f2e87f0`, in both runs |
| L3 base arm | `v10.0.0-beta.26`, `387b4633e6`. Not quoted here |
| Harness | Built from `385f3accbf` for both arms |
| Stores | PostgreSQL 17-alpine, MongoDB 8.0.38, Kafka 7.4.0 ([`compose.yml`](../../harness/compose.yml)) |
| Runners | GitHub-hosted, 4 cores and 15–16 GB each, JDK 25.0.5.1+2 (Temurin) on every job. L3: AMD EPYC 9V74 (5 suites), 7763 (5), 9V45 (4), Intel Xeon Platinum 8573C (2), 8370C (2), Xeon 6975P-C (2). L4: AMD EPYC 9V74 (4), 9V45 (1), 7763 (1), Intel Xeon 6975P-C (1), Xeon Platinum 8573C (1). Each row below names its own |
| Topology | One node unless named. The server, the load generator, the store and Kafka share the runner. Heap 1 GB, G1 |
| Data | L3 at 1k accounts (every cache holds them) and 100k (primed). L4 at 100k (primed), cold at 1,000,000 (not primed) |
| Method | Warm-up 30 s and measurement 40 s (E5: 90 s). L3: each arm's closed-loop saturation, then three rounds per arm at a share of it, alternating with the base arm on one runner. L4: sustainable rates by bisection, fixed E3 steps of a minute each, E5 steady and hand-over |

## L3: 10.0.0-rc.1's rounds

Each suite's closed-loop saturation (with the concurrency of its peak), then the median of `385f3accbf`'s three rounds
at the rate calibrated from it. CPU per operation is the node's, the store's and Kafka's together. Failed counts all
three rounds.

| Suite | Runner | Saturation (clients) | Rate | Throughput | p50 | p99 | CPU ms/op | Alloc/op | Failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| E1 MongoDB, uniform, 100k | Xeon 8573C | ≥ 2,530/s (2048) | 1,517.7/s | 1,517.7/s | 66.0 ms | 311.3 ms | 1.41 | 82 KB | 0 of 182,124 |
| E1 MongoDB, Zipf, 100k | EPYC 9V74 | 2,394/s (512) | 1,436.1/s | 1,436.1/s | 42.8 ms | 282.6 ms | 1.58 | 84 KB | 0 of 172,332 |
| E1 PostgreSQL, 100k | EPYC 9V74 | 3,137/s (256) | 1,882.4/s | 1,882.4/s | 38.1 ms | 352.3 ms | 0.95 | 81 KB | 0 of 225,885 |
| E2 MongoDB, 100k | EPYC 9V45 | ≥ 1,924/s (2048) | 1,154.2/s | 1,154.3/s | 47.6 ms | 254.0 ms | 1.79 | 170 KB | 0 of 138,516 |
| E3 MongoDB, 100k | Xeon 6975P-C | 1,073/s (64) | 858.1/s | 858.1/s | 127.5 ms | 469.0 ms | 2.32 | 215 KB | 0 of 102,969 |
| E3 PostgreSQL, 100k | EPYC 9V45 | 1,340/s (64) | 804.3/s | 804.3/s | 10.6 ms | 305.2 ms | 2.39 | 232 KB | 0 of 96,516 |
| Mixed MongoDB, 100k | EPYC 9V74 | 2,017/s (512) | 1,210.4/s | 1,210.4/s | 23.8 ms | 232.4 ms | 1.91 | 88 KB | 72 of 145,248 |
| Mixed PostgreSQL, 100k | Xeon 8370C | 2,427/s (64) | 1,092.2/s | 1,092.2/s | 4.7 ms | 89.6 ms | 1.68 | 71 KB | 37 of 131,064 |
| Large MongoDB, 100k | EPYC 9V74 | 1,559/s (512) | 935.2/s | 935.2/s | 59.6 ms | 946.2 ms | 2.14 | 180 KB | 0 of 112,221 |
| Large PostgreSQL, 100k | EPYC 9V45 | 1,794/s (128) | 807.2/s | 807.2/s | 9.9 ms | 1,015.8 ms | 1.96 | 195 KB | 0 of 96,864 |
| E1 MongoDB, uniform, 1k | EPYC 7763 | ≥ 1,701/s (2048) | 574.1/s | 574.1/s | 40.4 ms | 876.5 ms | 4.15 | 110 KB | 0 of 68,889 |
| E1 MongoDB, Zipf, 1k | Xeon 8370C | 2,228/s (1024) | 751.8/s | 736.0/s | 452.6 ms | 9,568.3 ms | 2.98 | 87 KB | 3,560 of 90,216 |
| E1 PostgreSQL, 1k | EPYC 7763 | 1,820/s (1024) | 614.1/s | 614.1/s | 241.7 ms | 1,343.5 ms | 3.28 | 96 KB | 0 of 73,692 |
| E2 MongoDB, 1k | EPYC 7763 | ≥ 722/s (2048) | 243.8/s | 243.8/s | 82.9 ms | 2,277.4 ms | 9.73 | 225 KB | 0 of 29,256 |
| E3 MongoDB, 1k | EPYC 9V74 | 814/s (1024) | 274.8/s | 274.8/s | 44.3 ms | 925.7 ms | 8.16 | 297 KB | 0 of 32,973 |
| E3 PostgreSQL, 1k | EPYC 7763 | 525/s (512) | 177.1/s | 177.1/s | 151.6 ms | 4,292.6 ms | 11.31 | 271 KB | 0 of 21,252 |
| Mixed MongoDB, 1k | Xeon 6975P-C | 4,112/s (256) | 1,387.7/s | 1,351.9/s | 38.7 ms | 2,097.2 ms | 1.56 | 93 KB | 4,255 of 166,521 |
| Mixed PostgreSQL, 1k | Xeon 8573C | 1,546/s (128) | 521.6/s | 521.6/s | 7.7 ms | 236.5 ms | 3.82 | 83 KB | 0 of 62,592 |
| Large MongoDB, 1k | EPYC 9V45 | 1,892/s (128) | 638.4/s | 638.4/s | 9.7 ms | 639.0 ms | 3.20 | 211 KB | 0 of 76,608 |
| Large PostgreSQL, 1k | EPYC 7763 | 594/s (1024) | 200.5/s | 200.5/s | 6.1 ms | 47.9 ms | 9.63 | 218 KB | 0 of 24,060 |

- **A rate here is a share of a closed-loop peak, not a sustainable rate.** p99 above 200 ms at that rate does not
  mean the scenario cannot hold 200 ms. L4's bisection and cliff steps measure that below.
- **A saturation marked `≥`** reached the search's 2,048 clients still gaining, so the peak is at least that.
- **1k cold-start follow-up (retained from beta.6, `e3a4e937aa`):**
  [44198387310](https://github.com/Ahoo-Wang/Wow/actions/runs/44198387310) ran `e1-mongo-uniform` and `e3-mongo` at 1k
  accounts with `aa=true` and `warm_up=120`. On E3 at 423.9/s (EPYC 9V45), a fresh node after 10 s of warm-up used 1.00
  of its one core (p50 2,637.8 ms at second 10, falling to 41.2 ms at second 39), whereas after 120 s of warm-up the
  same rate used 0.49 of its core with 0 failures across all 12 rounds. Its raw files stay in `followups/44198387310/`
  for the capacity guide's cold-start note.

## L4: sustainable rates

The highest open-loop rate with at most 1% errors and p99 within 200 ms, found by bisection (5 probes of 30 s warm-up
and 30 s measured, no retries). One node, 100k accounts, primed.

| Store | Runner | Scenario | Sustainable | Bracket | p50 | p99 | CPU ms/op | Saturation (clients) | Share |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| MongoDB | EPYC 9V74 | E1 | **303.8/s** | 303.8–405.1/s | 2.2 ms | 59.4 ms | 5.22 | 3,241/s (128) | 9% |
| MongoDB | EPYC 9V74 | E2 | **114.7/s** | 114.7–172.0/s | 5.8 ms | 162.8 ms | 11.32 | ≥ 1,835/s (2048) | 6% |
| MongoDB | EPYC 9V74 | E3 | **103.4/s** | 103.4–137.9/s | 5.2 ms | 186.4 ms | 14.90 | 1,103/s (256) | 9% |
| PostgreSQL | EPYC 9V74 | E1 | **1,700.5/s** | 1,700.5–1,806.8/s | 3.4 ms | 193.5 ms | 1.32 | 3,401/s (128) | 50% |
| PostgreSQL | EPYC 9V74 | E3 | **113.6/s** | 113.6–170.4/s | 2.5 ms | 165.9 ms | 8.89 | 1,818/s (64) | 6% |

Both capacity suites ran on separate EPYC 9V74 runners, each one run with no retry. In this run's bisection probes,
non-monotonic p99 spikes above 200 ms pushed the binary search down while total CPU remained under half of the runner's
3 server cores:

- PostgreSQL E3: 454.5/s had p50 3.9 ms and p99 215.0 ms, 227.3/s rose to p99 274.4 ms (server 0.51 cores, postgres
  0.31 cores), and 170.4/s rose to p99 325.6 ms, stopping at 113.6/s; on the same commit, `cliff-e3-pg` on EPYC 9V45
  held 500/s at p99 150.5 ms (below).
- MongoDB E1–E3: E1 at 405.1/s had p99 362.5 ms (mongo 0.67 cores) before 303.8/s dropped to p99 59.4 ms; E2 at
  458.8/s had p99 202.8 ms and 229.4/s rose to 224.3 ms; E3 at 551.6/s had p99 309.2 ms, 275.8/s rose to 436.2 ms, and
  137.9/s rose to 446.5 ms, stopping at 103.4/s; on the same commit, `cliff-e3-mongo` on EPYC 7763 held 300/s at p99
  107.0 ms (below).

E2 was not measured on PostgreSQL, and E4 not at all, in this suite.

## L4: cliff

E3 in fixed open-loop steps, a minute each on fresh containers: PostgreSQL on an EPYC 9V45, MongoDB on an EPYC 7763.

| Rate | PostgreSQL p50 / p99 | PostgreSQL worst second | MongoDB p50 / p99 | MongoDB worst second |
| --- | --- | --- | --- | --- |
| 50/s | 3.3 / 26.2 ms | 73.3 ms | 6.0 / 21.5 ms | 105.5 ms |
| 100/s | 2.6 / 18.8 ms | 81.9 ms | 5.6 / 37.4 ms | 131.1 ms |
| 200/s | 1.9 / 34.8 ms | 87.6 ms | 8.8 / 57.1 ms | 136.2 ms |
| 300/s | 1.9 / 67.1 ms | 223.2 ms | 15.2 / 107.0 ms | 166.9 ms |
| 400/s | 1.8 / 98.3 ms | 354.3 ms | 27.1 / 294.9 ms | 553.0 ms |
| 500/s | 2.1 / 150.5 ms | 423.9 ms | 57.6 / 1,744.9 ms | 2,277.4 ms |

Every step kept up on both stores, with 0 failures, 0 commands refused as busy, and 0 tail fallbacks to the store. On
MongoDB at 400/s and 500/s, the MongoDB container reached 1.38–1.43 cores on the EPYC 7763 runner and subscriptions
rebuilt shared state (`stateRebuilt ungated-ran`: 1 at 400/s, 164 at 500/s).

## L4: cluster and hand-over (E5)

Three nodes, requests round-robin, 90 s measured, 100k accounts. In the hand-over runs node 2 is stopped 25 s into the
measured phase and restarted 20 s later. MongoDB ran on a Xeon 8573C, PostgreSQL on an EPYC 9V74.

| Store | Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Lowest second |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| PostgreSQL | E1 steady | 150/s | 150/s | 0 | 3.1 ms | 156.7 ms | 305.2 ms | 150/s |
| PostgreSQL | E1 hand-over | 150/s | 150/s | 0 | 5.8 ms | 489.5 ms | 2,113.5 ms | 150/s |
| PostgreSQL | E3 steady | 50/s | 50/s | 0 | 7.2 ms | 311.3 ms | 649.8 ms | 50/s |
| PostgreSQL | E3 hand-over | 50/s | 50/s | 0 | 17.0 ms | 745.5 ms | 1,839.9 ms | 50/s |
| MongoDB | E1 steady | 150/s | 150/s | 0 | 3.5 ms | 21.1 ms | 79.4 ms | 150/s |
| MongoDB | E1 hand-over | 150/s | 150/s | 0 | 5.5 ms | 1,040.4 ms | 3,571.7 ms | 150/s |
| MongoDB | E3 steady | 50/s | 50/s | 0 | 7.6 ms | 35.8 ms | 171.4 ms | 50/s |
| MongoDB | E3 hand-over | 50/s | 50/s | 0 | 11.8 ms | 720.9 ms | 2,831.9 ms | 50/s |

- **All four runs on both stores carried the full rate with 0 failures** and no second below the target rate.
- **In the steady runs,** no node logged any routing, rebuild or tail signal.
- **In the hand-overs,** the nodes logged `stateRebuilt ungated-ran` 26–60 times and `forwardFailed local` 9–20 times;
  MongoDB's tails read after a gap 12–15 times, while PostgreSQL had no gap reads (`tailRead start` only).
- **MongoDB's E3 hand-over completed all 4,500 commands with 0 wait timeouts** (p99 720.9 ms, worst second 2,831.9 ms),
  with `#6412` and `#6424` in this build. The [recovery report](m5max-recovery.md) holds the controlled before/after
  pairs on the M5 Max.
- Each run is one run on one runner, with no A/A.

## L4: cold cache, a million accounts

Not primed on purpose: the caches start empty, and the keys are uniform over 1,000,000 accounts. That is more than the
node's state cache holds (a tenth of the 1 GB heap, about 105,000 states), so the steady state is a full cache with
evictions.

| Store | Runner | Scenario | Rate | Failed | p50 | p95 | p99 | Worst-second p99 | CPU ms/op | Alloc/op |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| PostgreSQL | EPYC 9V74 | E1 | 200/s | 0 | 1.5 ms | 3.6 ms | 6.2 ms | 72.2 ms | 4.57 | 128 KB |
| PostgreSQL | EPYC 9V74 | E4 point read | 500/s | 0 | 0.5 ms | 1.6 ms | 3.2 ms | 10.9 ms | 1.33 | 38 KB |
| MongoDB | Xeon 6975P-C | E1 | 200/s | 0 | 3.2 ms | 12.0 ms | 25.3 ms | 54.8 ms | 8.62 | 272 KB |
| MongoDB | Xeon 6975P-C | E4 point read | 500/s | 0 | 0.8 ms | 2.7 ms | 4.6 ms | 22.9 ms | 2.12 | 72 KB |

Every cold-cache run answered with 0 failures and p99 under 10× its p50. On MongoDB E1, MongoDB was the runner's busiest
process (0.94 cores); on PostgreSQL, Kafka was busiest (0.45 cores).

## Caveats

- **One shared 4-core runner per job.** The server, the store, Kafka and the load generator compete for the same cores,
  so absolute rates are far below a dedicated deployment's. Production sizing needs a run on the target hardware.
- **The CPU model changes between jobs.** Each row names its own. Two rows on different models are not a comparison,
  of stores or of scenarios.
- **Each L4 figure is one run.** None has an A/A, so none has a noise band. Single-probe bisection is sensitive to
  transient runner jitter, as seen in both EPYC 9V74 `sustainable-*` suites above.
- **The 1k suites have no noise threshold, and they are not primed.** Each round starts on a cold node; at high
  calibrated rates (`e1-mongo-zipf@1k`, `mixed-mongo@1k`) the start-up backlog still causes refusals or timeouts.

## Data

[`actions-snapshot/`](actions-snapshot/) holds `385f3accbf`'s raw results:

- `l4/report.md`, the L4 run's report, with every round, probe and anomaly;
- per suite, `suite.json` (the run's record of every round, both arms in L3), and in L4 `summary.md`;
- per round or probe of `385f3accbf`, `result.json`: latencies, per-second series, histogram, resources and environment,
  commit included;
- per closed-loop search of `385f3accbf`, `saturation.json`;
- `headline.json`, the figures the documentation quotes, written from the above by `bench-headline.mjs`;
- `followups/44198387310/`, the retained beta.6 (`e3a4e937aa`) 1k A/A with a 120 s warm-up: its report, each suite's
  `suite.json`, and each round's, probe's and search's `result.json` or `saturation.json`.

The base arm's rounds, L3's report with its ratios, and the node, seed, prime and settle logs stay in the runs'
artifacts.

## Reproduce

```bash
gh workflow run bench.yml --ref main -f head_ref=385f3accbf51ef253547ae51a687a1b44f2e87f0 -f base_ref=v10.0.0-beta.26 -f tier=L3
```

```bash
gh workflow run bench.yml --ref main -f head_ref=385f3accbf51ef253547ae51a687a1b44f2e87f0 -f tier=L4
```

The workflow keeps one pending run per ref, so a second run is dispatched from another branch. Each job uploads
`bench-result-<suite>`; the Report job uploads `e2e-bench-report`.
