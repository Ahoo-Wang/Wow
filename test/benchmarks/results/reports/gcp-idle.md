# GCP Multi-VM Idle Store Cost Report

Measured on 2026-12-14 and 2026-12-15 on dedicated GCP C3 virtual machines (`1` or `3` `c3-standard-8` Wow nodes against `1×c3-standard-8-lssd` store, single-zone VPC, ~0.22 ms RTT), in the **clean** measurement mode, on commit `fdbd9dd709` (`main`), JDK `25.0.5.1+2`. Each session seeds 100 accounts, rests idle for 45 s, measures the store for 60 s with idle nodes connected, then stops the nodes and measures the same store for 60 s alone. Structured `idle.json` / `idle.txt` files and `headline.json` are in [`gcp-idle/`](gcp-idle/).

## Results

| Session | Store | Nodes | Log head reads/s | Log counter reads/s | Store ops/s (total) | Store CPU (idle nodes) | Store CPU (no node) | Added by nodes (% of 1 core) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `postgres-1-node` | PostgreSQL 17 | 1 | 0.10/s | 2.29/s | 15.48 stmt/s | 0.13% | 0.02% | **+0.11%** |
| `postgres-3-nodes` | PostgreSQL 17 | 3 | 0.29/s | 6.88/s | 46.17 stmt/s | 0.44% | 0.00% | **+0.43%** |
| `mongo-1-node` | MongoDB 8.0.38 | 1 | 0.30/s | 2.30/s | 8.66 query/s, 1.76 upd/s | 1.42% | 1.24% | **+0.18%** |
| `mongo-3-nodes` | MongoDB 8.0.38 | 3 | 0.88/s | 6.90/s | 25.84 query/s, 2.90 upd/s | 1.88% | 0.69% | **+1.18%** |

## Key Findings

- **Exact linear scaling (`2.98×`):** Both PostgreSQL (`15.48 → 46.17 stmt/s`, `2.29 → 6.88` log counter reads/s) and MongoDB (`8.66 → 25.84 query/s`, `2.30 → 6.90` log counter reads/s) scale linearly at `2.98×–3.00×` from 1 to 3 idle nodes.
- **Negligible store CPU:** Idle background polling (node-wide partition counter probe at 0.5 s + 10 s head backstop + lease heartbeats) adds only **+0.11%–+0.43%** of a single core on PostgreSQL and **+0.18%–+1.18%** of a single core on MongoDB.
