---
title: "Writing: Admission to Append"
description: How every command moves from admission through partitioned routing, deduplication, and per-aggregate execution to an atomic log append.
---

# Writing: Admission to Append

In distributed services, writes fail in subtle ways: duplicate HTTP retries trigger external side effects twice, concurrent edits overwrite each other, and hot entities thrash database caches across nodes.

Wow solves all three in one uniform write pipeline. Every command—whether it arrives over HTTP, an in-process client, Kafka, or another service—passes through the same steps from admission to atomic append.

```mermaid
sequenceDiagram
    autonumber
    participant Caller
    participant Edge as Receiving Node
    participant Owner as Partition Owner
    participant Log as Event Log
    Caller->>Edge: Command (Request-Id, Wait Plan)
    Edge->>Edge: Admission: type, identity, auth, decode, validate
    Edge->>Owner: Forward over cluster channel (or run locally)
    Owner->>Owner: Duplicate Request-Id? → return first result
    Owner->>Owner: Load state → Decide → Evolve (on aggregate lane)
    Owner->>Log: Atomic append (unique version + unique request_id)
    Log-->>Owner: Committed at partition position
    Owner-->>Edge: Commit result + wait signal
    Edge-->>Caller: Response once wait plan is satisfied
```

## Admission {#admission}

Admission turns an untrusted request into an immutable command the kernel can trust. In strict order, it:

1. Resolves the command type from the route or message.
2. Establishes identity—aggregate reference, tenant, owner, and space—rejecting conflicting sources.
3. Authorizes the caller for this action.
4. Decodes the payload, runs any configured command transformer (re-checking tenancy and authorization if the target changes), and validates constraints.
5. Attaches the wait plan (defaulting to `snapshot` so callers read their own writes; see [Waiting for Outcomes](./waits)).

For a creation command with no ID yet, admission generates one—and if the same caller retries with the same `Request-Id`, admission reuses that ID so retries never create duplicate aggregates.

## Routing {#routing}

Routing decides which node executes the command.

**Correctness never depends on routing.** Even if two nodes execute commands for the same aggregate simultaneously, the log's `(aggregate, version)` unique key rejects the slower commit, which simply reloads the latest state and decides again.

**Partitioned routing exists for speed and cache locality.** Keeping each aggregate on the owner of its log partition means hot aggregate states stay warm in memory and optimistic conflicts stay near zero—one internal hop over the cluster channel is far cheaper than cold database reads and retries.

| Router (`wow.routing`) | Behavior | Best for |
| --- | --- | --- |
| **Partitioned** (`partitioned`, default on persistent stores) | Forwards to the node leasing the aggregate's log partition | Multi-node production clusters |
| **Local** (`local`, default on in-memory store) | Executes on the receiving node | Single-node deployments and tests |
| **Command topic** (`topic`, global or per aggregate type) | Writes to `wow.<context>.commands`; partition owner consumes it | Durable async intake and burst absorption |

If the partition owner is unreachable or undergoing hand-over, the receiving node falls back cleanly to local execution—except when a forward is already in flight (never re-run locally so Decide I/O is never duplicated blindly: with `wow.cluster.forward-timeout` unset, a waited command answers `504 wow.wait.timeout` when its wait expires, a wait-less command settles as `wow.command.unknown` after `wow.wait.default-timeout + 2 s`, and an explicit `wow.cluster.forward-timeout` ending sooner answers `503 wow.command.unknown`) or when the owner is overloaded (refused immediately with `429 wow.command.busy`). For exact forwarding timeouts, backpressure limits, and retry behavior, see [Retry and Idempotency](../reference/retry-and-idempotency), [Scaling and Capacity](../operate/scaling), and [Wire Protocols](../reference/protocols).

## Execution {#execution}

On the executing node, each active aggregate gets its own **lane**—a serial queue that executes its commands one at a time in arrival order:

