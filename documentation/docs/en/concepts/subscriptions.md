---
title: Subscriptions, Failures and Replay
description: How shared log tailing, per-aggregate parking, and checkpoint-driven replay eliminate poison-pill outages and painful database migrations.
---

# Subscriptions, Failures and Replay

In traditional message-broker architectures, a single corrupt message ("poison pill") forces an ugly choice: either halt the entire partition and block thousands of healthy customers, or dump the message to a dead-letter queue and silently lose ordering for that entity forever. Worse, adding a new read view or fixing a projection bug requires custom backfill scripts.

Wow's subscription runtime eliminates both failure modes. Every downstream reaction—snapshots, projections, sagas, reactors, and external sinks—reads the event log through one uniform mechanism built around **shared tailing**, **per-aggregate parking**, and **checkpoint replay**.

## One Handler, One Subscription

By default, every `@Projection`, `@Reactor`, or `@Saga` handler method becomes its own subscription (`<context>.<Processor.function>`) with its own checkpoint. *(Saga handlers that must stay strictly ordered relative to each other can explicitly opt into a [shared ordered subscription](../guide/sagas#share-one-ordered-subscription).)*

Isolating checkpoints per handler means fixing or replaying one projection never re-runs unrelated handlers or triggers duplicate side effects—and because subscriptions share one log reader per partition, extra subscriptions add virtually zero database load.

Each handler receives a **state event**: the committed events together with the aggregate's state right after that commit, so handlers rarely need extra database lookups.

## How Subscriptions Read the Log {#how-subscriptions-read-the-log}

```mermaid
flowchart LR
    LOG[(Log Partition p)] --> TAIL[Single Shared Tail<br/>on Partition Owner]
    TAIL --> S1[wow.snapshot]
    TAIL --> S2[OrderProjection.onEvent]
    TAIL --> S3[PaymentSaga.onOrderPlaced]
    S1 & S2 & S3 --> CP[(Checkpoints<br/>per Subscription & Partition)]
```

- **Co-located with writes**: The node leasing a partition runs both its commands and its subscriptions, so the state view a handler needs is already in memory.
- **Constant read load**: The owner opens **one shared tail reader per partition** and fans entries out in memory to every up-to-date subscription. Adding ten new projections does not multiply storage reads.
- **Parallel across aggregates, ordered within one**: Within a subscription, one aggregate's events always arrive in strict version order while different aggregates run in parallel.
- **Compact checkpoints**: Checkpoints track the lowest completed position per `(subscription, partition)`—constant size regardless of aggregate count.

## At Least Once, and Idempotent {#at-least-once-and-idempotent}

Subscriptions guarantee **at-least-once** delivery. During partition hand-overs or crashes, an entry may be delivered twice. Instead of fragile distributed locks, Wow makes redelivery safe by design:

- **Deterministic execution & invocation keys**: Every handler call receives a deterministic execution ID (`context`, subscription, aggregate, version) and `invocationKey` (adding the event's stored position in the commit—counting earlier retired events—for single-event handlers) to pass straight to external idempotency APIs.
- **Deterministic saga commands**: Every command a saga derives carries a deterministic `Request-Id` computed from its execution ID, target, and the command's stable wire name (its first `@Alias`, else its current or system name)—so re-running a saga never double-commits downstream commands, even after a command class is moved or renamed with `@Alias`.
- **Version-guarded projections**: Projections check the applied aggregate version before updating read tables.

See [Retry and Idempotency](../reference/retry-and-idempotency) for the exact key-derivation formulas across multi-command sagas, schedules, and retired events.

## Failures Park One Aggregate {#failures-park-one-aggregate}

When a handler throws an exception, Wow **never skips the event** and **never stalls unrelated aggregates**:

```mermaid
flowchart TD
    FAIL[Handler Fails] --> CLASS{Failure Class}
    CLASS -->|Systemic Outage<br/>DB down / multi-aggregate| PAUSE[Pause Partition & Retry<br/>Preserve Retry Budgets]
    CLASS -->|Backpressure<br/>429 Busy / Timeout| SLOW[Exponential Backoff + Jitter<br/>Slow Down Partition]
    CLASS -->|Business Rejection<br/>in Saga| REJ[Route to @OnRejected<br/>Park Only if Unhandled]
    CLASS -->|Unrecoverable| PARK[Park ONLY This Aggregate<br/>in Failure Ledger]
    CLASS -->|Recoverable| RETRY[Retry Within Budget<br/>Default 5 Attempts]
    RETRY -->|Exhausted| PARK
    PARK --> OTHER[Other Aggregates Keep Flowing]
    PARK --> AUTO[Auto-Retry with Backoff →<br/>Ops Console Retry or Skip]
```

1. **Retry within budget**: Recoverable errors retry with backoff (5 attempts within 5 minutes in place by default). Unrecoverable errors park immediately.
2. **Park only the failed aggregate**: When retries are exhausted, Wow records `(subscription, aggregate, failed version, reason)` in the service's local **failure ledger**—next to the checkpoint—and lets the partition move on for every other aggregate.
3. **Zero data copying**: Later events for the parked aggregate stay safely in the log; the ledger stores only one row per parked aggregate.
4. **Recover cleanly**: Parked aggregates retry automatically on an exponential schedule, and operators can inspect, retry (replaying cleanly from the failed version), or skip them centrally from the [Ops Console](../operate/ops-console).

Systemic outages (such as a downed downstream database) pause the partition without burning individual aggregates' retry budgets. Backpressure slows the partition smoothly. Business rejections from saga commands are handled as normal business outcomes via `@OnRejected`, not retried as crashes.

## Replay and Backfill {#replay-and-backfill}

Because the event log is permanent and checkpoints are isolated, **every read model can be rebuilt without writing migration scripts**:

- **Zero-downtime side-by-side rebuild**: Deploy an updated projection under a new subscription name, let it replay from the beginning until caught up, switch reads to it, and delete the old one.
- **Smart default start positions**:
  - **Projections** start at the **beginning** of their own log, or at the earliest record another context's topic still retains ([Rebuild and Replay](../operate/replay#a-read-model-a-new-subscription)), so new read models automatically backfill available history.
  - **Sagas & reactors on their own context's log** start at the **end** so going live never triggers side effects for past history.
  - **Sagas & reactors on another context's published stream** use **`JOIN`** semantics—starting at the beginning when the service joins that stream for the first time, and at the end for handlers added later.
- **Explicit naming prevents accidental resets**: A checkpoint only moves forward. Renaming a handler creates a new subscription (pin old names with `@Name` if you refactor code); to intentionally rewind, deploy under a new name with the desired start position—or bump `sink.generation` to rebuild ClickHouse/Elasticsearch sinks from scratch. Nodes log startup warnings for any orphaned checkpoints.

*(For exact start-position overrides, MongoDB block-sequence edge cases, and Kafka partition-expansion rules, see [Projections and Reactors](../guide/projections) and [Rebuild and Replay](../operate/replay).)*

## Sinks {#sinks}

Built-in **sinks** are standard subscriptions that replicate committed facts outside the service using the exact same checkpoints, idempotency, and parking guarantees:

| Sink | What it feeds |
| --- | --- |
| **Kafka** (`wow.transport-sink.<agg>`) | Published state-event streams for other bounded contexts and external consumers (events upgraded to current revision and `@Sensitive` values masked before publishing) |
| **ClickHouse** (`wow.clickhouse-sink@2.<agg>`) | The analytics warehouse (`_state_events`, `_state` / `_state_flat`, and `_events` tables plus `wow_catalog`) powering cross-service datasets |
| **Elasticsearch** (`wow.elasticsearch-sink.<agg>`) | Full-text search index of event streams for the `events` query model (snapshot copies in Elasticsearch are written by `wow.snapshot` / `wow.query-snapshot`) |
| **CoCache** (`wow.cocache-sink.<agg>`) | Shared two-tier `<State>View` cache (`wow-cocache`) for cross-context reads by ID, masked before writing |

## Go Deeper

- Configure retries, custom classifiers, and parking: [Failures and Retries](../guide/failures)
- Operate parked aggregates centrally: [The Ops Service and Console](../operate/ops-console)
- Run rebuilds and replays in production: [Rebuild and Replay](../operate/replay)
