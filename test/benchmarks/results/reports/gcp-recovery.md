# GCP Multi-VM Cluster Recovery & Handover Report

Measured on 2026-12-15 on dedicated GCP C3 virtual machines (`3 × c3-standard-8` Wow nodes, `1 × c3-standard-8-lssd` store, `1 × c3-standard-8-lssd` Kafka, `1 × c3-highcpu-22` load generator, `us-central1-a`, ~0.22 ms VPC RTT), in the **clean** measurement mode, on commit `fdbd9dd709` (`main`), JDK `25.0.5.1+2`. Structured inputs and generated headline figures are in [`gcp-recovery/`](gcp-recovery/).

Historical before/after fix-verification pairs from November 2026 (issues #6379, #6407, #6412, #6424, and the migration rehearsal catch-up bound) remain preserved in git history (`1e79800e1f` / `fdbd9dd709`).

## 1. Lost Leases Recovery (3-Node MongoDB 8.0.38, 20.1 s Store Pause × 3 Rounds)

With live mixed traffic (`500/s` E1 + reads) running across 3 Wow nodes owning 64 partitions, the MongoDB container on `store-1` is paused (`docker pause`) for **20.1 s** — longer than the lease TTL so all three nodes lose all 64 partition leases — and then unpaused (`docker unpause`):

| Round | Pause duration | All 64 leases re-acquired (after unpause) | Live serving resumed (after unpause) | Post-recovery tail (10 s) | Active leases at end |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 20.12 s | **1.20 s** (`1,196 ms`) | **1.81 s** (`1,805 ms`) | 500/500 ok/s, max p99 4.4 ms | 64 of 64 (21 / 18 / 25) |
| 2 | 20.12 s | **1.44 s** (`1,437 ms`) | **2.04 s** (`2,042 ms`) | 500/500 ok/s, max p99 4.5 ms | 64 of 64 (21 / 18 / 25) |
| 3 | 20.12 s | **1.44 s** (`1,444 ms`) | **2.07 s** (`2,072 ms`) | 500/500 ok/s, max p99 15.0 ms | 64 of 64 (21 / 18 / 25) |

All **64 of 64 leases** re-acquired cleanly in **1.20–1.44 s** across all three rounds, and live serving returned to 100% (`500/500 ok/s`) within **1.81–2.07 s** of the store unpausing.

## 2. Planned `SIGTERM` Handover (3-Node PostgreSQL 17 & MongoDB 8.0.38)

With 3 dedicated-VM Wow nodes serving round-robin traffic (45 s measured after 15 s warm-up), node 2 is gracefully stopped (`SIGTERM`) 15 s into the measured phase, hands its partitions off to nodes 1 and 3, and restarts 15 s later (2 repeats per case):

| Store | Scenario | Rate | Commands / round | Failed waits per round | p50 | p99 | Worst-second p99 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | E3 saga | 50/s | 2,250 | **0, 0** | 3.66–3.82 ms | 80.9–163.8 ms | 768.7–937.5 ms |
| MongoDB 8.0.38 | E3 saga | 50/s | 2,250 | **0, 0** | 4.64–4.74 ms | 85.0–180.2 ms | 616.5–793.5 ms |
| PostgreSQL 17 | E1 write | 3,000/s | 135,000 | **0, 1** (99.999% ok) | 1.65–1.66 ms | 1,744.9–1,974.3 ms | 2,244.6 ms |
| PostgreSQL 17 | E3 saga | 1,000/s | 45,000 | **1, 0** (99.998% ok) | 3.21–3.23 ms | 1,261.6–1,343.5 ms | 1,876.0–2,113.5 ms |
| MongoDB 8.0.38 | E1 write | 2,000/s | 90,000 | **0, 0** (100% ok) | 2.30–2.37 ms | 577.5–794.6 ms | 1,122.3–1,310.7 ms |
| MongoDB 8.0.38 | E3 saga | 750/s | 33,750 | **1, 0** (99.997% ok) | 5.09 ms | 577.5–2,719.7 ms | 1,212.4–3,833.9 ms |

Unlike earlier pre-fix builds on MongoDB that saw 1–15 timed-out saga waits per round, the measured build (`fdbd9dd709`) recorded **zero timed-out saga waits** on both PostgreSQL and MongoDB across light and production rates (the three single-request failures at 750–3,000/s were `EOFException`s on the closing socket of the stopped node).