- **No cross-aggregate blocking**: An aggregate waiting on external I/O stalls only its own lane, never neighboring aggregates.
- **Bounded work**: Per-lane queues, node-wide concurrency, and per-attempt decision time are all bounded. Overload fails fast with `429` instead of building unbounded queues.
- **Graceful drain**: On shutdown, the node refuses new commands and finishes commands already in flight.

## Duplicates Are Found Before Deciding {#duplicates-are-found-before-deciding}

Because Decide functions may call external domain services, Wow catches duplicate requests **before** running Decide:

```mermaid
flowchart LR
    REQ[Incoming Request-Id] --> CACHE{In recent 32<br/>cached IDs?}
    CACHE -->|Yes| DUP[Return original result<br/>marked duplicate]
    CACHE -->|No| STORE{Committed in<br/>log store?}
    STORE -->|Yes, same type| DUP
    STORE -->|Yes, different known type| ERR[Reject:<br/>request-id-reused]
    STORE -->|Yes, unknown name| UNK[Unknown 503:<br/>retry same-request]
    STORE -->|No| RUN[Run Decide → Evolve → Append]
```

Each cached aggregate keeps its most recent committed request IDs (32 by default) so non-duplicate commands pay zero extra storage reads; on a cache miss, I/O-capable decisions check the log store before running Decide, while pure decisions rely directly on the log's `(tenant, request_id)` unique constraint per aggregate type (per partition on MongoDB).

A request ID identifies one logical business intent: reusing the same ID for a different known command type or another aggregate is rejected (`wow.command.request-id-reused`), while an unknown command name on either side when the names differ during a rolling upgrade with `@Alias` answers `503 wow.command.unknown` instead of a final rejection. Retrying with the same type returns the original outcome without comparing request bodies, so always generate a new `Request-Id` when sending a modified command. For a command routed through a `CommandTransformer`, retries are matched by what the incoming request named (command type and aggregate, or none)—not by what the transformer produces—even if the transformer would now resolve another aggregate or command ([Reject in a transformer](../guide/rejections#reject-in-a-transformer)). See [Retry and Idempotency](../reference/retry-and-idempotency) for exhaustive settlement, `CommandTransformer` retry matching, and `wow:` reserved-prefix rules.

## Inside the Kernel

For each non-duplicate command, the kernel executes five steps:

1. **Load state** from cache, or from the latest snapshot plus subsequent log entries (or initial state for new aggregates).
2. **Check guards**: creation rule, deletion state, and caller scope or access policy.
3. **Decide**: run the command function followed by any after hooks.
4. **Evolve** the state with the produced events.
5. **Append** the events atomically to the log.

On a version conflict, the kernel discards the stale cached state, reloads, and retries Decide automatically. On an ambiguous append error (such as a dropped DB connection), it inspects the aggregate's version to determine whether the commit succeeded.

> **After the log append succeeds, the commit is irreversible.** Client disconnects, cancellations, or HTTP timeouts never undo it—the kernel updates its cache, publishes the state view to subscriptions, and fires wait signals.

## The Cluster Channel {#the-cluster-channel}

Nodes of the same service coordinate over one internal channel on their internal port—carrying forwarded commands, replies, and wait signals.

Partition ownership requires no external coordinator like ZooKeeper or a Kafka consumer group. Nodes maintain lightweight leases in the log store and compute identical partition assignments via Highest Random Weight (HRW) hashing, so scaling a cluster moves only roughly `1/N` of partitions. Planned hand-overs drain in-flight commands and flush subscription checkpoints before releasing leases. Even if a paused node wakes up thinking it still owns a partition, fencing is unnecessary: the log's version constraint blocks stale writes and subscriptions are idempotent.

## Go Deeper

- Control what the caller waits for after commit: [Waiting for Outcomes](./waits)
- See how HTTP requests, headers, and retries work: [Serve and Call the HTTP API](../guide/http)
- Tune routing, backpressure, and cluster scaling: [Deployment Model](../operate/topology), [Scaling and Capacity](../operate/scaling)
