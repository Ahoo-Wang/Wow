# GCP Multi-VM Production VPC Benchmark Cluster (Track B)

Ephemeral, colocated multi-VM topology on GCP inside the existing `wow-ci-vpc` (`us-central1-c`) for measuring Wow 10.x in a true distributed production layout — zero CPU contention between the load generator, application nodes, database, and Kafka.

## Architecture

| Role | Default Machine | Storage | Purpose |
| --- | --- | --- | --- |
| `wow-bench-load` | `c3-standard-8` (8 vCPU, 32 GiB) | `pd-balanced` | Dedicated `:benchmark-load` generator (Temurin JDK 25) |
| `wow-bench-app-1..N` | `c3-standard-8` × 1–3 | `pd-balanced` | Dedicated `:benchmark-server` (or Axon 4) nodes over VPC (`:18080`, `:19090`) |
| `wow-bench-store` | `c3-standard-8-lssd` (8 vCPU, 32 GiB) | **750 GiB Local NVMe SSD** | Dedicated PostgreSQL 17 or MongoDB 8 (`100k+ IOPS`, `<0.1ms fsync`) |
| `wow-bench-bus` *(optional)* | `c3-standard-8-lssd` (8 vCPU, 32 GiB) | **750 GiB Local NVMe SSD** | Dedicated KRaft Kafka 7.4 broker |

- **Quota Isolation**: Uses the `C3` (Intel Sapphire Rapids) regional CPU quota (`C3_CPUS`), keeping Track B completely isolated from the `C3D` pool used by CI and Track A runners.

- **Network**: Compact Placement Policy (`COLLOCATED` in `us-central1-a`, `<0.2ms` RTT, 10–32 Gbps VPC NIC).
- **Security**: Zero `0.0.0.0/0` ingress rules. App/DB/Kafka ports are reachable strictly between VMs tagged `wow-bench-cluster`; admin access is exclusively via Google IAP SSH (`35.235.240.0/20`).
- **Billing Safety**: Every VM carries `max_run_duration` (default `10800s` = 3 hours) + `instance_termination_action = "DELETE"`, so forgotten clusters auto-delete automatically.

## Quickstart

```bash
cp .github/gcp-ci/bench-cluster/terraform.tfvars.example .github/gcp-ci/bench-cluster/terraform.tfvars

# 1. Spin up a 3-node Wow cluster on PostgreSQL + Kafka (all colocated on GCP)
.github/gcp-ci/bench-cluster/cluster-bench.sh up --nodes=3 --backend=postgres --heap=4g

# 2. Find true multi-VM production saturation ceiling
.github/gcp-ci/bench-cluster/cluster-bench.sh saturate \
  --scenario=E1 --accounts=100000 --max-concurrency=4096 --sweep --prime --label=e1-pg-3node

# 3. Measure steady-state open-loop latency at target rate (reusing seeded data)
.github/gcp-ci/bench-cluster/cluster-bench.sh run \
  --scenario=E1 --accounts=100000 --rate=5000 --warm-up=30 --measure=60 --skip-seed --label=e1-pg-5k

# 4. Tear down immediately when done (always run to stop billing)
.github/gcp-ci/bench-cluster/cluster-bench.sh down
```

### Estimated On-Demand Cost (`us-central1`)

- **Single-node `--no-bus` (3 VMs: load + app + store)**: ~\$1.15/hr
- **3-node cluster with Kafka (6 VMs: load + 3×app + store + bus)**: ~\$2.30/hr (a 2-hour GA benchmark session costs ~\$4.60).
