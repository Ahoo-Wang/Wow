---
title: Why Wow
description: What boilerplate and distributed-systems hazards Wow eliminates, its three constitutional guarantees, verified proof, deployment assumptions, and when it is not the right tool.
---

# Why Wow

Most business backends spend the majority of their engineering budget outside the domain: writing REST controllers, DTO mappers, ORM migrations, transactional outbox tables, hand-synced OpenAPI/TypeScript clients, separate BI pipelines, and ad-hoc AI tool wrappers — and then debugging the drift between them.

Wow inverts that cost structure. You write only your domain — business rules, who may do what, and what you want to see — in plain Kotlin, and get a system that goes live and evolves safely for years: HTTP APIs, event-sourced persistence, reliable subscriptions, typed clients, interactive data views, and safe AI tools, all derived from one source of truth.

## What disappears when you use Wow

| In a typical service stack | With Wow v10 |
| --- | --- |
| **Controllers, DTOs, mappers & OpenAPI annotations** repeated for every endpoint | KSP compiles aggregates into one **Manifest** that generates HTTP routes, Jakarta validation, RFC 9457 error responses, OpenAPI 3.1, and Helm/Dockerfile scaffolding. |
| **Dual-write bugs & transactional outbox tables** between DB and Kafka | **The log is the bus.** One atomic append to PostgreSQL or MongoDB is the only write; snapshots, sagas, projections, Kafka streams, and ClickHouse all read checkpoints from the log. |
| **Eventual-consistency UX hacks** (frontend polling, stale reads after submit) | Callers declare a **multi-hop `Wow-Wait` / `WaitPlan`** (including SSE progress across sagas and contexts) and receive the exact stage they need. |
| **Frontend / backend drift & silent breaking changes** | `wow-generator` emits strongly typed TypeScript clients directly from the Manifest, and `checkWowManifest` catches breaking contract changes in CI. |
| **Separate BI stacks & mismatched security rules** | Tenant isolation, ownership, access policies, and field masking (`DISPLAY` / `CONFIDENTIAL`) are declared once and enforced uniformly across writes, queries, ClickHouse datasets, and View Engine workbenches. |
| **Poison-pill consumer outages** (one bad record stalls a partition or gets skipped) | Persistent failures **park only the failing aggregate** in a failure ledger managed from the Ops Console — never silently skipping an event and never blocking healthy aggregates. |
| **Unsafe LLM/MCP wrappers** (hallucinated fields, duplicate writes on timeout) | `@ahoo-wang/wow-ai-tools` constrains queries by live capability descriptors, enforces approval gates, and recovers `outcome_unknown` writes idempotently by request ID. |

## Three guarantees: Write · Deliver · Use

Every mechanism in Wow exists to uphold three constitutional values:

1. **Write — at-most-once atomic facts.** Commands execute in lock-free per-aggregate lanes against the latest committed state and append events in one atomic commit to PostgreSQL or MongoDB. Retrying with the same request ID changes state at most once, and optimistic version checks make concurrent writers safe without distributed locks.
2. **Deliver — reliable, replayable consequences.** Every subscription — snapshots, sagas, projections, reactors, Kafka streams, ClickHouse, Elasticsearch — receives each committed fact at least once from its own checkpoint, ordered per aggregate, while redelivered sagas keep deterministic command request IDs. Partitions rebalance automatically via leases, failed aggregates park without stopping the stream, and any read model can be dropped and rebuilt from the beginning.
3. **Use — one Manifest, zero drift.** Aggregate snapshots are queryable out of the box under adaptive bulkheads. From the same compiled Manifest come OpenAPI, typed TypeScript clients, user-configurable View Engine workbenches, governed ClickHouse datasets, and safe AI tools.

See [Architecture Overview](../concepts/) for the five-plane model and core design rules, and [Views, Datasets & AI](../concepts/views-datasets-ai) for the full model-to-UI-and-AI loop.

## Proof, not promises

- **Measured on dedicated cloud VMs ([Performance](../guide/performance)):** On dedicated GCP C3 VMs (PostgreSQL 17, `synchronous_commit=on`, `fsync=on`, Kafka on, JDK 25), one node against a 22-vCPU PG store sustains **50,259/s** uniform writes (`p99 24.7 ms`, `pool=32`; `47,871/s` on 8-vCPU PG) and **17,485/s** two-aggregate sagas; three nodes behind a round-robin load balancer sustain **81,136/s** (`p99 63.2 ms`); eight nodes against a 44-vCPU PG store (load-generator partition-aware routing) hit the single-PG WAL sync ceiling at **225,250/s** E1 and **66,322/s** E3. Live `SIGTERM` node handover recorded **0** timed-out saga waits across 32 steady & handover runs, and a cluster re-acquired all 64 leases in **1.2–1.4 s** after a 20.1 s MongoDB pause. Against Axon Framework 4 on identical GCP C3 hardware (publishing off), Wow reached **2.11–2.53×** write throughput, **2.38–3.21×** saga throughput, and **≥ 6.17–6.50×** on a single hot account with **54% less heap allocation/op** (measured on build `826f205a09` before Wow removed a direct Netty ingress path; see the [methodology and caveats](../guide/performance#against-axon-framework-4)).
- **Real five-service reference system ([eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop)):** Catalog, basket, ordering, inventory, and payment contexts running on PostgreSQL, Kafka, ClickHouse, and a generated-client React web UI — including a 15-hop SSE checkout wait, scheduled grace periods, chargeback callbacks, and kill-mid-flow tests.
- **Live interactive UI ([Storybook](/storybook/)):** Try the View Engine's tables, filters, charts, dashboards, and action flows directly in your browser.

## What Wow assumes

- **One cluster per system.** All services of a system run in the same cluster and reach each other's internal ports directly; cross-service waits and node-to-node forwarding rely on that. The internal port accepts no caller token and is protected by your cluster network policy ([Secure a Deployment](../operate/security)).
- **PostgreSQL or MongoDB for the log, and Kafka between contexts.** Each service stores its event log in PostgreSQL or MongoDB; cross-context events and commands travel over Kafka.
- **Kotlin, JDK 21+, and Gradle.** Domain bindings and the Manifest are generated at build time by KSP and the Wow Gradle plugins, which have no Maven counterpart.

## When Wow is not the right tool

- **Simple CRUD over a few tables.** Wow pays off where invariants, audit history, multi-step workflows, multi-tenancy, or shared analytics matter. If a database unique constraint covers your rules, plain CRUD is simpler.
- **History that must be physically erased.** Events are append-only and Wow provides no event shredding. Personal data that must be erased on request belongs outside events in a deletable read model ([Personal data in events](../operate/security#personal-data-in-events)).
- **Services split across disconnected clusters**, or a log store other than PostgreSQL or MongoDB.
- **A Maven-only build**, or a JVM older than 21.

## From 9.x

Wow 10 is a ground-up redesign of 9.x: one event log replacing separate buses, KSP compile-time binding replacing reflection, a per-aggregate failure ledger replacing silent acknowledgements, and the Manifest replacing OpenAPI extensions. Move once with the `wow-migrate` Agent Skill and `migrate-data` CLI ([Migrating from 9.x](../migrate/)).

Next: run or build your first service in the [Quickstart](./quickstart).
