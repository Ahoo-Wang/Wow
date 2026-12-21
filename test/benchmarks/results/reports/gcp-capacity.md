# GCP Multi-VM Capacity Planning, Storage Calibration & Ecosystem Report

Measured on 2026-12-14 and 2026-12-15 on dedicated GCP C3 virtual machines (`Intel(R) Xeon(R) Platinum 8481C`, single-zone VPC, ~0.22 ms RTT), in the **clean** measurement mode, on commit `fdbd9dd709` (`main`), JDK `25.0.5.1+2`, `-Xms4g -Xmx4g -XX:+UseG1GC`. The structured inputs and generated headline figures are in [`gcp-capacity/`](gcp-capacity/).

## 1. Open-Loop Unit Costs (`cost` & `cost-2`, 0 Failed, 0 Dropped Rows)

All five scenarios (`E1`, `E2`, `E3`, `E1-large`, `Mixed`) ran twice on both PostgreSQL 17 (`pool=10`) and MongoDB 8.0.38 (`rseq=1`) with **zero failed commands** and **zero dropped rows**:

| Store | Scenario | Rate | Readings | Node (ms/op) | Database (ms/op) | Kafka (ms/op) | All three (ms/op) | Alloc (KB/op) | Commits/op | WAL (B/op) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | E1 write | 4,500/s | 2 | 0.803–0.830 | 0.335–0.343 | 0.014 | 1.160–1.180 | 107.8–108.0 | 2.36–2.44 | 1,250–1,257 |
| PostgreSQL 17 | E2 write, then read | 4,200/s | 2 | 1.153–1.195 | 0.475–0.481 | 0.013 | 1.648–1.683 | 158.0–158.3 | 4.41–4.46 | 1,477–1,480 |
| PostgreSQL 17 | E3 saga step | 1,350/s | 2 | 2.172–2.385 | 1.079–1.118 | 0.037–0.039 | 3.329–3.501 | 296.4–298.1 | 7.55–7.89 | 4,483–4,507 |
| PostgreSQL 17 | E1, large payload | 1,000/s | 2 | 1.280–1.397 | 0.635–0.688 | 0.045–0.046 | 1.961–2.130 | 228.6–228.9 | 4.29–4.30 | 13,820–13,873 |
| PostgreSQL 17 | Mixed (`50/40/10`) | 2,000/s | 2 | 0.759–0.794 | 0.242–0.245 | 0.014–0.016 | 1.020–1.051 | 85.3–85.4 | 3.16–3.20 | 657–662 |
| MongoDB 8.0.38 | E1 write | 4,500/s | 2 | 0.530–0.533 | 0.346–0.348 | 0.012 | 0.889–0.891 | 102.8–103.1 | 1.74–1.75 | – |
| MongoDB 8.0.38 | E2 write, then read | 4,200/s | 2 | 0.891–0.897 | 0.523–0.526 | 0.013 | 1.426–1.436 | 185.0–185.3 | 1.78–1.79 | – |
| MongoDB 8.0.38 | E3 saga step | 1,250/s | 2 | 1.432–1.453 | 1.226–1.268 | 0.038–0.040 | 2.698–2.759 | 289.2 | 5.60–5.61 | – |
| MongoDB 8.0.38 | E1, large payload | 1,000/s | 2 | 1.129–1.138 | 0.998–1.026 | 0.040–0.043 | 2.167–2.207 | 247.9–248.1 | 3.89–3.93 | – |
| MongoDB 8.0.38 | Mixed (`50/40/10`) | 2,000/s | 2 | 0.673–0.686 | 0.510–0.524 | 0.014 | 1.197–1.224 | 120.7–121.1 | 1.97–1.98 | – |

> These per-operation figures (allocation, commits, WAL bytes) were divided by the count of operations the harness then used, which ran over a longer span than the counters were read over, so they read up to about 11% high. The next run corrects them; the raw results hold no read spans, so no corrected figure can be given without one.

## 2. Open-Loop Sustainable Rates (Bisection, `p99 ≤ 200 ms`, 0 Failed)

Found by open-loop bisection on 100,000 primed accounts:

