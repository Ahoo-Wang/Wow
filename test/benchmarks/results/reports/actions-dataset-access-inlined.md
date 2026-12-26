# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `main` 93fde38bc45b65c31808a48b4ca3f8fae64bf0c3; V10 baseline: none; harness and load generator from head.

Command: `gh workflow run bench.yml --ref main -f head_ref=main -f suites=access-dataset-ch-inlined` (Actions run `51938502580`). Raw suite summary and data: [`actions-dataset-access-inlined/suite.json`](actions-dataset-access-inlined/suite.json) and [`actions-dataset-access-inlined/summary.md`](actions-dataset-access-inlined/summary.md).

Threshold (#10382, design page 11): `inlined p50 / semi-join p50 ≤ 0.85×` (≥ 15% median latency savings). Measured medians: **list `0.77×`**, **count `0.59×`**, **aggregate `0.78×`** (0 failed, A/A band `0.1%–0.9%`) — all three clear the threshold. Note: paired Track A ratio check on GitHub Actions; absolute timings are runner-specific and are not quoted in user documentation.

Tier: custom; coverage: access-dataset-ch-inlined@100k.

Measurement modes: measure: access-dataset-ch-inlined@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

None: no partition paused, no tail read the store after a gap or an overflow, no published stream left unsampled, no error spike, dip or p99 above 10× p50, no head allocating more than its baseline.

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| access-dataset-ch-inlined@100k | AMD EPYC 9B14 | 8 | 31 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 6-7 · node 0-5 | semi-join 10, inlined 10 |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

---

### access-dataset-ch-inlined@100k

What inlined hidden `__access_*` columns on a catalog wide-table view save against a second `_state FINAL` semi-join (#10382): access-dataset-ch's list page, count and aggregation under the same account-owner policy, over `account_rows_joined` (same join + outer semi-join) against `account_rows_inlined` (same join + hidden `__access_a_*` columns), two rounds ABBA on one runner.

Runner: AMD EPYC 9B14, 8 cores.

- `semi-join`: benchmark.access=dataset
- `inlined`: benchmark.access=dataset-inlined

Each query sent 20 times untimed, then 200 times timed (curl's total time), a run of each arm a round, ABBA.

| Query | Arm | p50 | p95 | p99 | A/A band | Failed | Answer |
| --- | --- | --- | --- | --- | --- | --- | --- |
| list | semi-join | 65.5 ms | 71.2 ms | 73.7 ms | 0.2% | 0 | 50 |
| list | inlined | 50.3 ms | 55.1 ms | 59.3 ms | 0.3% | 0 | 50 |
| count | semi-join | 45.5 ms | 49.5 ms | 52.0 ms | 0.6% | 0 | 10000 |
| count | inlined | 27.0 ms | 29.8 ms | 31.3 ms | 0.1% | 0 | 10000 |
| aggregate | semi-join | 56.5 ms | 60.4 ms | 62.9 ms | 0.9% | 0 | - |
| aggregate | inlined | 44.0 ms | 47.6 ms | 52.0 ms | 0.3% | 0 | - |

| Query | inlined p50 / semi-join p50 | Within the A/A band | ClickHouse semi-join: ms, rows, bytes, memory | ClickHouse inlined: ms, rows, bytes, memory |
| --- | --- | --- | --- | --- |
| list | ×0.77 | no | 56 ms, 1499136, 93366260, 17562569 | 41 ms, 1253376, 83084266, 25363242 |
| count | ×0.59 | no | 39 ms, 1310720, 55452332, 17208667 | 21 ms, 770048, 36953907, 25979892 |
| aggregate | ×0.78 | no | 50 ms, 1499136, 69608448, 17500122 | 38 ms, 1253376, 59012726, 25948426 |


