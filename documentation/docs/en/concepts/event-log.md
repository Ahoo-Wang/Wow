---
title: The Log Is the Bus
description: Why Wow eliminates dual-write bugs and transactional outboxes by making one partitioned event log the single source of truth for every service.
---

# The Log Is the Bus

In traditional event-driven microservices, committing state to a database and publishing an event to a message broker are **two separate writes**. Crash between them and your database says one thing while every downstream service misses the event forever. Teams then bolt on transactional outbox tables, CDC connectors, and reconciliation jobs—adding latency, extra tables, and operational failure modes just to patch a split architecture.

Wow eliminates the gap at the root: **there is only one write**. Committing a command is a single atomic append to the event log. Snapshots, projections, sagas, published Kafka streams, Elasticsearch indexes, and ClickHouse datasets all read directly from that log using their own checkpoints.

```mermaid
flowchart LR
    subgraph Traditional[Traditional Dual-Write / Outbox]
        direction TB
        TCMD[Command] --> TDB[(DB Write)]
        TCMD -. crash gap .-> TBUS[Message Bus]
        TDB --> TOUT[Outbox Table] --> TRELAY[Relay / CDC] --> TBUS
    end
    subgraph Wow[Wow: One Atomic Write]
        direction TB
        WCMD[Command] --> WLOG[(Event Log<br/>Single Atomic Append)]
        WLOG --> WSUB[Shared Log Tail<br/>Checkpoints per Subscription]
        WSUB --> WOUT[Snapshots · Projections · Sagas · Sinks]
    end
```

## One Log per Bounded Context {#one-log-per-bounded-context}

Each bounded context owns its own private event log. Other contexts never read or write it directly—they consume its published streams or send it commands ([Between Contexts](./cross-context)).

Each log entry is one **event stream**: all events produced by a single command, sealed with complete audit metadata:

| Field Group | What it records |
| --- | --- |
| **Identity** | Aggregate reference (`context.aggregate/tenant/id`) and the resulting version |
| **Events** | Ordered list of each event's logical name, revision, and payload |
| **Request** | Command ID, idempotency request ID, and command type |
| **Who** | Operator identity, aggregate owner and space after the commit, and authenticated request facts |
| **Causation** | Root command ID and direct cause (for saga-derived commands) |
| **Keys & Time** | [Reserved unique keys](../guide/unique-keys) taken or released (never exposed to queries) and commit timestamp |

An entry may also carry ephemeral **transport data** (active wait context and trace context) to speed up notifications. Correctness never depends on it: domain code and queries never see it, and replay or migration drops it safely.

## Versions and Idempotency

Every aggregate starts at version `1`, incrementing by `1` on every commit. Two database unique constraints—not fragile in-memory locks—guarantee write correctness:

- **`(aggregate, version)`**: Prevents split-brain and lost updates. If two writers race on the same version, only one commits; the loser receives a conflict, reloads the latest state, and decides again.
- **`(tenant, request_id)`** *(per aggregate type; per partition on MongoDB)*: Guarantees at-most-once execution. Any retry with the same request ID returns the original commit result instead of creating duplicate effects.

## Partitions {#partitions}

A context's log is divided into a fixed number of partitions (64 by default; must be a power of two dividing 4,096 and stays fixed for the life of the log). An aggregate's identity—including its tenant—is hashed deterministically to a slot and mapped to a partition, producing the exact same partition on every JVM and version.

Partitions serve two roles:

1. **Horizontal throughput**: Commits within a single partition are ordered sequentially, while different partitions commit fully in parallel.
2. **Ownership unit**: Service nodes acquire leases over partitions in storage. A partition's owner handles commands for its aggregates and runs subscriptions over that partition.

## Positions {#positions}

Inside each partition, entries carry a strictly increasing **position** (sequence number). Wow enforces one critical invariant:

> **A log reader reads positions in order and never skips past a position that might still commit.**

Naive polling by timestamp or auto-increment ID violates this rule: an older transaction can commit after a newer one, causing readers to skip it permanently. Wow's log reader waits at any uncommitted gap until the entry lands or is proven empty—guaranteeing every reader sees the exact same complete sequence with zero missed commits.

Ordering is guaranteed **per aggregate** (in version order). Entries from different aggregates—even in the same partition—have no cross-aggregate ordering guarantee.

## Backends {#backends}

Every log backend implements the exact same contract, verified by the shared Store TCK:

| Backend | Role | How atomic append works |
| --- | --- | --- |
| **PostgreSQL** | Primary choice | Single statement verifies version, assigns position, and inserts; conflicts roll back cleanly with zero position gaps |
| **MongoDB** | First-class backend | Single insert using node-reserved sequence blocks (unwritten slots marked empty; requires a replica set) |
| **Memory** | Tests & local demos | In-process log implementing full contract semantics |

Each aggregate type stores its log in its own table or collection, making access control, change tracking, and targeted rebuilds clean per aggregate. Different aggregates in one context can even target separate named stores (`wow.stores.<name>`) via `wow.aggregates.[<context>.<aggregate>].log.store`.

## Formats {#formats}

Because facts live forever, Wow treats log storage and wire formats as strict long-term contracts. Format versions are recorded per table. Adding optional fields with defaults is non-breaking; within a major version, new fields follow expand-and-contract (read in minor `N`, written in minor `N+1`) so adjacent minor versions run side-by-side during rolling upgrades. Breaking storage changes happen only across major versions via the dedicated migration tool.

Domain event changes follow your own model lifecycle—stable names, revisions, and upcasters ([Events change over time](./programming-model#events-change-over-time)).

## Go Deeper

- See how commands reach the log: [Writing: Admission to Append](./write-path)
- Choose between PostgreSQL and MongoDB: [Choose the Stores](../operate/choosing-storage)
- Inspect exact wire and table schemas: [Wire Protocols](../reference/protocols)