| Store | Scenario | Sustainable rate | p50 | p99 | CPU per command |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | E1 write | **9,650.0/s** | 9.34 ms | 174.08 ms | 0.814 ms |
| PostgreSQL 17 | E2 write, then read | **8,750.0/s** | 8.38 ms | 79.87 ms | 1.016 ms |
| PostgreSQL 17 | E3 saga step | **2,700.0/s** | 7.17 ms | 76.29 ms | 2.172 ms |
| PostgreSQL 17 | E4 point read | **27,500.0/s** | 0.70 ms | 7.97 ms | 0.300 ms |
| MongoDB 8.0.38 | E1 write | **9,350.0/s** | 4.58 ms | 72.19 ms | 0.658 ms |
| MongoDB 8.0.38 | E2 write, then read | **8,000.0/s** | 16.25 ms | 146.43 ms | 1.081 ms |
| MongoDB 8.0.38 | E3 saga step | **2,550.0/s** | 8.89 ms | 123.39 ms | 1.988 ms |
| MongoDB 8.0.38 | E4 point read | **38,000.0/s** | 54.78 ms | 176.13 ms | 0.268 ms |

## 3. Light Load (`E3` 50–500/s) and Cold Cache (1,000,000 Accounts)

### Light load (`E3` open loop, fixed rates, 45 s measured after 15 s warm-up)

| Rate | PostgreSQL 17 p50 / p99 | MongoDB 8.0.38 p50 / p99 |
| ---: | ---: | ---: |
| 50/s | 2.29 ms / 2.64 ms | 3.10 ms / 4.64 ms |
| 100/s | 1.98 ms / 2.33 ms | 3.04 ms / 4.38 ms |
| 200/s | 1.90 ms / 2.11 ms | 2.72 ms / 4.19 ms |
| 350/s | 1.87 ms / 2.27 ms | 2.77 ms / 5.09 ms |
| 500/s | 1.81 ms / 2.21 ms | 2.81 ms / 7.04 ms |

### Cold cache (1,000,000 accounts, `--wow.state-cache.capacity=100000`, uniform keys, ≥90% cache misses)

| Store | Operation | Rate | p50 | p99 | Node CPU | Store CPU | All three CPU |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | E1 write | 200/s | 1.55 ms | 1.74 ms | 2.050 ms | 0.611 ms | 2.808 ms |
| PostgreSQL 17 | E4 point read | 500/s | 0.54 ms | 0.66 ms | 0.300 ms | 0.060 ms | 0.376 ms |
| MongoDB 8.0.38 | E1 write | 200/s | 2.48 ms | 3.71 ms | 1.976 ms | 2.111 ms | 4.187 ms |
| MongoDB 8.0.38 | E4 point read | 500/s | 0.44 ms | 0.59 ms | 0.234 ms | 0.145 ms | 0.388 ms |

## 4. Storage Footprints (Small Events & Snapshots)

Measured on small benchmark events after `cost-1` settled (100,000 accounts, ~1M events):

| Store | Event log (bytes/event) | Event indexes (bytes/event) | Snapshot (bytes/snapshot) | Notes |
| --- | ---: | ---: | ---: | --- |
| PostgreSQL 17 | **645.8 B** (table + indexes) | 160.7 B | **370.7 B** (idx 90.2 B) | `wow_log__transfer__account`: 675.5 MB for 1,046,001 events |
| MongoDB 8.0.38 | **632.4 B** logical / **332.3 B** on disk | 215.5 B (in on-disk total) | **373.9 B** logical / **220.2 B** on disk | WiredTiger Snappy compression (`storageSize` + `totalIndexSize`) |

## 5. Storage Calibration: Hyperdisk Balanced (10k IOPS) vs Local NVMe SSD

PostgreSQL 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `pool=10`) comparing attached GCP **Hyperdisk Balanced** (`200 GiB, 10,000 IOPS, 500 MB/s` on `c3-standard-8`) against **Local NVMe SSD** (`2×375 GiB RAID-0` on `c3-standard-8-lssd`):

| Storage | Scenario | Rate | p50 | p99 | Mean `wal_sync` | CPU/op | WAL B/op | Burst Peak |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Local NVMe SSD | E1 write | 4,000/s | 1.69–1.72 ms | 8.64–10.24 ms | **0.156 ms** | 1.253–1.269 ms | 1,239–1,255 | 17,375/s |
| Hyperdisk Balanced | E1 write | 4,000/s | **2.69–2.70 ms** (+0.99 ms mean; +1.01 ms committed run) | 8.10–8.45 ms | **0.645 ms** | 1.078–1.080 ms | 1,223–1,251 | **17,894/s** |
| Local NVMe SSD | E3 saga | 1,500/s | 3.84–3.90 ms | 21.76–23.55 ms | **0.187 ms** | 3.001–3.039 ms | 4,353–4,510 | 6,461/s |
| Hyperdisk Balanced | E3 saga | 1,500/s | **5.73 ms** (+1.86 ms mean; +1.89 ms committed run) | 18.05–19.07 ms | **0.657 ms** | 2.723–2.728 ms | 4,385–4,471 | **6,307/s** |

