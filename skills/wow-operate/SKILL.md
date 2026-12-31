---
name: "wow-operate"
description: "Operate, triage, upgrade, rebuild and scale deployed Wow V10 services and clusters: Ops Console, failure ledgers, parked aggregates, subscriptions, access walks, snapshot rebuilds, rolling upgrades, PostgreSQL, MongoDB, Kafka, ClickHouse, Elasticsearch, health probes and alerts. Not for writing domain code (wow-develop), 9.x migrations (wow-migrate), TypeScript clients (wow-client), ad-hoc business data answers (wow-data-query), or non-Wow infrastructure."
---

# Operate, Triage, Upgrade and Scale Wow V10 Services

The job: someone is deploying, operating, upgrading, rebuilding, scaling or troubleshooting a running Wow V10 service or cluster and needs a safe runbook, root-cause triage, capacity decision or production action plan. The deliverable is one of: an evidence-backed triage report with the exact failing component and safe remediation; a step-by-step operational runbook (upgrade, rebuild, replay, scaling or failover); or authorized operational commands with verification and rollback checks.

## Scope gate

Use only for operating, configuring, troubleshooting, upgrading, rebuilding or scaling a Wow V10 deployment (services using `wow-spring-boot`, `wow-runtime`, `wow-postgres`, `wow-mongo`, `wow-kafka`, `wow-clickhouse`, `wow-elasticsearch`, `wow-observability`, `wow-cosec`, or the `ops-service` / Ops Console). Not this Skill:

- **The Wow framework repository itself** (developing or maintaining Wow modules).
- **Developing or reviewing domain code** (aggregates, sagas, projections, tests, Manifest authoring): `wow-develop`.
- **Migrating a 9.x service or its data to V10**: `wow-migrate`.
- **Answering ad-hoc business data questions** from live queries: `wow-data-query`.
- **TypeScript clients or View Engine**: `wow-client`, `wow-view-definition`, `wow-view-host`.
- **Generic infrastructure** (Kubernetes, PostgreSQL, MongoDB, Kafka, ClickHouse, Elasticsearch, Prometheus/OTel) with no Wow V10 service involved.

Otherwise say this Skill does not apply and stop using it.

## Contract

- **Read-only first.** Never execute mutating production actions (retrying or skipping parked entries, dropping query indexes, deleting snapshot tables/indices, raising generations, triggering schedules, restarting pods, altering topics or database schemas) without explicit operator authorization. Separate read-only inspection from mutating steps.
- **The log is the only fact.** Snapshots, read models, search indices and ClickHouse tables are derived caches that can be rebuilt from the event log. Never hand-edit `wow_format`, delete log rows, or rewind checkpoints directly in storage.
- **Verify against the target deployment.** Confirm the exact Wow 10.x version, `application.yaml` / environment variables, health responses (`/actuator/health/wow`), logs, metrics and backend state before recommending irreversible changes; label unverified items explicitly.
- **No live cluster is no reason to stop.** When only logs, metrics, error codes or configuration snippets are provided, still deliver the triage, the exact inspection commands to run, what each result distinguishes, and the authorized remediation with verification and rollback criteria.
- **Respect production safety invariants:**
  - `wow.log.partitions` and command-topic partition counts are fixed once the log and the topic are created.
  - Never run `POST /wow/ops/query-indexes/drop-unplanned` while nodes of two different versions are running side by side.
  - Never skip a parked entry until you have confirmed its side effects are unnecessary or already compensated (an entry of `wow.transport-sink.<aggregate>` holds versions that other contexts then never get: retry it instead), and always pass the entry's `parkingId` so a newer parking is never discarded (`409 wow.ledger.stale` / `ops.parked.stale`).
  - Back up the event log, checkpoints, leases, failure ledger, reservations and timers together.

## Modes

**Triage an incident** (node fails to start, readiness/liveness `DOWN`, commands timing out or refused, subscriptions parking/pausing/stalling/lagging, missing partition owners). Collect `/actuator/health/wow`, recent node logs, error codes (`wow.*`), and affected metrics. Isolate whether the fault is startup validation, command backpressure/timeout, a single aggregate (parked), a systemic downstream/store outage (paused partition), a stuck handler (stalled), or lease/network ownership. Propose the smallest safe recovery and verification check.

**Handle parked entries and subscriptions.** Inspect via the Ops Console or `GET /wow/ops/subscriptions` and `POST /wow/ops/parked/list`. Fix the underlying handler or downstream fault first; retry before considering skip; verify stale-parking protection (`parkingId`); check for orphan checkpoints after processor renames.

**Plan or verify a rolling upgrade, rebuild or replay.** Check minor-version compatibility (`10.N` beside `10.N+1`), two-release rollout order (event revisions, retired events, new command properties, new schedule rules), snapshot `stateRevision` rebuilds vs `generation` renewals, `@Access` / `accessRevision` walks (which stamp ClickHouse's `_state` too, so no rebuild follows), and projection replay via a new subscription name.

**Tune, scale or diagnose a backend.** Match the symptom to the store (PostgreSQL, MongoDB, Kafka, ClickHouse, Elasticsearch), verify pool/bulkhead/partition limits, and confirm alerts and OTel Collector headroom.

## Load by the job

| The work is about | Load |
|---|---|
| Ops Console, failure ledger, parked aggregate retry/skip, webhooks, subscription lag/pause/stall/rename/rewind, on-demand schedules, dropping unplanned query indexes | `references/ops-and-subscriptions.md` |
| Rolling upgrades (`10.N` + `10.N+1`), snapshot `stateRevision` rebuilds, targeted rebuild requests, removed snapshot table `generation` renewal, access walks, projection replay, backups | `references/upgrades-and-rebuilds.md` |
| Backend operations and store-specific troubleshooting: PostgreSQL, MongoDB (replica sets, sharding), Kafka (topics, partitions, command intake, offset gaps), ClickHouse, Elasticsearch | `references/backends-triage.md` |
| Scaling, partition sizing, backpressure limits, Actuator health groups, fatal JVM errors, ended loops, Micrometer/OTel metrics, OTel Collector sizing, alerting, `Wow-Freshness: behind` triage | `references/scaling-and-observability.md` |

Load the one reference the job needs first, and a second only when the task spans both areas.

## Operational gates

- Every recommendation must state: (1) read-only verification before acting, (2) exact authorized action and blast radius, (3) post-action confirmation signal (metric, log line, or health state), and (4) rollback or fallback path.
- Never claim a command was executed or a cluster is healthy unless you observed its output.
- Operations guide: https://wow.ahoo.me/operate/ and HTTP / Error Code references: https://wow.ahoo.me/reference/.

## Related Skills

- $wow-develop: writing or reviewing V10 domain code, handlers, tests, and Manifest changes.
- $wow-migrate: migrating a 9.x service, client, or stored data to V10.
- $wow-data-query: answering ad-hoc business questions from live service queries.
- $wow-view-definition: defining views, system views, and boards for View Engine.
- $wow-view-host: wiring View Engine, datasets, view stores, and declared actions into a host app.

## When this Skill is wrong

Where it disagrees with the source of the version in use, follow the source and say so. If the updated plugin still says it, offer the user to report it: an issue `[Skill] wow-operate: <the sentence>` at https://github.com/Ahoo-Wang/Wow/issues/new?template=skill.md, with nothing of their application in it. File it only when they agree.
