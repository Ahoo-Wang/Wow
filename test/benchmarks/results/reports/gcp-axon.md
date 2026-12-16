# GCP Multi-VM Comparison: Wow 10.x vs Axon Framework 4.13.2

Measured on 2026-12-15 on dedicated GCP C3 virtual machines (`T4` topology: `1×c3-highcpu-22` load generator, `1×c3-standard-8` app server, `1×c3-standard-8-lssd` PostgreSQL 17 with 2×375 GiB Local NVMe RAID-0, `us-central1-a`, ~0.22 ms VPC RTT), in the **clean** measurement mode, commit `fdbd9dd709` (`main`). Structured suite data and generated headlines are in [`gcp-axon/`](gcp-axon/).

## Method & Parity

- **Strict W A A W ordering:** every case ran fresh PostgreSQL 17 containers in alternating `w1 → a1 → a2 → w2` order (28 saturation sweeps, 16 open-loop runs, 8 `inspect.sql` checks, 44 `startup.json` records).
- **Identical runtime:** JDK `25.0.5.1+2`, `-Xms4g -Xmx4g -XX:+UseG1GC`, 100,000 seeded and primed accounts, 10 s command timeout, PostgreSQL `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`.
- **Fair configuration:** Wow ran with `--wow.transport=none` (`--no-bus`, since Axon publishes no Kafka events); Axon 4.13.2 (`axon-bom` 4.13.3, Spring Boot 3.5.16) ran with JDBC event & token stores, a 16-segment tracking processor, strong-reference `BoundedCache`, and snapshotting every 100 events. Both used Spring Boot's default `pool=10`, plus dedicated `pool=32` runs.
- **Correctness:** `inspect.sql` verified exact balance and event conservation on all 8 open-loop sessions (`Prepared == AmountLocked == AmountEntered == Confirmed`, `AccountOpened == 100,000`; exact `1,019,001` events across all four `same-rate` sessions).

## 1. Saturation Sweeps (W A A W, `1..4,096`)

| Case | Pool | Wow Peak (`w1` / `w2`) | Axon Peak (`a1` / `a2`) | Wow ÷ Axon Peak | A/A Band | Verdict | Wow ÷ Axon Sustainable |
| --- | ---: | ---: | ---: | ---: | ---: | --- | ---: |
| E1 uniform | 10 | 27,510.6 / 27,777.3/s | 13,313.8 / 13,607.4/s | **2.02–2.09×** | ±2.2% | wow higher | **2.07–2.10×** |
| E3 uniform | 10 | 7,669.5 / 7,761.4/s | 3,562.2 / 3,503.8/s | **2.15–2.22×** | ±1.7% | wow higher | **2.15–2.22×** |
| E1 uniform | 32 | 27,245.4 / 27,130.1/s | 22,718.5 / 22,408.1/s | **1.19–1.22×** | ±1.4% | wow higher | **1.19–1.22×** |
| E3 uniform | 32 | 7,909.3 / 7,491.4/s | 5,459.4 / 5,203.7/s | **1.37–1.52×** | ±5.6% | wow higher | **1.37–1.52×** |
| E1 Zipf | 10 | 20,278.6 / 20,679.8/s | 10,924.8 / 10,729.5/s | **≥ 1.86–1.93×** | ±2.0% | wow higher | **1.60–1.71×** |
| E1 hot (1-key) | 10 | 22,204.8 / 22,550.5/s | 4,529.5 / 4,490.4/s | **≥ 4.90–5.02×** | ±1.6% | wow higher | **2.98–3.04×** |
| E3 Zipf | 10 | 2,508.7 / 2,662.0/s | 2,657.2 / 2,806.4/s | **~0.89–1.00×** | ±6.1% | undetermined | **0.82–0.83×** (axon higher) |

