## access-dataset-ch-inlined@100k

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