> The WAL bytes per operation were divided by the count of operations the harness then used, which ran over a longer span than the counters were read over, so they read up to about 11% high. The next run corrects them; the raw results hold no read spans, so no corrected figure can be given without one.

Hyperdisk Balanced adds `+0.49 ms` per `wal_sync`, translating directly into `+0.99 ms` on E1 p50 (`+1.01 ms` on the committed single run) and `+1.86 ms` on E3 p50 (`+1.89 ms` on the committed single run) while matching Local NVMe burst ceilings through group commit. *(The table above reports 2-repeat ranges from the calibration campaign; [`gcp-capacity/hyperdisk/`](gcp-capacity/hyperdisk/) commits one representative clean run per case, which `headline.json` quotes.)*

## 6. Three-Node Cluster Steady vs SIGTERM Handover (`e5` & `e5-2`)

Three `c3-standard-8` Wow nodes over VPC, round-robin load, 45 s measured window (after 15 s warm-up); in handover runs, node 2 receives `SIGTERM` 15 s into the measured phase and restarts 15 s later (2 repeats each, 0 weak seconds across all 32 runs):

| Store | Scenario | Rate | Run | p50 | p99 | Worst-second p99 | Failed / Sent |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | E1 | 150/s | steady | 1.77–2.83 ms | 2.33–4.80 ms | 5.25–35.58 ms | 0 / 6,750 |
| PostgreSQL 17 | E1 | 150/s | handover | 1.76–1.78 ms | 9.09–9.47 ms | 366.59–491.52 ms | **0 / 6,750** |
| PostgreSQL 17 | E3 | 50/s | steady | 4.96–5.66 ms | 7.65–9.02 ms | 9.65–31.33 ms | 0 / 2,250 |
| PostgreSQL 17 | E3 | 50/s | handover | 3.66–3.82 ms | 80.89–163.84 ms | 768.71–937.52 ms | **0 / 2,250** |
| PostgreSQL 17 | E1 | 3,000/s | steady | 1.61–1.65 ms | 4.25–8.32 ms | 30.08–38.91 ms | 0 / 135,000 |
| PostgreSQL 17 | E1 | 3,000/s | handover | 1.65–1.66 ms | 1,744.9–1,974.3 ms | 2,244.6 ms | **0–1 / 135,000** (99.999%) |
| PostgreSQL 17 | E3 | 1,000/s | steady | 3.21 ms | 11.46–11.78 ms | 87.55–100.86 ms | 0 / 45,000 |
| PostgreSQL 17 | E3 | 1,000/s | handover | 3.21–3.23 ms | 1,261.6–1,343.5 ms | 1,876.0–2,113.5 ms | **0–1 / 45,000** (99.998%) |
| MongoDB 8.0.38 | E1 | 150/s | steady | 2.03–2.51 ms | 3.04–4.89 ms | 27.39–33.79 ms | 0 / 6,750 |
| MongoDB 8.0.38 | E1 | 150/s | handover | 2.14–2.25 ms | 9.60–10.75 ms | 260.10–321.54 ms | **0 / 6,750** |
| MongoDB 8.0.38 | E3 | 50/s | steady | 5.50–5.89 ms | 9.21–9.41 ms | 47.84–52.42 ms | 0 / 2,250 |
| MongoDB 8.0.38 | E3 | 50/s | handover | 4.64–4.74 ms | 84.99–180.22 ms | 616.50–793.51 ms | **0 / 2,250** |
| MongoDB 8.0.38 | E1 | 2,000/s | steady | 2.22 ms | 5.34–5.60 ms | 41.22–50.43 ms | 0 / 90,000 |
| MongoDB 8.0.38 | E1 | 2,000/s | handover | 2.30–2.37 ms | 577.5–794.6 ms | 1,122.3–1,310.7 ms | **0 / 90,000** (100%) |
| MongoDB 8.0.38 | E3 | 750/s | steady | 4.86 ms | 9.34–10.94 ms | 41.22–80.90 ms | 0 / 33,750 |
| MongoDB 8.0.38 | E3 | 750/s | handover | 5.09 ms | 577.5–2,719.7 ms | 1,212.4–3,833.9 ms | **0–1 / 33,750** (99.997%) |

Each single failure on the production-rate handover repeats was an `EOFException` on a socket to the stopping node; zero saga waits timed out across all 32 runs.

## 7. Ecosystem Suites (Phase 3C: Subscriptions, Elasticsearch 9.2.6 Sink, ClickHouse 25.3 Sink)

### Subscription framework overhead (`:benchmark-subscriptions-server`, E1 @ 4,000/s, palindromic `0,1,2,4,8,8,4,2,1,0`)

