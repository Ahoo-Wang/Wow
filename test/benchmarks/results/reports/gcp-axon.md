# GCP Multi-VM Comparison: Wow 10.x vs Axon Framework 4.13.2

Measured on 2026-12-16 on dedicated GCP C3 virtual machines (`T4` topology: `1×c3-highcpu-22` load generator, `1×c3-standard-8` app server, `1×c3-standard-8-lssd` PostgreSQL 17 with 2×375 GiB Local NVMe RAID-0, `us-central1-a`, ~0.20 ms VPC RTT), in the **clean** measurement mode, commit `826f205a09` (`main`, PR #9644 Wave 5). Structured suite data and generated headlines are in [`gcp-axon/`](gcp-axon/).

## Method & Parity

- **Strict W A A W ordering:** every case ran fresh PostgreSQL 17 containers in alternating `w1 → a1 → a2 → w2` order (28 saturation sweeps, 16 open-loop runs, 8 `inspect.sql` checks, 36 startup records).
- **Identical runtime & client settings:** JDK `25.0.5.1+2`, `-Xms4g -Xmx4g -XX:+UseG1GC`, 100,000 seeded and primed accounts, 10 s command timeout, symmetric `--http-clients=24` on both arms, PostgreSQL `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`.
- **Fair configuration:** Wow ran with `--wow.transport=none` (`--no-bus`, since Axon publishes no Kafka events) and verified direct Reactor Netty `FastCommandHandler` ingress across all 19 Wow launches (the 18 measured `w1`/`w2` sessions—yielding 36 startup records across both arms—plus the initial cluster-up activation check); Axon 4.13.2 (`axon-bom` 4.13.3, Spring Boot 3.5.16) served its routes with WebFlux, so only Wow bypassed WebFlux. The ratios below include that difference and the one between the two servers' Spring Boot, Reactor and Netty versions (Wow ran on Spring Boot 4.2.0); the share of neither was measured. Axon ran with JDBC event & token stores, a 16-segment tracking processor, strong-reference `BoundedCache`, and snapshotting every 100 events. Both used Spring Boot's default `pool=10`, plus dedicated `pool=32` runs.
- **Correctness:** `inspect.sql` verified exact balance and event conservation on all 8 open-loop sessions (`Prepared == AmountLocked == AmountEntered == Confirmed`, `AccountOpened == 100,000`; exact `1,034,001` events across all four `same-rate` sessions, with `0` failed requests across all 16 open-loop runs).

## 1. Saturation Sweeps (W A A W, `1..4,096`)

| Case | Pool | Wow Peak (`w1` / `w2`) | Axon Peak (`a1` / `a2`) | Wow ÷ Axon Peak | A/A Band | Verdict | Wow ÷ Axon Sustainable |
| --- | ---: | ---: | ---: | ---: | ---: | --- | ---: |
| E1 uniform | 10 | 30,113.8 / 28,704.6/s | 13,598.9 / 13,287.7/s | **2.11–2.27×** | ±4.9% | wow higher | **2.11–2.28×** |
| E3 uniform | 10 | 8,688.7 / 8,652.3/s | 3,618.9 / 3,638.2/s | **2.38–2.40×** | ±0.5% | wow higher | **2.39–2.44×** |
| E1 uniform | 32 | 56,444.7 / 52,289.8/s | 22,340.2 / 22,919.9/s | **2.28–2.53×** | ±7.9% | wow higher | **2.28–2.53×** |
| E3 uniform | 32 | 17,400.3 / 17,503.7/s | 5,456.0 / 5,554.1/s | **3.13–3.21×** | ±1.8% | wow higher | **3.01–3.12×** |
| E1 Zipf | 10 | 26,249.1 / 25,132.1/s | 11,194.5 / 11,443.8/s | **≥ 2.20–2.34×** | ±4.4% | wow higher | **2.01–2.06×** |
| E1 hot (1-key) | 10 | 29,128.8 / 29,918.6/s | 4,724.8 / 4,605.9/s | **≥ 6.17–6.50×** | ±2.7% | wow higher | **3.35–3.43×** |
| E3 Zipf | 10 | 2,957.2 / 3,015.2/s | 2,799.7 / 2,806.0/s | **≥ 1.05–1.08×** | ±2.0% | wow higher | **0.88–0.98×** (level) |

*Reference row — Wow with Kafka publishing enabled ([`gcp-snapshot`](gcp-snapshot.md)):* on the same Wave 5 commit `826f205a09` against the same 8-vCPU `c3-standard-8-lssd` PostgreSQL 17 store + KRaft Kafka, single-node Wow reaches **28,784.5/s** E1 and **8,685.9/s** E3 at `pool=10`, and **47,871.0/s** E1 and **16,650.5/s** E3 at `pool=32`; against the 22-vCPU `c3-standard-22-lssd` store (`T2-Scale` 1N, `pool=32`, Kafka enabled), it reaches **50,259.2/s** E1 and **17,484.6/s** E3.

## 2. Open-Loop `same-rate` and `own-share` (`pool=10`, 45 s Measured)

| Mode | Arm | Scenario | Rate | Failed | p50 | p99 | Node (ms/op) | PG (ms/op) | Alloc (KB/op) | WAL (B/op) |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `same-rate` | Wow | E1 | 6,700/s | 0 | 1.77–1.85 ms | 22.5–24.8 ms | 0.377–0.399 | 0.267–0.271 | **39.4–39.5** | 1,233 |
| `same-rate` | Axon | E1 | 6,700/s | 0 | **0.64–0.67 ms** | 17.0–151.6 ms | 0.377–0.419 | **0.194–0.197** | 85.6–86.3 | 729–743 |
| `same-rate` | Wow | E3 | 1,800/s | 0 | 3.62–3.65 ms | 24.8–25.6 ms | 1.250–1.258 | 0.963–0.967 | **128.0–129.0** | 4,448–4,451 |
| `same-rate` | Axon | E3 | 1,800/s | 0 | **1.81–1.82 ms** | 19.3–153.6 ms | **1.029–1.167** | **0.819–0.885** | 278.9–282.0 | 3,413–3,432 |
| `own-share` | Wow | E1 | **14,350–15,050/s** | 0 | 3.71–4.05 ms | 80.9–85.5 ms | **0.219–0.230** | **0.139–0.144** | **36.5–36.6** | 1,190–1,198 |
| `own-share` | Axon | E1 | 6,600–6,800/s | 0 | 0.65–0.68 ms | 13.4–16.3 ms | 0.369–0.382 | 0.198–0.206 | 86.1–86.5 | 742 |
| `own-share` | Wow | E3 | **4,350/s** | 0 | 8.45–8.77 ms | 113.2–141.3 ms | **0.631–0.643** | **0.464–0.470** | **118.2–118.3** | 4,249–4,265 |
| `own-share` | Axon | E3 | 1,800/s | 0 | 1.95–1.97 ms | 21.8–25.1 ms | 1.024–1.090 | 0.881–0.904 | 278.9–282.7 | 3,456–3,464 |

> The allocation and WAL bytes per operation were divided by the count of operations the harness then used, over a longer span than the counters were read over, so each reads up to about 11% high. Both arms were measured alike, so their ratios hold; the next run corrects the figures.

**Key trade-off:** At Axon's low `same-rate` (`6,700/s` E1, `1,800/s` E3), Axon's synchronous direct-commit path achieves lower p50 (`0.64–0.67 ms` vs `1.77–1.85 ms` E1; `1.81–1.82 ms` vs `3.62–3.65 ms` E3), while Wow matches Axon's E1 node CPU (`0.377–0.399` vs `0.377–0.419 ms/op`) and allocates **54% less per operation** (`39.5` vs `86.0 KB/op` E1; `128.5` vs `280.5 KB/op` E3). At each framework's `own-share` (~50% of its own peak), Wow sustains **2.19–2.42×** the rate with `0` failed requests, **40% less app CPU/op**, **30–48% less PostgreSQL CPU/op**, and **58% less allocation/op**. No run separated the causes: how much of this comes from Wow answering commands ahead of WebFlux, which Axon did not, how much from its cross-partition `UNNEST` batch commits, and how much from the two servers' Spring Boot, Reactor and Netty versions was not measured.

## 3. Startup & Storage Footprint (`-Xms4g -Xmx4g`, `same-rate` 1,034,001 Events)

| Metric | Wow 10.x (`--no-bus`) | Axon Framework 4.13.2 |
| --- | ---: | ---: |
| Startup `readyMs` (median, `n=18`/arm; `peak-e1` pair) | 4,866 ms (`4,856–4,866 ms`) | 2,590 ms (`2,582–3,062 ms`) |
| Resident memory at ready (`-Xms4g -Xmx4g`) | 540.1 MB (`540–545 MB`) | 410.5 MB (`408–415 MB`) |
| Event table bytes / event (indexes included) | **591.1 B** (idx 159.5 B) | **479.0 B** (idx 150.1 B) |
| Snapshot table bytes / snapshot (100k snapshots) | **385.2 B** (idx 91.6 B) | 0 snapshots |
