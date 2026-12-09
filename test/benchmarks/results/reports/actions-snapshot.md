# Wow 10 on GitHub Actions at the 10.0.0-rc.2 baseline: L3 and L4

The L3 and L4 runs at `d64fb61ad0`, the code baseline of 10.0.0-rc.2, on GitHub Actions on 2026-12-09 (UTC). This
report quotes `d64fb61ad0`'s own figures:

- the unit costs of each L3 suite, at a rate calibrated from `d64fb61ad0`'s own saturation;
- the rate each scenario sustains with p99 within 200 ms (L4);
- E3 in fixed steps up to 500/s (L4);
- a three-node cluster, steady and with a node's hand-over (L4);
- a cold cache over a million accounts (L4).

**The paired ratios against 10.0.0-rc.1 are not product comparisons.** L3 ran `v10.0.0-rc.1` (`b45b9b12e2`) as its
base arm, alternating with `d64fb61ad0` on each runner. The harness's published-stream sampler, which runs inside the
store's container, read only the head arm: it finds the log's counters by the name #8623 gave them, which rc.1 does not
have ([#8659](https://github.com/Ahoo-Wang/Wow/issues/8659)). So on every suite the head arm's store also served the
sampler's queries and the base arm's did not, and `e1-mongo-uniform@100k` showed a p50 ratio of ×2.65 [1.76–3.76] for
that reason. Those pairs and their ratios stay in the run's artifact and are not quoted here. Every figure below is
`d64fb61ad0`'s own; like the earlier snapshots' head arms, it was measured with the sampler running in the store's
container.

**Measured fairly, the pair shows no product regression.** With the sampler made to read both arms (the harness-only fix
of [#8659](https://github.com/Ahoo-Wang/Wow/issues/8659)), `e1-mongo-uniform@100k` on one machine (Apple M5 Max, JDK 25,
v10.0.0-rc.1 against `d64fb61ad0`, four alternating rounds a rate, both arms sampled in all sixteen runs) gave a p50
ratio of 0.937 [0.893–1.014] at 9,063/s and of 1.003 [0.970–1.053] at 14,500/s, where the p99 ratio was 1.048
[1.000–1.101]. What it left is small and the store's alone: with MongoDB held to one CPU and the sampler off in both
arms, `d64fb61ad0` costs MongoDB about 3% more CPU per commit than rc.1 (0.1283 against 0.1241 core-ms per 1,000
commits, the same order in three rounds), which does not show beyond noise where MongoDB is not the bottleneck
([#8660](https://github.com/Ahoo-Wang/Wow/issues/8660)).

Every figure below is on JDK 25.0.5.1+2, with PostgreSQL 17.12-alpine, MongoDB 8.0.38 and Kafka 7.4.0, and names its
runner's CPU. Each suite ran on a runner of its own, and the CPU model changes between them, so no two rows are
compared.

## Summary

- **Three nodes, steady and hand-over (E5):** every run carried the full rate on both stores with **0 failures**,
  including both E3 hand-over runs (4,500 commands each).
  - PostgreSQL (EPYC 7763): E1 steady p99 13.9 ms, E1 hand-over p99 901.1 ms (worst second 3.0 s), E3 steady p99
    28.7 ms, E3 hand-over p99 1,003.5 ms (worst second 2.9 s), 0 failed across all four.
  - MongoDB (EPYC 9V74): E1 steady p99 74.2 ms, E1 hand-over p99 516.1 ms (worst second 3.2 s), E3 steady p99
    228.4 ms, E3 hand-over p99 1,433.6 ms (worst second 4.0 s), 0 failed across all four.
- **No cliff up to 500/s.** E3 kept up at every step from 50/s to 500/s on both stores (both on EPYC 7763 runners), with
  0 failures, 0 commands refused, and 0 tail fallbacks to the store. PostgreSQL stayed under 200 ms p99 through 500/s
  (p99 105.5 ms); MongoDB stayed under 200 ms p99 through 300/s (p99 87.6 ms).
- **Cold cache, a million accounts (both on EPYC 9V74 runners):**
  - On PostgreSQL, E1 at 200/s has p99 10.8 ms and E4 point reads at 500/s 3.5 ms, 0 failed.
  - On MongoDB, E1 at 200/s has p50 3.7 ms and p99 45.3 ms, and E4 point reads at 500/s 5.2 ms, 0 failed.
- **Sustainable rates (≤ 1% errors, p99 ≤ 200 ms), one node on a 4-core runner, 100k accounts:**
  - PostgreSQL, on an EPYC 7763: E1 1,838.5/s (closed-loop saturation 3,677/s), E3 792.4/s (saturation ≥ 1,585/s).
  - MongoDB, on an EPYC 9V45: E1 2,448.8/s (saturation 4,898/s), E2 1,381.3/s (saturation 2,763/s), E3 571.9/s
    (saturation 1,830/s).
  - Four of the five are the bisection's first probe, at half the closed-loop saturation; every probe above it went past
    200 ms p99. Each bisection is one run with no retry; see "L4: sustainable rates" below.
- **L3 at 100k accounts:** every suite but `mixed-pg` had 0 failures across its three rounds. In `mixed-pg` the only
  failures were list reads refused by the query bulkhead (`429 wow.query.busy`): 147 of 288,972.
- **L3 at 1k accounts (unprimed):** `e1-mongo-zipf`, `e2-mongo`, `e3-mongo`, `large-mongo` and `large-pg` completed
  with 0 failures. On `e1-mongo-uniform` (2,245 of 112,665: 2,024 wait timeouts, 221 generator overloads),
  `e1-pg-uniform` (274 of 130,296: 242 generator overloads, 32 wait timeouts) and `e3-pg` (74 of 22,152, all wait
  timeouts), the calibrated rate on an unprimed node still produced `504`s or generator overloads; on `mixed-mongo` (481
  of 111,120) and `mixed-pg` (30 of 100,176) the failures were list reads refused by the query bulkhead. The earlier
  beta.6 120 s warm-up A/A follow-up (`44198387310`) is retained in `followups/44198387310/` as the controlled
  measurement of a cold node's first half minute.

## Setup

| | |
| --- | --- |
| Runs | L3 [48218422211](https://github.com/Ahoo-Wang/Wow/actions/runs/48218422211) (`tier=L3`) and L4 [48218428484](https://github.com/Ahoo-Wang/Wow/actions/runs/48218428484) (`tier=L4`), each dispatched from a branch of its own. Retained cold-start follow-up from beta.6 (`e3a4e937aa`): [44198387310](https://github.com/Ahoo-Wang/Wow/actions/runs/44198387310) (`suites=e1-mongo-uniform,e3-mongo dataset=1k aa=true warm_up=120`) |
| Build | `d64fb61ad0aed5bdc21811d9956df5b8b9ebd131`, the code baseline of 10.0.0-rc.2, in both runs |
| L3 base arm | `v10.0.0-rc.1`, `b45b9b12e2`. Not quoted here: its ratios are not product comparisons (#8659) |
| Harness | Built from `d64fb61ad0` for both arms |
| Stores | PostgreSQL 17.12-alpine, MongoDB 8.0.38, Kafka 7.4.0, each pinned by digest ([`compose.yml`](../../harness/compose.yml)) |
| Runners | GitHub-hosted, 4 cores and 15–16 GB each, JDK 25.0.5.1+2 (Temurin) on every job. L3: AMD EPYC 9V74 (8 suites), 9V45 (4), 7763 (4), Intel Xeon Platinum 8573C (3), Xeon 6975P-C (1). L4: AMD EPYC 7763 (4), 9V74 (3), 9V45 (1). Each row below names its own |
| Topology | One node unless named. The server, the load generator, the store and Kafka share the runner. Heap 1 GB, G1 |
| Data | L3 at 1k accounts (every cache holds them) and 100k (primed). L4 at 100k (primed), cold at 1,000,000 (not primed) |
| Method | Warm-up 30 s and measurement 40 s (E5: 90 s). L3: each arm's closed-loop saturation, then three rounds per arm at a share of it, alternating with the base arm on one runner. L4: sustainable rates by bisection, fixed E3 steps of a minute each, E5 steady and hand-over |

## L3: the baseline's rounds

Each suite's closed-loop saturation (with the concurrency of its peak), then the median of `d64fb61ad0`'s three rounds
at the rate calibrated from it. CPU per operation is the node's, the store's and Kafka's together. Failed counts all
three rounds.

| Suite | Runner | Saturation (clients) | Rate | Throughput | p50 | p99 | CPU ms/op | Alloc/op | Failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| E1 MongoDB, uniform, 100k | EPYC 9V74 | ≥ 2,618/s (2048) | 1,571.0/s | 1,571.0/s | 54.8 ms | 239.6 ms | 1.31 | 85 KB | 0 of 188,520 |
| E1 MongoDB, Zipf, 100k | EPYC 9V45 | 3,914/s (256) | 2,348.6/s | 2,348.6/s | 27.6 ms | 250.9 ms | 0.90 | 85 KB | 0 of 281,832 |
| E1 PostgreSQL, 100k | EPYC 9V74 | 3,295/s (1024) | 1,482.8/s | 1,482.8/s | 8.8 ms | 137.2 ms | 1.32 | 86 KB | 0 of 177,936 |
| E2 MongoDB, 100k | EPYC 7763 | 888/s (1024) | 399.8/s | 399.8/s | 31.1 ms | 130.0 ms | 4.90 | 200 KB | 0 of 47,973 |
| E3 MongoDB, 100k | EPYC 9V74 | 720/s (128) | 575.7/s | 575.7/s | 157.7 ms | 794.6 ms | 3.34 | 221 KB | 0 of 69,081 |
| E3 PostgreSQL, 100k | EPYC 9V45 | 1,497/s (512) | 673.8/s | 673.8/s | 9.7 ms | 178.2 ms | 2.94 | 237 KB | 0 of 80,856 |
| Mixed MongoDB, 100k | EPYC 7763 | 1,967/s (512) | 884.9/s | 884.9/s | 12.7 ms | 115.2 ms | 2.47 | 100 KB | 0 of 106,185 |
| Mixed PostgreSQL, 100k | Xeon 6975P-C | 5,351/s (128) | 2,408.1/s | 2,407.1/s | 3.5 ms | 64.0 ms | 0.81 | 69 KB | 147 of 288,972 |
| Large MongoDB, 100k | Xeon 8573C | 1,233/s (128) | 986.4/s | 986.4/s | 134.1 ms | 1,146.9 ms | 2.14 | 173 KB | 0 of 118,368 |
| Large PostgreSQL, 100k | EPYC 9V74 | 309/s (2) | 247.2/s | 247.2/s | 10.8 ms | 360.4 ms | 4.22 | 199 KB | 0 of 29,664 |
| E1 MongoDB, uniform, 1k | EPYC 9V74 | ≥ 2,782/s (2048) | 938.9/s | 921.2/s | 313.3 ms | 3,637.2 ms | 2.40 | 94 KB | 2,245 of 112,665 |
| E1 MongoDB, Zipf, 1k | EPYC 9V74 | ≥ 1,390/s (2048) | 469.1/s | 469.1/s | 47.1 ms | 3,211.3 ms | 4.98 | 120 KB | 0 of 56,289 |
| E1 PostgreSQL, 1k | EPYC 9V74 | ≥ 3,217/s (2048) | 1,085.8/s | 1,085.8/s | 197.6 ms | 1,441.8 ms | 1.83 | 86 KB | 274 of 130,296 |
| E2 MongoDB, 1k | Xeon 8573C | ≥ 1,430/s (2048) | 482.7/s | 482.7/s | 72.7 ms | 2,408.4 ms | 4.74 | 200 KB | 0 of 57,924 |
| E3 MongoDB, 1k | EPYC 7763 | 462/s (1024) | 155.9/s | 155.9/s | 34.6 ms | 112.6 ms | 15.41 | 370 KB | 0 of 18,708 |
| E3 PostgreSQL, 1k | EPYC 7763 | 547/s (1024) | 184.6/s | 184.2/s | 315.4 ms | 6,881.3 ms | 10.94 | 289 KB | 74 of 22,152 |
| Mixed MongoDB, 1k | Xeon 8573C | 2,744/s (512) | 926.0/s | 922.9/s | 23.9 ms | 589.8 ms | 2.46 | 101 KB | 481 of 111,120 |
| Mixed PostgreSQL, 1k | EPYC 9V45 | 2,474/s (64) | 834.8/s | 834.8/s | 5.4 ms | 222.2 ms | 2.39 | 78 KB | 30 of 100,176 |
| Large MongoDB, 1k | EPYC 9V74 | ≥ 1,751/s (2048) | 590.9/s | 590.9/s | 35.3 ms | 954.4 ms | 3.70 | 197 KB | 0 of 70,908 |
| Large PostgreSQL, 1k | EPYC 9V45 | 1,509/s (64) | 509.2/s | 509.2/s | 9.2 ms | 565.2 ms | 3.66 | 203 KB | 0 of 61,104 |

- **A rate here is a share of a closed-loop peak, not a sustainable rate.** p99 above 200 ms at that rate does not
  mean the scenario cannot hold 200 ms. L4's bisection and cliff steps measure that below.
- **A saturation marked `≥`** reached the search's 2,048 clients still gaining, so the peak is at least that.
- **Large PostgreSQL at 100k:** the head's closed-loop search stopped at 4 clients, where its throughput fell (306/s at
  1 client, 309/s at 2, 275/s at 4), so 309/s is where that search ended, not a ceiling, and the rounds ran at 80% of
  it.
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
| MongoDB | EPYC 9V45 | E1 | **2,448.8/s** | 2,448.8–2,601.8/s | 7.9 ms | 142.3 ms | 1.08 | 4,898/s (1024) | 50% |
| MongoDB | EPYC 9V45 | E2 | **1,381.3/s** | 1,381.3–1,467.6/s | 23.9 ms | 177.2 ms | 1.94 | 2,763/s (512) | 50% |
| MongoDB | EPYC 9V45 | E3 | **571.9/s** | 571.9–629.1/s | 6.8 ms | 147.5 ms | 4.42 | 1,830/s (256) | 31% |
| PostgreSQL | EPYC 7763 | E1 | **1,838.5/s** | 1,838.5–1,953.4/s | 11.3 ms | 89.1 ms | 1.45 | 3,677/s (512) | 50% |
| PostgreSQL | EPYC 7763 | E3 | **792.4/s** | 792.4–842.0/s | 23.2 ms | 153.6 ms | 3.58 | ≥ 1,585/s (2048) | 50% |

The two capacity suites ran on separate runners, each one run with no retry. Four of the five rates are the first probe,
at half the saturation; each probe above it had a p99 over 200 ms:

- MongoDB E1: 2,601.8/s had p99 221.2 ms, and 2,754.8/s 232.4 ms. MongoDB E2: 1,467.6/s had p99 272.4 ms, 1,553.9/s
  239.6 ms. MongoDB E3, the one that rose past its first probe: 457.5/s had p99 97.3 ms and 571.9/s 147.5 ms, while
  629.1/s had 203.8 ms and 686.3/s 205.8 ms. MongoDB's container was the runner's busiest process in every probe (1.31–1.43
  cores).
- PostgreSQL E1: 1,953.4/s had p99 284.7 ms and 2,068.3/s 294.9 ms. PostgreSQL E3: 842.0/s had p99 630.8 ms, and at
  990.5/s and 1,188.7/s the load generator could not keep 1,221 and 6,063 commands in flight (generator overload). The
  node was the busiest process (1.22–1.68 cores).

E2 was not measured on PostgreSQL, and E4 not at all, in this suite.

## L4: cliff

E3 in fixed open-loop steps, a minute each on fresh containers, both stores on an EPYC 7763.

| Rate | PostgreSQL p50 / p99 | PostgreSQL worst second | MongoDB p50 / p99 | MongoDB worst second |
| --- | --- | --- | --- | --- |
| 50/s | 3.2 / 10.9 ms | 35.4 ms | 6.5 / 26.5 ms | 83.3 ms |
| 100/s | 2.8 / 9.8 ms | 56.1 ms | 6.5 / 37.6 ms | 100.4 ms |
| 200/s | 2.7 / 14.0 ms | 88.1 ms | 11.0 / 61.2 ms | 144.4 ms |
| 300/s | 3.7 / 35.6 ms | 112.6 ms | 15.7 / 87.6 ms | 155.6 ms |
| 400/s | 5.7 / 52.2 ms | 120.3 ms | 26.8 / 440.3 ms | 815.1 ms |
| 500/s | 10.4 / 105.5 ms | 192.5 ms | 54.8 / 2,228.2 ms | 2,719.7 ms |

Every step kept up on both stores, with 0 failures, 0 commands refused as busy, and 0 tail fallbacks to the store. On
MongoDB at 400/s and 500/s the MongoDB container reached 1.37–1.45 cores, and at 500/s subscriptions rebuilt shared
state (`stateRebuilt ungated-ran` 84). On PostgreSQL the node was the busiest process from 200/s on (1.30 cores at
500/s).

## L4: cluster and hand-over (E5)

Three nodes, requests round-robin, 90 s measured, 100k accounts. In the hand-over runs node 2 is stopped 25 s into the
measured phase and restarted 20 s later. PostgreSQL ran on an EPYC 7763, MongoDB on an EPYC 9V74.

| Store | Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Lowest second |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| PostgreSQL | E1 steady | 150/s | 150/s | 0 | 2.9 ms | 13.9 ms | 59.4 ms | 150/s |
| PostgreSQL | E1 hand-over | 150/s | 150/s | 0 | 4.9 ms | 901.1 ms | 2,965.5 ms | 150/s |
| PostgreSQL | E3 steady | 50/s | 50/s | 0 | 7.3 ms | 28.7 ms | 62.5 ms | 50/s |
| PostgreSQL | E3 hand-over | 50/s | 50/s | 0 | 10.8 ms | 1,003.5 ms | 2,918.9 ms | 50/s |
| MongoDB | E1 steady | 150/s | 150/s | 0 | 3.8 ms | 74.2 ms | 166.9 ms | 150/s |
| MongoDB | E1 hand-over | 150/s | 150/s | 0 | 6.8 ms | 516.1 ms | 3,194.9 ms | 150/s |
| MongoDB | E3 steady | 50/s | 50/s | 0 | 10.2 ms | 228.4 ms | 428.2 ms | 50/s |
| MongoDB | E3 hand-over | 50/s | 50/s | 0 | 16.0 ms | 1,433.6 ms | 4,040.3 ms | 50/s |

- **All four runs on both stores carried the full rate with 0 failures** and no second below the target rate.
- **In the steady runs,** no node logged any routing, rebuild or tail signal.
- **In the hand-overs,** the nodes logged `stateRebuilt ungated-ran` 35–89 times and `forwardFailed local` 5–13 times;
  route lookups failed 1–32 times in three of the four runs (`routeLookedUp failed`, `failed-read`). MongoDB's tails read
  after a gap 18 and 8 times, while PostgreSQL had no gap reads (`tailRead start` only).
- **MongoDB's E3 hand-over completed all 4,500 commands with 0 wait timeouts** (p99 1,433.6 ms, worst second
  4,040.3 ms). The [recovery report](m5max-recovery.md) holds the controlled before/after pairs on the M5 Max.
- Each run is one run on one runner, with no A/A.

## L4: cold cache, a million accounts

Not primed on purpose: the caches start empty, and the keys are uniform over 1,000,000 accounts. That is more than the
node's state cache holds (a tenth of the 1 GB heap, about 105,000 states), so the steady state is a full cache with
evictions.

| Store | Runner | Scenario | Rate | Failed | p50 | p95 | p99 | Worst-second p99 | CPU ms/op | Alloc/op |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| PostgreSQL | EPYC 9V74 | E1 | 200/s | 0 | 1.5 ms | 4.2 ms | 10.8 ms | 82.9 ms | 4.70 | 131 KB |
| PostgreSQL | EPYC 9V74 | E4 point read | 500/s | 0 | 0.5 ms | 1.9 ms | 3.5 ms | 12.0 ms | 1.40 | 38 KB |
| MongoDB | EPYC 9V74 | E1 | 200/s | 0 | 3.7 ms | 19.7 ms | 45.3 ms | 140.3 ms | 8.91 | 280 KB |
| MongoDB | EPYC 9V74 | E4 point read | 500/s | 0 | 0.7 ms | 2.9 ms | 5.2 ms | 23.3 ms | 2.10 | 71 KB |

Every cold-cache run answered with 0 failures and p99 under 13× its p50. On MongoDB E1, MongoDB was the runner's busiest
process (0.92 cores); on PostgreSQL, Kafka was busiest (0.46 cores).

## Caveats

- **One shared 4-core runner per job.** The server, the store, Kafka and the load generator compete for the same cores,
  so absolute rates are far below a dedicated deployment's. Production sizing needs a run on the target hardware.
- **The CPU model changes between jobs.** Each row names its own. Two rows on different models are not a comparison,
  of stores or of scenarios.
- **Each L4 figure is one run.** None has an A/A, so none has a noise band. A single-probe bisection is sensitive to a
  runner's transient jitter.
- **The published-stream sampler runs in the store's container** (#8659), in every run quoted here; its queries are
  part of what each store served.
- **The 1k suites have no noise threshold, and they are not primed.** Each round starts on a cold node; at the
  calibrated rates the start-up backlog still causes timeouts, generator overloads or refused list reads in five of the
  ten.

## Data

[`actions-snapshot/`](actions-snapshot/) holds `d64fb61ad0`'s raw results:

- `l4/report.md`, the L4 run's report, with every round, probe and anomaly;
- per suite, `suite.json` (the run's record of every round, both arms in L3), and in L4 `summary.md`;
- per round or probe of `d64fb61ad0`, `result.json`: latencies, per-second series, histogram, resources and environment,
  commit included;
- per closed-loop search of `d64fb61ad0`, `saturation.json`;
- `headline.json`, the figures the documentation quotes, written from the above by `bench-headline.mjs`;
- `followups/44198387310/`, the retained beta.6 (`e3a4e937aa`) 1k A/A with a 120 s warm-up: its report, each suite's
  `suite.json`, and each round's, probe's and search's `result.json` or `saturation.json`.

The base arm's rounds, L3's report with its ratios, and the node, seed, prime and settle logs stay in the runs'
artifacts.

## Reproduce

```bash
gh workflow run bench.yml --ref <a branch of your own> -f head_ref=d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 -f base_ref=v10.0.0-rc.1 -f tier=L3
```

```bash
gh workflow run bench.yml --ref <another branch of your own> -f head_ref=d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 -f tier=L4
```

The workflow keeps one pending run per ref, so each run is dispatched from a branch of its own. Each job uploads
`bench-result-<suite>`; the Report job uploads `e2e-bench-report`. Until #8659 is fixed, the L3 run's ratios against
rc.1 carry the sampler's asymmetry described at the top.