*Reference row — Wow with Kafka publishing enabled (`T1` PG 17, same commit `fdbd9dd709` and hardware, [`gcp-snapshot`](gcp-snapshot.md)):* `pool=10` E1 **16,642–17,375/s**, E3 **6,461–6,601/s**; `pool=32` E1 **19,973–20,135/s**, E3 **6,670–6,789/s**. *(The higher `39.9k/s` single-node PG+Kafka figure in `gcp-snapshot`'s `T2-Scale` section ran on a 22-vCPU `c3-standard-22-lssd` store with `pool=32` and a newer build, `69fa8a295d`, carrying Wave 3/4 engine optimizations — not on this 8-vCPU `fdbd9dd709` baseline.)*

## 2. Open-Loop `same-rate` and `own-share` (`pool=10`, 45 s Measured)

| Mode | Arm | Scenario | Rate | Failed | p50 | p99 | Node (ms/op) | PG (ms/op) | Alloc (KB/op) | WAL (B/op) |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `same-rate` | Wow | E1 | 6,650/s | 0 | 2.35 ms | 39.2–43.0 ms | 0.540–0.541 | 0.237–0.240 | 79.9–80.1 | 1,215–1,223 |
| `same-rate` | Axon | E1 | 6,650/s | 0 | **0.69–0.70 ms** | **12.0–12.9 ms** | **0.374–0.383** | **0.203–0.204** | 86.4–86.6 | 730 |
| `same-rate` | Wow | E3 | 1,750/s | 0 | 4.19–4.25 ms | 27.1–28.9 ms | 1.523–1.526 | 0.905–0.908 | **219.6–220.3** | 4,389–4,390 |
| `same-rate` | Axon | E3 | 1,750/s | 0 | **1.85–1.90 ms** | **18.4–25.0 ms** | **1.021–1.044** | **0.849–0.904** | 283.0–283.1 | 3,532–3,544 |
| `own-share` | Wow | E1 | **13,739–13,895/s** | 0.04–0.08% | 4.99–5.12 ms | 191.5–206.9 ms | **0.345–0.351** | **0.126–0.127** | **69.9–70.9** | 1,179–1,182 |
| `own-share` | Axon | E1 | 6,600–6,650/s | 0 | 0.70 ms | 14.9–15.7 ms | 0.374–0.382 | 0.203 | 86.7 | 727–733 |
| `own-share` | Wow | E3 | **3,850–3,900/s** | 0 | 8.57 ms | 102.4–165.9 ms | **0.908–0.921** | **0.442–0.452** | **180.8–182.4** | 4,198–4,212 |
| `own-share` | Axon | E3 | 1,750–1,800/s | 0 | 1.88–1.90 ms | 21.9–22.1 ms | 1.029–1.055 | 0.840–0.848 | 282.7–282.8 | 3,536–3,541 |

**Key trade-off:** At Axon's low `same-rate` (`6,650/s` E1, `1,750/s` E3), Axon's synchronous direct-commit path achieves lower p50 (`0.70 ms` vs `2.35 ms` E1; `1.88 ms` vs `4.22 ms` E3), while Wow allocates less per operation (`-8%` E1, `-22%` E3). At each framework's `own-share` (~50% of its own peak), Wow sustains **2.08–2.18×** the rate with **-37% to -47% less PostgreSQL CPU/op** and **-19% to -36% less allocation/op** due to cross-partition batch committing.

## 3. Startup & Storage Footprint (`-Xms4g -Xmx4g`, `same-rate` 1,019,001 Events)

| Metric | Wow 10.x (`--no-bus`) | Axon Framework 4.13.2 |
| --- | ---: | ---: |
| Startup `readyMs` (median, `n=18`/arm; `peak-e1` pair) | 4,769 ms (`4,869–4,873 ms`) | 2,387 ms (`2,385–2,598 ms`) |
| Resident memory at ready (`-Xms4g -Xmx4g`) | 542.8 MB (`528–555 MB`) | 410.2 MB (`402–412 MB`) |
| Event table bytes / event (indexes included) | **582.8 B** (idx 151.2 B) | **485.8 B** (idx 157.0 B) |
| Snapshot table bytes / snapshot (100k snapshots) | **335.2 B** (idx 70.4 B) | 0 snapshots |
