# GCP Multi-VM Production VPC Benchmark Cluster (Track B)

Ephemeral, single-zone colocated multi-VM topology on GCP inside the existing `wow-ci-vpc` (`us-central1-c`) for measuring Wow 10.x in a true distributed production layout — zero CPU contention between the load generator, application nodes, database, Kafka, and optional Elasticsearch / ClickHouse sinks.

## Architecture

| Role | Default Machine | Storage | Purpose |
| --- | --- | --- | --- |
| `wow-bench-load` | `c3-highcpu-22` (22 vCPU, 44 GiB, 23 Gbps) | `pd-balanced` | Dedicated `:benchmark-load` generator + `remote-bench.sh` VPC orchestrator (Temurin JDK 25) |
| `wow-bench-app-1..N` | `c3-standard-8` × 1–5 | `pd-balanced` | Dedicated `:benchmark-server` (or `axon`, `search`, `subscriptions`) nodes (`:18080`, `:19090`, JMX `:19999`) |
| `wow-bench-store-1..M` | `c3-standard-8-lssd` (or `c3-standard-22-lssd` / `c3-standard-8` + Hyperdisk) × 1–3 | **Local NVMe SSD RAID-0** (2×/4×375 GiB) or **Hyperdisk Balanced** (200 GiB, 10k IOPS) | PostgreSQL 17 (1-node or 2-node Sync Standby) or MongoDB 8 (1-member or 3-member RS) |
| `wow-bench-bus-1..K` *(optional, 0/1/3)* | `c3-standard-8-lssd` × 0–3 | **750 GiB Local NVMe SSD RAID-0** | Dedicated KRaft Kafka 7.4 (1-broker or 3-broker `RF=3, min.ISR=2`) |
| `wow-bench-aux` *(optional)* | `c3-standard-8-lssd` | **750 GiB Local NVMe SSD RAID-0** | Dedicated Elasticsearch 9.2.6 (`-Xmx12g`) or ClickHouse 25.3 |

- **Quota Isolation**: Uses the `C3` (Intel Sapphire Rapids) regional CPU quota (`C3_CPUS`), keeping Track B completely isolated from the `C3D` pool used by CI and Track A runners.
- **Network**: Single-zone Compact Placement Policy (`COLLOCATED` in `us-central1-c`, `<0.2ms` RTT, 10–32 Gbps VPC NIC).
- **Intra-VPC Orchestration**: `cluster-bench.sh up` injects an ephemeral Ed25519 key for local user `wowbench` across cluster VMs and uploads `remote-bench.sh` + `/opt/wow-bench/topology.json` onto `wow-bench-load`. Measurements run directly over `<0.2ms` VPC SSH `ControlMaster` and JMX RMI (`:19999`) with `benchmark-load --http-clients=4 --in-flight-per-target=8192`.
- **Security**: Zero `0.0.0.0/0` ingress rules. App, JMX, DB, Kafka, Aux, and intra-cluster SSH ports (`22, 18080, 19090, 19999, 5432, 27017-27019, 9092-9093, 29093, 8123, 9200`) are reachable strictly between VMs tagged `wow-bench-cluster`; operator access stays exclusively via Google IAP SSH (`35.235.240.0/20`) with OS Login enabled.
- **Billing Safety**: Every VM carries `max_run_duration` (default `10800s` = 3h, hard Terraform cap `14400s` = 4h) + `instance_termination_action = "DELETE"`, `wow-bench-phase` cost-attribution labels, and an auto-deleted boot disk. A Hyperdisk data volume is deleted with its VM only once `up` has got past that step, right after Terraform's apply: after an `up` that failed, run `down`.

## Quickstart

```bash
cp .github/gcp-ci/bench-cluster/terraform.tfvars.example .github/gcp-ci/bench-cluster/terraform.tfvars

# 1. Spin up a 3-node Wow cluster on PostgreSQL + Kafka (single-zone COLLOCATED in us-central1-c)
.github/gcp-ci/bench-cluster/cluster-bench.sh up \
  --nodes=3 --backend=postgres --store-nodes=1 --bus-nodes=1 --heap=4g --pool=10 --phase=phase2c

# 2. Find true multi-VM production saturation ceiling (runs from wow-bench-load via remote-bench.sh)
.github/gcp-ci/bench-cluster/cluster-bench.sh saturate \
  --scenario=E1 --accounts=100000 --max-concurrency=4096 --sweep --prime --label=e1-pg-3node

# 3. Measure steady-state open-loop latency with clean VPC JMX & remote container telemetry
.github/gcp-ci/bench-cluster/cluster-bench.sh run \
  --scenario=E1 --accounts=100000 --rate=5000 --warm-up=30 --measure=60 --reuse --label=e1-pg-5k

# 4. Inspect cluster environment, VPC ping RTTs, and post-session PostgreSQL tables
.github/gcp-ci/bench-cluster/cluster-bench.sh env-info
.github/gcp-ci/bench-cluster/cluster-bench.sh inspect --sql=test/benchmarks/server/inspect.sql

# 5. Specialized topologies:
#    - Horizontal scaling with 22-vCPU 4xNVMe store:
#        cluster-bench.sh up --nodes=3 --store-machine=c3-standard-22-lssd
#    - Hyperdisk Balanced calibration (0 Local NVMe):
#        cluster-bench.sh up --nodes=1 --store-disk=hyperdisk --store-machine=c3-standard-8
#    - PostgreSQL 2-node Sync Standby:
#        cluster-bench.sh up --nodes=3 --backend=postgres --store-nodes=2
#    - Full HA MongoDB 3-member RS + 3-broker KRaft Kafka (RF=3, min.ISR=2):
#        cluster-bench.sh up --nodes=3 --backend=mongo --store-nodes=3 --bus-nodes=3
#    - Axon Framework 4 parity (--no-bus):
#        cluster-bench.sh up --nodes=1 --server=axon --backend=postgres --no-bus
#    - Elasticsearch 9.2.6 / ClickHouse 25.3 sink & dataset benchmarks:
#        cluster-bench.sh up --nodes=1 --server=search --backend=postgres --aux=es

# 6. Tear down immediately when done (always run to stop billing)
.github/gcp-ci/bench-cluster/cluster-bench.sh down
```

### Estimated On-Demand Cost (`us-central1`)

- **T4 Axon / `--no-bus` (3 VMs: `c3-highcpu-22` + `c3-standard-8` + `c3-standard-8-lssd`)**: ~\$1.87/hr
- **T1 Single-node core (4 VMs: load + app + store + bus)**: ~\$2.37/hr
- **T2 3-node cluster core (6 VMs: load + 3×app + store + bus)**: ~\$3.21/hr
- **T2-Scale 3-node with 22-vCPU store (6 VMs)**: ~\$4.00/hr
- **T3-PGHA PostgreSQL Primary + Sync Standby (7 VMs)**: ~\$3.71/hr
- **T3-FullHA 3-member Mongo RS + 3-broker KRaft Kafka (10 VMs)**: ~\$5.21/hr
