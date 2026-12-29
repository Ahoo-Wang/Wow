---
title: Architecture Overview
description: How Wow turns a single domain model into a full-stack, event-sourced system across five planes—Write, Deliver, and Use—with zero drift.
---

# Architecture Overview

Most service architectures force teams to describe the same business rules five times: in database schemas, REST controllers, OpenAPI specs, frontend TypeScript clients, BI ETL pipelines, and AI tool definitions. Each copy drifts, and wiring them together takes more code than the domain itself.

Wow reverses that equation. You write only the domain model, who may touch what, and what you want to see. Everything else—routes, contracts, typed clients, queries, governed views, analytics datasets, and AI tools—is derived from that single source of truth. For the business case, before/after comparison, and benchmark numbers, see [Why Wow](../start/why-wow) and [Performance](../guide/performance).

## Three Constitutional Values

Every mechanism in Wow exists to deliver one of three guarantees:

1. **Write** — Turn a request into committed state changes atomically. Retrying with the same request ID changes state at most once, and optimistic versioning resolves concurrent writers without lost updates.
2. **Deliver** — Hand every subscription each committed fact at least once from its checkpoint, ordered per aggregate, while redelivered sagas keep deterministic command request IDs. When a handler fails repeatedly, Wow parks only that one aggregate so nothing is silently skipped and nothing else stalls.
3. **Use** — Derive HTTP routes, OpenAPI, typed TypeScript clients, snapshot and event queries, interactive View Engine workbenches, governed ClickHouse datasets, and safe AI tools from the same model—what the model already states is never written twice, and people declare only what they want to see.

## Five Planes, One Source of Truth

A command enters at the edge, is decided against the latest state, and appends once to the event log. Every downstream capability—snapshots, workflows, analytics, UI workbenches, and AI assistants—flows from the log and the compiled Manifest.

```mermaid
flowchart TB
    subgraph Contract[Contract Plane]
        MODEL[Domain Model<br/>Kotlin Aggregates & Processors]
        COMPILER[KSP Compiler]
        MANIFEST[(Manifest)]
    end
    subgraph Write[Write Plane]
        GATEWAY[Admission<br/>Identity · Authorization]
        ROUTER[Partitioned Router]
        KERNEL[Kernel<br/>Decide · Evolve · Append]
    end
    LOG[(Event Log<br/>One per Context · Partitioned)]
    subgraph Flow[Subscription Plane]
        SUBS[Subscriptions<br/>Leases · Checkpoints · Per-Aggregate Parking]
        SNAP[Snapshots]
        PROCESSORS[Projections · Sagas · Reactors]
        SINKS[Sinks<br/>Kafka · ClickHouse · Elasticsearch]
    end
    subgraph Use[Read & Use Plane]
        QUERY[Unified Query Engine<br/>Snapshots · Events · Datasets]
        EDGE[HTTP API & OpenAPI]
        CLIENTS[TypeScript Client · View Engine · AI Tools]
        CONSOLES[Ops · Analytics Catalog · Insights]
    end
    CHANNEL[Internal Port<br/>Forwarding · Wait Signals · Service Calls]

    MODEL --> COMPILER --> MANIFEST
    COMPILER --> KERNEL
    EDGE --> GATEWAY --> ROUTER --> KERNEL --> LOG
    LOG --> SUBS --> SNAP & PROCESSORS & SINKS
    PROCESSORS --> GATEWAY
    SNAP & PROCESSORS & SINKS --> QUERY --> EDGE
    MANIFEST --> EDGE & CLIENTS & CONSOLES
    ROUTER <-.-> CHANNEL
    SUBS -.-> CHANNEL
```

| Plane | What it eliminates | Go deeper |
| --- | --- | --- |
| **Contract** | Manual controllers, OpenAPI drift, hand-written clients, and runtime reflection | [Deciding and Evolving](./programming-model), [One Contract: the Manifest](./contract) |
| **Write** | Lost updates, duplicate side effects on retries, and scattered auth checks | [Writing: Admission to Append](./write-path), [Identity, Tenancy and Access](./identity) |
| **Log** | Dual-write bugs, transactional outbox tables, and separate internal message buses | [The Log Is the Bus](./event-log) |
| **Subscription** | Poison-pill outages, silent DLQ drops, and painful read-model migration scripts | [Subscriptions, Failures and Replay](./subscriptions), [Waiting for Outcomes](./waits) |
| **Read & Use** | Boilerplate CRUD projections, separate BI stacks, and unsafe ad-hoc AI wrappers | [Read Models](./read-models), [From Model to Views, Analytics & AI](./views-datasets-ai) |

## Deployment Footprint

All services of a Wow system run in one cluster and listen on two ports:

- **Public port**: serves the HTTP API derived from the Manifest (typically fronted by a gateway or CoSec).
- **Internal port**: serves intra-service command forwarding, low-latency wait signals, and service-to-service calls. It is never exposed outside the cluster; network policy is its boundary ([The internal port](./identity#the-internal-port)).

Each service needs **PostgreSQL** or **MongoDB** for its event log. Add **Kafka** when events or commands cross bounded contexts ([Between Contexts](./cross-context)), **ClickHouse** for cross-service analytics datasets, and **Elasticsearch** when you need full-text search.

## Guided Reading Path

Start with the pages that match what you want to understand next:

- **How you model business rules**: [Deciding and Evolving](./programming-model) → [The Log Is the Bus](./event-log)
- **How writes stay fast and consistent**: [Writing: Admission to Append](./write-path) → [Waiting for Outcomes](./waits)
- **How workflows survive failure and change**: [Subscriptions, Failures and Replay](./subscriptions) → [Between Contexts](./cross-context)
- **How one model powers UIs, analytics, and AI**: [Read Models](./read-models) → [One Contract: the Manifest](./contract) → [From Model to Views, Analytics & AI](./views-datasets-ai)
- **How multi-tenant security stays unified**: [Identity, Tenancy and Access](./identity)

Every term used across these pages is defined in the [Glossary](../reference/glossary).
