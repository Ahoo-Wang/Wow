---
title: Read Models
description: Why aggregate snapshots serve as zero-code read models, how one query engine unifies snapshots, events, and datasets, and how adaptive bulkheads protect writes.
---

# Read Models

In classic CQRS systems, you cannot even render a simple list page without writing a projection handler, designing a read table, wiring a repository, and re-implementing multi-tenant filters. Teams spend half their sprint maintaining read boilerplate that merely mirrors aggregate state.

Wow eliminates 80% of projection work out of the box: **every aggregate's latest state is already a queryable read model**, served through one unified query engine alongside event history and cross-service ClickHouse datasets—automatically scoped, masked, and bulkhead-isolated from writes.

## The Snapshot Is the Default Read Model

A **snapshot** stores an aggregate's latest committed state plus system metadata (version, tenant, owner, space, deletion flag, access attributes, timestamps, and operators). One single snapshot serves three jobs simultaneously:

| Role | Value |
| --- | --- |
| **Fast writes** | On cache miss, the kernel loads the latest snapshot plus only the few log entries after it |
| **Zero-code queries** | The query engine filters, sorts, pages, counts, and aggregates directly over snapshot schemas from the Manifest |
| **Views & datasets** | The View Engine's record tables and charts work immediately on snapshots with zero custom backend code |

The built-in `wow.snapshot` subscription writes snapshots guarded by version and coalesces multiple versions in a batch—so snapshot write load scales with active aggregates, not raw commit volume.

Write a custom `@Projection` only when a single aggregate's snapshot genuinely cannot serve the query (for example, an operational denormalized view joining multiple aggregates in real time, or a specialized store). Aggregates that are write-only with huge states can opt out of snapshots altogether.

## Snapshots Are a Cache {#snapshots-are-a-cache}

Snapshots are derived state, never the source of truth. If a snapshot is missing or outdated, the write side ignores it and replays from the log. For reads, Wow rebuilds snapshots online without downtime:

- **Schema or evolution logic changed**: Increment the aggregate's state revision; the new deployment rebuilds snapshots in the background while queries continue answering with `Wow-Freshness: rebuilding`.
- **Targeted repair**: Trigger a system rebuild command for specific aggregate IDs.
- **New snapshot store**: Populate a new store from the log while queries report `Wow-Freshness: rebuilding` ([Rebuild and Replay](../operate/replay)).