| Projections | Node CPU (ms/op) | PG CPU (ms/op) | Alloc (KB/op) | p50 | p99 | Failed |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 | 0.885–0.892 | 0.379–0.386 | 110.9–111.8 | 1.71–1.74 ms | 9.34–12.03 ms | 0 |
| 1 | 0.895–0.897 | 0.382–0.383 | 113.7–114.4 | 1.74–1.76 ms | 12.22 ms | 0 |
| 2 | 0.902–0.903 | 0.381–0.382 | 117.8–118.4 | 1.72–1.73 ms | 11.07–11.39 ms | 0 |
| 4 | 0.917–0.924 | 0.378–0.380 | 124.2–124.5 | 1.73–1.74 ms | 12.22–12.61 ms | 0 |
| 8 | 0.970–0.976 | 0.373–0.376 | 138.2–138.8 | 1.75–1.78 ms | 12.74–14.34 ms | 0 |

Linear slope per added projection: **+10.6 µs/op** (`+0.0106 ms/op`) node CPU, **+3.06 KB/op** allocation, and **~0.000 ms/op** PostgreSQL CPU delta (all subscriptions share one tail read of the log).

### Elasticsearch 9.2.6 Event Sink (`:benchmark-search-server`, PG 17 + ES 9.2.6 on dedicated `c3-standard-8-lssd`)

| Rate | Failed | p50 | p99 | Node cores | PG CPU | ES CPU | Lag at end |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000/s | 0 | 1.02 ms | 1.26 ms | 1.59 c | 40.6% | 35.9% | 0 |
| 2,500/s | 0 | 1.07 ms | 4.48 ms | 3.21 c | 106.0% | 32.2% | 0 |
| 4,000/s | 0 | 1.78 ms | 15.30 ms | 3.83 c | 153.9% | 30.8% | 0 |
| 6,000/s | 0 | 2.29 ms | 22.14 ms | 4.28 c | 156.7% | 31.9% | 0 |
| 8,000/s | 0 | 3.04 ms | 116.74 ms | 4.74 c | 152.8% | 34.8% | 0 |

- **Burst saturation:** **13,802.2/s** at `c=1,024`.
- **Adaptive `_bulk` batching:** ES CPU stayed flat at **30.8–35.9%** from 1k/s to 8k/s with 0 lag at run end.
- **On-disk footprint:** `wow_events__transfer__account--1` held `573.8 MB` across `2,703,425` commits (**212.2 B/commit**; `5,406,850` indexed docs).

### ClickHouse 25.3 Event Sink, ZSTD+Delta Storage & `access-dataset-ch` ABBA

| Rate | Failed | p50 | p99 | Node cores | PG CPU | ClickHouse CPU | Lag at end |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000/s | 0 | 1.02 ms | 1.38 ms | 1.14 c | 37.2% | 10.5% | 0 |
| 2,500/s | 0 | 1.05 ms | 2.83 ms | 2.79 c | 101.8% | 21.1% | 0 |
| 4,000/s | 0 | 1.75 ms | 8.58 ms | 3.63 c | 153.9% | 28.8% | 0 |
| 6,000/s | 0 | 2.30 ms | 18.94 ms | 4.21 c | 156.1% | 45.1% | 0 |
| 8,000/s | 0 | 3.15 ms | 90.11 ms | 4.75 c | 160.9% | 60.5% | 0 |

- **Burst saturation:** **15,867.3/s** at `c=1,024` (`2,704,324` rows).
- **ZSTD+Delta on-disk compression:**
  - `transfer__account__state_events`: `111.5 MB` on disk vs `1,048.7 MB` uncompressed — **41.2 B/row** (**9.41×** compression).
  - `transfer__account__events`: `101.0 MB` on disk vs `437.7 MB` uncompressed — **37.4 B/row** (**4.33×** compression).
  - `transfer__account__state`: `8.4 MB` on disk vs `54.8 MB` uncompressed — **48.4 B/row** (**6.52×** compression).
- **`access-dataset-ch` ABBA** (`2,400` queries across `claims-1 / dataset-1 / dataset-2 / claims-2`, 0 non-200):

| Query | Claims p50 (`r1` / `r2`) | Dataset p50 (`r1` / `r2`) | Dataset ÷ Claims |
| --- | ---: | ---: | ---: |
| `list` | 23.73 / 24.81 ms | 53.59 / 54.04 ms | **2.22×** |
| `count` | 6.07 / 6.44 ms | 25.30 / 25.25 ms | **4.04×** |
| `aggregate` | 11.85 / 12.59 ms | 45.02 / 45.95 ms | **3.72×** |
