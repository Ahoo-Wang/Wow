# GCP C3 Multi-VM Distributed HA Benchmark Report

Decoupled single-zone distributed high-availability measurements on dedicated GCP C3 VMs (commit `fdbd9dd709`, `clean` mode, JDK `25.0.5.1+2`). Each axis changes **one** replication layer at a time while holding the other layers fixed against the same-build `fdbd9dd709` 3-node multi-VM baselines (recorded in the baseline rows below; [`gcp-snapshot.md`](gcp-snapshot.md) has since been refreshed to `826f205a09`) and Phase 1C calibration.

## Setup

| Parameter | Value |
| --- | --- |
| Build | `fdbd9dd7095b1ccfa039299a4694c80e8960a296` (`clean` mode, `anomalies=[]`) |
| JDK | `OpenJDK Runtime Environment Temurin-25.0.5.1+2 (build 25.0.5.1+2-LTS)` |
| Placement | Single-zone VPC, `us-central1-a` (collocated, mean VPC RTT `0.22 ms`: `0.201–0.243 ms`) |
| Load generator | 1 × `c3-highcpu-22` (22 vCPU, 43 GB, `--http-clients=4 --in-flight-per-target=8192`, max `3.1/22` cores used) |
| Wow app cluster | 3 × `c3-standard-8` (8 vCPU, 31 GB, `-Xms4g -Xmx4g -XX:+UseG1GC`, `pool=10` on PostgreSQL, 100k primed accounts) |
| Store & bus VMs | `c3-standard-8-lssd` (8 vCPU, 31 GB, 2×375 GiB Local NVMe RAID-0, Docker 29.1.3) |
| Open-loop window | 15 s warm-up + 45 s measured (`×2` clean repeats per rate, `0` failed across all 14 open-loop runs) |
| Machine count | Axis 1 (Kafka RF=3): 8 VMs (78 vCPU) · Axis 2 (Mongo 3-member RS): 8 VMs (78 vCPU) · Axis 3 (PG Sync Standby): 7 VMs (70 vCPU) |

> **Scope note:** All three axes ran in single-zone collocated VPC (`us-central1-a`, ~0.22 ms RTT). Cross-zone multi-AZ latency taxes (`us-central1-{a,b,c}`) were not measured in this campaign.

---

## Axis 1 — Kafka Bus Replication (1-Broker vs 3-Broker KRaft `RF=3, min.ISR=2`)

