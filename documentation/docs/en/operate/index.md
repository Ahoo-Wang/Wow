---
title: Running Wow
description: Zero-to-production operations guide for Wow services — why Wow cuts infrastructure complexity, the full operations map, and the pre-production checklist.
---

# Running Wow

A Wow service is a Spring Boot application that runs as one or more nodes. Nodes share one database (PostgreSQL or MongoDB), discover each other through database leases, split log partitions automatically, and talk over a private internal port; separate services communicate over Kafka.

## What you do not have to operate

Wow removes the heaviest moving parts of a typical event-driven production stack:

- **No ZooKeeper, no coordinator cluster, no Kafka consumer groups.** Nodes self-organize via lightweight leases in the service's own database (~1.3 store ops/s per node) and rebalance partitions automatically on scale-out, rolling upgrades, or pod failure.
- **No transactional outbox or dual-write pipelines.** The event log is the single source of truth; snapshots, sagas, projections, Elasticsearch search indexes, Kafka streams, and ClickHouse datasets all trail it from durable checkpoints and can be rebuilt online.
- **No poison-pill partition halts.** When a handler fails persistently, Wow parks only that failing aggregate in a failure ledger (managed in the Ops Console) while every other aggregate in the partition keeps moving.
- **No hand-maintained Kubernetes boilerplate.** The Gradle plugin derives Helm values, Kustomize bases, and non-root Dockerfiles directly from your service's compiled Manifest, while startup checks fail fast on unknown `wow.*` keys or schema drift.

## Zero to production

```mermaid
flowchart TB
    subgraph Provision["Build & Deploy"]
        direction LR
        S1["1. Choose Stores<br/>PG / Mongo · +ES · +CH"] --> S2["2. Configure<br/>wow.* & DDL validate"] --> S3["3. Deploy<br/>Helm / Kustomize / K8s"]
    end
    subgraph Operate["Harden & Run"]
        direction LR
        S4["4. Secure<br/>CoSec Gateway & NetPol"] --> S5["5. Observe & Size<br/>OTel · Probes · Capacity"] --> S6["6. Day-2 Ops<br/>Upgrades · Backup · Ops Console"]
    end
    Provision --> Operate
```

## Operations map

### Deploy & Configure

| Page | Covers |
| --- | --- |
| [Deployment Model](./topology) | Services, nodes, partition leases, public vs internal ports, startup & graceful shutdown, migration standby |
| [Configure a Service](./configuration) | Minimal production config, precedence, derived defaults, fail-fast key & name checks |
| [Kubernetes](./kubernetes) | Contract-generated Helm values, `wow-service` chart, Kustomize, Dockerfile, NetworkPolicy, probes, HPA/KEDA |
| [Spring Cloud Discovery](./spring-cloud) | Off-Kubernetes peer discovery via CoSky, Consul, Eureka, Nacos, or ZooKeeper |

### Storage & Sinks

| Page | Covers |
| --- | --- |
| [Choose the Stores](./choosing-storage) | Decision tree: MongoDB vs PostgreSQL, optional Elasticsearch copy, ClickHouse warehouse |
| [PostgreSQL](./postgresql) | Tables, `wow.ddl` schema checks, server tuning, sync failover, connection pools, multi-DB placement |
| [MongoDB](./mongodb) | Replica set requirements, failover, sharded clusters, collections, `mongo:8.0` allocator tuning |
| [Kafka](./kafka) | When Kafka is required, topic layout, partition rules, durability (`RF>=3`), durable command intake |
| [ClickHouse](./clickhouse) | Warehouse sink, DDL & materialized views, cluster layout, `wow_catalog`, serving datasets |
| [Elasticsearch](./elasticsearch) | Snapshot query copy vs only snapshot store, full-text search (`@QueryText`), event search sink |

### Security & Consoles

| Page | Covers |
| --- | --- |
| [Secure a Deployment](./security) | CoSec gateway mode, caller auth, command & read authorization, closing the internal port, personal data |
| [The Ops Service and Console](./ops-console) | Central failure ledger, surgical retry/skip of parked aggregates, static topology viewer, webhooks |
| [The Analytics Catalog Console](./analytics-catalog-console) | Review warehouse sources, govern masking & approvals, publish datasets, trigger row-level actions |

### Day-2 Reliability

| Page | Covers |
| --- | --- |
| [Health, Metrics and Tracing](./observability) | Actuator readiness/liveness, fatal-error isolation, OTel spans & Micrometer metrics, alert matrix |
| [Scaling and Capacity](./scaling) | Partition sizing, command forwarding, admission & query bulkheads, catch-up bounds |
| [Capacity Planning](./performance) | Dedicated GCP C3 benchmark baselines, unit costs, disk & sink calibration, node-sizing formulas |
| [Backup and Recovery](./backup) | What to back up together vs what Wow rebuilds automatically, full database restore procedure |
| [Rebuild and Replay](./replay) | Online read-model rebuilds, automatic state-revision snapshot rebuilds, access-attribute walks |
| [Upgrade a Deployment](./upgrades) | Zero-downtime rolling upgrades across adjacent 10.x minors, schema/event/contract evolution rules |
| [Troubleshooting](./troubleshooting) | On-call incident triage matrix, startup refusals, timeouts, parked/stalled subscriptions, lease outages |

## Before production

**Storage**

- The service runs on a durable backend (`DataSource` or `MongoClient`), with no production node in a development profile (`dev`, `local`).
- `wow.log.partitions` is chosen before the first deployment; it cannot change once the log is created.
- The database account matches `wow.ddl` (`auto` with DDL rights, or schema pre-applied with `validate`).
- The log, checkpoints, leases, failure ledger, reservations, and timers are backed up together as one consistent snapshot.

**Cluster & Kubernetes**

- Every node of a service shares the same `wow.service`, partition count, and store layout.
- Nodes reach each other's internal port, and nothing outside the cluster does.
- Pod termination grace period covers `preStop` + longest wait + node stop bound (derived automatically by the `wow-service` Helm chart; [Deployment Model](./topology#starting-and-stopping)).
- Readiness and liveness probes point at `/actuator/health/readiness` and `/actuator/health/liveness`, and production nodes run on JDK 25 ([The JDK](./kubernetes#the-jdk)).

**Between services**

- Each Kafka topic the service owns exists with required partitions (`RF>=3`, `min.insync.replicas>=2`); command topics match `wow.log.partitions` exactly ([Kafka](./kafka#topics)).
- Each service explicitly lists the peer services and commands it trusts on its internal port.

**Security**

- Complete the full [Secure a Deployment checklist](./security#checklist).

**Operations**

- The ops service collects every service's failure ledger, and alerts watch `wow.subscription.parked.aggregates`, `paused.partitions`, and `stalled` ([The Ops Service and Console](./ops-console)).
- Every `wow.*` key and `WOW_…` variable in a Wow group is valid (unknown keys fail startup fast).
