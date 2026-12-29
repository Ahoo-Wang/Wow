---
title: Choose the Stores
description: What each store holds, MongoDB by default, PostgreSQL as an equal, Elasticsearch for search, beside a type's own snapshot store or as it, ClickHouse for analytics, and how to place an aggregate type's data.
---

# Choose the Stores

With Wow, **one primary database runs an entire service** — event log, snapshots, timers, checkpoints, leases, failure ledger, and unique-key reservations — with **zero dual-write outbox**. Most services start and scale to production on a single MongoDB or PostgreSQL deployment. When you need full-text search or cross-service analytics, Elasticsearch and ClickHouse attach cleanly as log-derived views that stay consistent without touching the command path.

## Quick decision tree {#quick-decision-tree}

```mermaid
flowchart LR
    Start["Start: Choose primary store"] --> Primary{"Team & scaling fit?"}
    Primary -- "Default / flexible documents / native sharding" --> Mongo["MongoDB (all-in-one)"]
    Primary -- "Standardized on SQL / PostgreSQL ops" --> PG["PostgreSQL (all-in-one)"]
    Mongo --> AddOns{"Need specialized read engines?"}
    PG --> AddOns
    AddOns -- "No (CRUD, filters, state & event queries)" --> Done["Done: Single primary store"]
    AddOns -- "Full-text search (@QueryText) or multi-dim aggregations" --> ES["+ Elasticsearch (derived snapshot copy or event sink)"]
    AddOns -- "Cross-service BI & governed analytics datasets" --> CH["+ ClickHouse (log-driven warehouse sink)"]
```

| Need | Recommended setup | Why |
| --- | --- | --- |
| General service (default) | **MongoDB** alone | Stores the log, snapshots, operational metadata, and serves queries with native horizontal sharding when needed |
| SQL-first organization | **PostgreSQL** alone | First-class parity with MongoDB: identical durability and guarantees, SQL-inspectable tables, single round-trip snapshot + log-tail loads |
| Full-text search or heavy aggregations | Primary store + **Elasticsearch** copy | Keeps Elasticsearch off the command write path while serving `@QueryText` search and multi-dimensional aggregations |
| Cross-service analytics & BI | Primary store + **ClickHouse** sink | Streams published aggregates' commits directly from the log into governed, tenant-isolated warehouse datasets |

## Roles {#roles}