Every snapshot, events, and dataset query response (including descriptors, `304`, SSE streams, and `single` `404`) carries the `Wow-Freshness` header (`current`, `rebuilding`, `behind`, or `unknown`), reporting lag past 1 minute, parked entries, older-shape snapshots (checked at startup and hourly until a raised revision rebuilds them), rebuilds, and replica reads explicitly ([HTTP Reference](../reference/http#responses)).

## Three Query Models {#three-query-models}

One single query engine—sharing the same filter DSL, capability descriptors, authorization, masking, and budgets—serves three complementary data models:

```mermaid
flowchart TB
    LOG[(Event Log)] --> SNAP[1. Snapshot Model<br/>Latest state per aggregate]
    LOG --> EV[2. Events Model<br/>Commit & event audit timeline]
    LOG -->|ClickHouse Sink| DS[3. Dataset Model<br/>Cross-aggregate / cross-service wide tables]
    SNAP & EV & DS --> QE[Unified Query Engine<br/>Filter DSL · Scope & Access Policies · Masking · Adaptive Bulkhead]
    QE --> CONSUMERS[HTTP · TypeScript Client · View Engine · AI Tools]
```

| Model | One record is | Best for |
| --- | --- | --- |
| **`snapshot`** | Latest state of one aggregate | Operational lists, search, pagination, counts, and status aggregations |
| **`events`** | One commit of one aggregate and its events | Audit trails, activity timelines, and event-level analysis |
| **`dataset`** | A row of a governed wide table in ClickHouse | Cross-aggregate and cross-context analytics and BI dashboards |

Before building a query, clients can `GET` the route's **capability descriptor** to discover exact fields, types, allowed operators, and backend limits—so UIs and AI tools never issue unsupported queries. Clients can also read a single aggregate directly at its latest state, at any past version or timestamp, or as a commit-by-commit state trace.

## Reading Your Own Writes {#reading-your-own-writes}

On public routes, commands wait for `snapshot` by default ([Waiting for Outcomes](./waits)), so an immediate follow-up query sees the committed change—with two exceptions:

- **Queries that read a replica**—on PostgreSQL via `query-data-source` ([PostgreSQL](../operate/postgresql#size-the-pools)) or on MongoDB via a read preference (`query-read-preference`, [MongoDB](../operate/mongodb#queries-and-read-preferences)): a replica may lag the primary, and no command wait covers it (`queryable` neither). On PostgreSQL the lag is unbounded if replication stops; on MongoDB every non-`primary` `query-read-preference` sets `maxStalenessSeconds: 90`, so while a primary is visible the driver skips secondaries estimated more than 90 seconds behind.
- **A `count` query**, which may come from the snapshot count cache (`wow.query.count-cache.enabled`, on by default): an entry is served while the snapshot subscription's progress has not moved—for a partition run by another node, its saved checkpoint, saved once a second—so a `count` right after a waited command can lag by up to `wow.query.count-cache.ttl` (30 seconds by default), normally up to a second. The total of a paged query is counted anew with its page by default (`wow.query.count-cache.paged-totals: false`).

For queries answered by Elasticsearch or a snapshot copy on another store, wait for `queryable` instead ([The default is the snapshot](./waits#the-default-is-the-snapshot)); on Elasticsearch, immediate list or count visibility after `queryable` or `snapshot` also requires `refresh: wait-for`, since its default `refresh: none` lags until the next index refresh ([Elasticsearch](../operate/elasticsearch#reading-your-own-write)).

When a command stopped at `committed` (such as an internal service call), or when a caller must read past replica lag, a single-aggregate state read can specify the returned `minVersion`: it reads the primary and catches a lagging snapshot up from the log automatically, or returns `409 wow.query.min-version-not-reached` if not yet available. Only a single-aggregate state read can ask for a version; a list or a count cannot.

## Who Sees What {#who-sees-what}

Reads obey the exact same identity, scope, and access rules as writes—defined once in the domain model and Manifest ([Identity, Tenancy and Access](./identity)):

- **Tenant, owner, and space**: Automatically injected by query admission—callers never pass tenant filters manually and cannot override them.
- **Access policies**: Aggregates with a custom access policy evaluate that policy across snapshots, event queries, and governed datasets alike.
- **Soft deletes & sensitive fields**: Deleted aggregates are excluded from state reads and snapshot queries unless requested; `@Sensitive` fields are masked automatically and blocked from unsafe comparisons ([Masking and Visibility](../reference/masking-and-visibility)).

**Zero information leakage**: A record a caller is not authorized to see does not exist—reading it by ID returns `404`, never `403`.

## Reads Must Not Slow Down Writes {#reads-must-not-slow-down-writes}

Heavy analytical or list queries often share a database pool with mission-critical command appends. Wow protects write latency automatically with an **adaptive query bulkhead** per store:

- **Dynamic concurrency limit**: Starts derived from shared pool capacity and self-adjusts every second—halving immediately when log appends slow down or wait for connections, and recovering gently when writes are healthy.
- **Short burst absorption, fast refusal**: Excess queries wait briefly (~200 ms) for a slot; sustained overload fails fast with `429 wow.query.busy` and `Retry-After`.
- **Resumable streams & strict time budgets**: Streamed lists release bulkhead slots between chunks and emit cursor positions so disconnected clients resume cleanly. Over-budget queries fail with `504 wow.query.timeout`, and counts are bounded unless exact counting is allowed.

ClickHouse datasets run behind a dedicated concurrency bulkhead (`wow.query.dataset.max-concurrent`, 8 by default, with the same short wait queue and `429 wow.query.busy`) so heavy dashboards never stall warehouse ingestion.

## Go Deeper

- Query snapshots and events from Kotlin or HTTP: [Query Snapshots](../guide/queries), [Query Event Streams](../guide/event-queries)
- Explore the full query DSL: [Query Language](../reference/query-language)
- See how snapshots and datasets power views and AI: [From Model to Views, Analytics & AI](./views-datasets-ai)