**Fixed layers:** 3 Wow app nodes + 1 PostgreSQL 17 VM (`pool=10`, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`).
**Varied layer:** 1-broker KRaft Kafka (`RF=1`) vs 3-broker KRaft Kafka (`RF=3`, `min.insync.replicas=2`, `acks=all`).

**Live verification (`kafka-rf3-proof.txt`):** 3 online brokers (`id=1,2,3`); topic `wow.transfer.account.state` verified with `PartitionCount=64`, `ReplicationFactor=3`, `min.insync.replicas=2`, and `Isr: 1,2,3` on all 64 partitions.

### Saturation & Open-Loop Comparison

| Workload | 1-Broker Kafka Baseline | 3-Broker Kafka `RF=3, min.ISR=2` | Delta |
| --- | --- | --- | --- |
| E1 Peak (0-err / ≤1% err) | `21,975.3/s` @ `c=256` (`c=1 p50 1.49–1.53 ms`) | **`23,681.6/s`** @ `c=2048` (sustain `20,659.2/s` @ `c=256`, `c=1 p50 1.46 ms`) | Parity (`+7.8%`) |
| E3 Peak (0-err / ≤1% err) | `7,855.4/s` @ `c=512` (`c=1 p50 2.98–3.33 ms`) | **`7,494.0/s`** @ `c=512` (0-err; `7,681.5/s` @ `c=2048` with 2.88% HTTP 429; sustain `7,199.3/s` @ `c=256`, `c=1 p50 2.91 ms`) | Parity |
| E1 @ 10,000/s (open-loop, 450k ok, 0 fail) | `p50 3.07–3.28 ms` (mean `3.17 ms`), `p99 23.3–72.7 ms` (mean `47.97 ms`), PG `426.3–435.3%`, Kafka `10.8–12.7%` (8 repeats) | **`p50 3.04–3.06 ms`** (mean `3.05 ms`), `p95 8.77–9.66 ms`, **`p99 24.06–30.98 ms`** (mean `27.52 ms`), app `11.68–11.74c`, PG `415.5–421.3%`, 3-broker sum `147.2–153%`, catch-up `0.65–1.66 s` | Zero command regression; broker CPU `~11% → ~150%` sum (~6%/VM) |
| E3 @ 2,500/s (open-loop, 112.5k ok, 0 fail) | — | **`p50 5.18–5.25 ms`** (mean `5.22 ms`), `p95 13.76–13.89 ms`, **`p99 27.26–27.9 ms`** (mean `27.58 ms`), app `10.08–10.4c`, PG `367–367.5%`, 3-broker sum `129.9–132.1%`, catch-up `1.64–1.65 s` | 0 failed, 4 s post-settle |

**Takeaway:** Because Wow commits commands durably to the event store and publishes to Kafka asynchronously from the committed log, enabling 3-broker `RF=3, min.ISR=2, acks=all` Kafka replication causes **zero throughput or latency regression on the command path**. Total broker CPU rises ~13× from `~11%` to `147.2–153%` across three 8-vCPU VMs (~6% per broker VM) while `PublishedStream` catch-up stays at `0.65–1.66 s`.

---

## Axis 2 — MongoDB Store HA (1-Member vs 3-Member Data-Bearing RS `w:majority`)

**Fixed layers:** 3 Wow app nodes + 1-broker KRaft Kafka (`acks=all`).
**Varied layer:** 1-member MongoDB 8.0.38 RS vs 3-member data-bearing MongoDB 8.0.38 RS (`1 PRIMARY + 2 SECONDARY`, `arbiterOnly: false`, `votes: 1`, `w:majority, j:true`).

**Live verification (`mongo-rs3-proof.json`):** `rs0` with 1 `PRIMARY` (`priority: 2`) and 2 `SECONDARY` (`priority: 1`, `arbiterOnly: false`, `votes: 1`), `defaultWriteConcern: { w: "majority", wtimeout: 0 }`. Live MongoDB `serverStatus` counters confirm `241,770–241,960` majority write-concern waits per E1@4.5k run (`wtime 0.993–0.994 ms/write`) and `237,218–238,691` waits per E3@1.25k run (`wtime 0.992–1.02 ms/write`).

### Saturation & Open-Loop Comparison

| Workload | 1-Member MongoDB 8 RS Baseline | 3-Member MongoDB 8 RS `w:majority` | Delta |
| --- | --- | --- | --- |
| E1 Peak (0-err) | `21,280.1/s` @ `c=256` (`c=1 p50 1.94–1.96 ms`) | **`23,264.1/s`** @ `c=512` (`p50 20.86 ms, p99 47.1 ms`, `c=1 p50 1.76 ms`) | Peak parity (`+9.3%`) |
| E3 Peak (0-err) | `6,551.2/s` @ `c=512` (`c=1 p50 4.22 ms`) | **`6,536.2/s`** @ `c=256` (`p50 37.38 ms, p99 74.75 ms`, `c=1 p50 3.87 ms`) | Peak parity (`-0.2%`) |
| E1 @ 4,500/s (open-loop, 202.5k ok, 0 fail) | — | **`p50 3.82 ms`**, `p95 6.94–7.04 ms`, **`p99 9.66–11.33 ms`** (mean `10.5 ms`), app `5.05–5.12c`, `mongo-1/2/3` `342.7–346 / 218.4–220.1 / 304.2–304.8%`, `wtime 0.993–0.994 ms`, catch-up `1.05 s` | 0 failed; ~1.0 ms majority wait |
| E3 @ 1,250/s (open-loop, 56.25k ok, 0 fail) | — | **`p50 7.71–7.74 ms`** (mean `7.73 ms`), `p95 11.84–11.9 ms`, **`p99 14.98–15.17 ms`** (mean `15.08 ms`), app `4.65–4.66c`, `mongo-1/2/3` `328.4 / 207.2–212.6 / 295.8–298%`, `wtime 0.992–1.02 ms`, catch-up `1.02–1.03 s` | 0 failed; ~1.0 ms majority wait |

**Takeaway:** Under single-zone 0.22 ms VPC RTT, a 3-member MongoDB 8 replica set with `w:majority, j:true` holds full saturation peak parity (`23,264.1/s` E1, `6,536.2/s` E3) through oplog group commit. At steady open-loop rates, majority replication adds `~1.0 ms` per write (`wtime`) with tight tail latency (`p99 9.66–11.33 ms` E1@4.5k, `14.98–15.17 ms` E3@1.25k) and spreads ~2.5× total store CPU across the 3 members (`mongo-1` primary ~328–346%, `mongo-2` ~207–220%, `mongo-3` ~296–305%).

---

## Axis 3 — PostgreSQL Store HA (Single PG 17 vs Primary + Synchronous Standby)

**Fixed layers:** 3 Wow app nodes (`pool=10`) + 1-broker KRaft Kafka (`acks=all`).
**Varied layer:** Single PostgreSQL 17 VM vs 2-node PostgreSQL 17 streaming Primary + Synchronous Standby (`synchronous_standby_names='standby1'`, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `sync_state='sync'`).

**Live verification (`pg-sync-proof.txt` & `pg-sync-post-proof.txt`):** `pg_stat_replication` confirmed `standby1 | streaming | sync | sync_priority=1` and `pg_is_in_recovery() = t`. Post-run verification after ~3 GB of WAL confirmed identical `sent_lsn = write_lsn = flush_lsn = replay_lsn = 0/B5511E58` (**0-byte WAL lag**).

### Saturation & Open-Loop Comparison

| Workload | Single PostgreSQL 17 Baseline | PostgreSQL 17 Primary + Sync Standby | Delta |
| --- | --- | --- | --- |
| E1 Peak (0-err) | `21,975.3/s` @ `c=256` (`c=1 p50 1.49–1.53 ms`) | **`22,732.4/s`** @ `c=256` (`p50 9.73 ms, p99 52.22 ms`, `c=1 p50 1.84 ms`) | Peak parity; `c=1 +0.33 ms` |
| E3 Peak (0-err) | `7,855.4/s` @ `c=512` (`c=1 p50 2.98–3.33 ms`) | **`7,174.9/s`** @ `c=512` (sustain `6,904.4/s` @ `c=256`, `c=1 p50 3.63 ms`) | `-8.7%` peak; `c=1 +0.5 ms` |
| E1 @ 10,000/s (open-loop, 450k ok, 0 fail) | `p50 3.07–3.28 ms` (mean `3.17 ms`), `p99 23.3–72.7 ms` (mean `47.97 ms`), PG `426.3–435.3%`, `wal_sync 0.202–0.211 ms` | **`p50 4.13–4.26 ms`** (mean `4.2 ms`), `p95 12.61–19.2 ms`, **`p99 48.38–65.02 ms`** (mean `56.7 ms`), app `10.7–10.81c`, `pg-1 383.3–388.5%`, `pg-2 23.3–23.8%`, `wal_sync 0.215–0.216 ms`, catch-up `1.66–1.67 s` | **`p50 +1.03 ms`**; standby CPU only `23.3–23.8%` |
| E1 @ 4,500/s (open-loop, 202.5k ok, 0 fail) | — | **`p50 2.06–2.08 ms`** (mean `2.07 ms`), `p95 5.15 ms`, **`p99 31.23–32.13 ms`** (mean `31.68 ms`), app `6.38–6.48c`, `pg-1 260–261.4%`, `pg-2 24.5%`, `wal_sync 0.164–0.167 ms` | 0 failed; standby CPU `24.5%` |
| E3 @ 1,500/s (open-loop, 67.5k ok, 0 fail) | — | **`p50 4.58–4.64 ms`** (mean `4.61 ms`), `p95 11.2–11.71 ms`, **`p99 39.68–46.85 ms`** (mean `43.27 ms`), app `6.59–6.61c`, `pg-1 261.7–264%`, `pg-2 23.1–23.9%`, `wal_sync 0.172–0.175 ms` | 0 failed; standby CPU `23.1–23.9%` |

**Takeaway:** Synchronous WAL replication adds `+0.33 ms` at single-client E1 (`1.84 ms` vs `1.49–1.53 ms`) and `+1.03 ms` to open-loop E1@10k/s `p50` (`4.2 ms` vs `3.17 ms`). E1 peak holds full parity (`22,732.4/s`) via WAL group commit (fewer primary `wal_sync` calls per 450k writes: ~119k vs ~152k on single PG), while E3 peak trims by `-8.7%` (`7,174.9/s` vs `7,855.4/s`) because each transfer performs sequential saga commits. Physical WAL replay on the synchronous standby consumes only **`23.1–24.5%`** CPU (out of 8 vCPU) while maintaining **0-byte WAL lag**.

---

## Structured Data

- [`gcp-ha/environment.txt`](gcp-ha/environment.txt) & [`gcp-ha/environment.json`](gcp-ha/environment.json) — cluster topology, VPC RTT, and durability metadata
- [`gcp-ha/summary.json`](gcp-ha/summary.json) — structured comparison entries for all 3 HA axes
- [`gcp-ha/headline.json`](gcp-ha/headline.json) — `wow-headline/1` figures generated by `.github/scripts/bench-headline.mjs`