| Store | Holds | Use it for |
| --- | --- | --- |
| MongoDB | Everything: the log, snapshots, timers, checkpoints, leases, failure ledger, and reservations; serves snapshot and `events` queries | The default. Run a replica set, and shard when one replica set is no longer enough ([MongoDB](./mongodb#recommended-topology)) |
| PostgreSQL | Everything MongoDB holds, with the same guarantees | An equal choice where your team already runs PostgreSQL ([When to pick PostgreSQL](#when-postgresql)) |
| Elasticsearch | An aggregate type's snapshots (as a query copy or its only snapshot store) and its events through a sink | Searching states and events: full-text search over `@QueryText` fields and multi-dimensional aggregations ([Elasticsearch](./elasticsearch#full-text-search)) |
| ClickHouse | Not an operational store: a log-driven warehouse sink for published aggregates, backing analytics datasets | Cross-service analytics and BI ([ClickHouse](./clickhouse)) |

## Place an aggregate type's data {#per-aggregate-type}

1. **Default: one primary store alone.** By default, an aggregate type writes exclusively to MongoDB (or PostgreSQL). Its log and snapshots live there, commands and strong state reads load from there, and both snapshot and `events` queries execute there.
2. **State search: primary snapshots + Elasticsearch query copy.** An aggregate type whose states need full-text search keeps its primary snapshots in MongoDB (or PostgreSQL) and adds a derived copy in Elasticsearch for snapshot queries:

   <!-- sample: fragment -->

   ```yaml
   wow:
     stores:
       main: { type: mongo }
       search: { type: elasticsearch }
     log:
       store: main
     aggregates:
       "[shop.product]":
         query:
           snapshot:
             store: search
   ```

   Snapshot queries (including list views) read Elasticsearch, which maintains a derived copy of the snapshots. Commands and strong state reads (`GET …/state`, including `minVersion`) still read MongoDB, so strong reads never wait on Elasticsearch. A UI page that submits a command and immediately reloads a search-backed list waits for `queryable` ([Elasticsearch](./elasticsearch#reading-your-own-write)).

3. **Event-history search only.** An aggregate type that only needs search over its event history keeps its snapshots in the primary store and routes `events` queries to Elasticsearch with `query.events.store: search`. The host automatically starts the event search sink without adding a second snapshot store.

## Not a dual write {#not-a-dual-write}

An Elasticsearch copy is **never dual-written** in the command path beside the primary snapshot store.

- Commands commit **only to the event log**.
- Each snapshot store is updated asynchronously from the log by its own subscription — `wow.snapshot` for the default snapshot store (`wow.snapshot.store`, falling back to the log's store) and `wow.snapshot:<store>` for each additional store — each with its own checkpoint.
- Every snapshot store retains the highest aggregate version it has received, so duplicate or out-of-order deliveries converge to the exact state in the log.
- Elasticsearch may briefly lag the primary snapshot store, but it can never permanently diverge and can be rebuilt cleanly from the log at any time ([Rebuild and Replay](./replay)).

## Elasticsearch is never the log {#elasticsearch-is-never-the-log}

The host refuses Elasticsearch as a log store for three structural reasons:

- **Near real-time visibility.** Writes become searchable only after an index refresh (within the refresh interval under `refresh: none`, or on write return under `refresh: wait-for`). A log's tail reads must observe a commit immediately; get-by-id sees a document immediately, whereas search waits for refresh.
- **No multi-key transactions.** Documents are replaced whole under optimistic concurrency; an event log requires unique constraints on both `(aggregate, version)` and request IDs, which a search index cannot enforce.
- **Growing mappings.** Every state and event field adds to the index mapping, and mapping changes require rebuilding an index rather than migrating in place.

Elasticsearch *can* serve as an aggregate type's **only** snapshot store beside a MongoDB or PostgreSQL log, where commands and state reads fetch snapshots by ID ([Elasticsearch](./elasticsearch#only-snapshot-store)). In that layout, state is stored once, and the type's default wait, list queries, and availability depend directly on Elasticsearch. Keep a database snapshot store plus an Elasticsearch copy whenever you want Elasticsearch outage or latency completely off the command path.

### The only store, or a copy {#only-store-or-copy}

An aggregate type searched on Elasticsearch has two layout options, differing in how Elasticsearch availability affects commands:

| Aspect | Elasticsearch as the type's only snapshot store | Database snapshot store + copy on Elasticsearch |
| --- | --- | --- |
| State storage | Stored once, in the index | Stored twice: in the database and in the index |
| Command state loads | Elasticsearch (by ID) + log tail | The database |
| Default wait (`snapshot`) completes | When the index holds the commit | When the database holds the commit |
| Immediate list read after a command | Sees it with `refresh: wait-for` (every command on the store pays the refresh cost); may miss it with `refresh: none` | Sees it when the caller waits `queryable` with `refresh: wait-for` on the copy; other callers keep database latency |
| Elasticsearch outage | **On the command path:** node becomes not ready, commands commit to the log but default waits time out, and state reads fail | **Off the command path:** search goes stale until recovery, while commands, default waits, and state reads continue normally |
| State rejected by index | Aggregate is parked: no newer snapshot is written and waits fail | Missing from search results only |

`refresh: wait-for` carries a built-in latency cost: each write returns only after a refresh, adding up to one refresh interval to waits that end there. The subscription writing the index is capped at four batched writes in flight per refresh interval.

## The costs {#costs}

Adding a second store introduces real operational trade-offs:

- **More writes.** Each snapshot store writes on every commit for its aggregate types: two stores mean twice the snapshot write volume.
- **Temporary version skew.** A search query may reflect an older version than a strong state read performed immediately afterward. Always use a state read when the answer must be current.
- **Another cluster to operate.** Elasticsearch is a second distributed system to size, secure, monitor, and upgrade alongside your primary database.

See [Capacity Planning](./performance) for benchmark numbers across stores, and [Performance](../guide/performance) for measurement methodology.

## When to pick PostgreSQL {#when-postgresql}

PostgreSQL stores everything MongoDB stores with identical guarantees, so the decision comes down to operational fit:

- **Existing expertise.** Your organization already operates PostgreSQL backups, monitoring, alerting, and DBA workflows.
- **SQL inspectability.** The schema is documented and predictable, with one table per aggregate type ([PostgreSQL](./postgresql#the-tables)).
- **Single round-trip cache-miss loads.** When snapshots live in the log's database, an uncached command loads both its snapshot and the subsequent log tail in one round trip; MongoDB reads them separately.

Keep two PostgreSQL differences in mind: PostgreSQL holds one aggregate type's log in a single database rather than sharding it across shards like MongoDB ([Several databases](./postgresql#several-databases)), and it does not perform full-text search (add an Elasticsearch copy per rule 2 above when needed). Plan connection pools carefully across all service nodes ([Size the pools](./postgresql#size-the-pools)).
