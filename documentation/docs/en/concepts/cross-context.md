---
title: Between Contexts
description: How bounded contexts exchange state events, asynchronous commands with rejection receipts, synchronous calls, and typed queries without coupling their logs.
---

# Between Contexts

In microservice architectures, teams routinely either couple services by sharing database tables or drown in hand-written Kafka serialization, manual DLQ compensation, and fragile REST clients.

In Wow, **every bounded context's event log is strictly private**. Contexts never read or write each other's logs directly. Instead, Wow provides four clean, contract-checked communication patterns—all backed by the upstream context's API module and Manifest contract.

## Choosing the Right Pattern

```mermaid
flowchart LR
    subgraph A[Context A]
        LOGA[(Private Log A)]
        SAGAA[Saga / Service A]
    end
    subgraph B[Context B]
        LOGB[(Private Log B)]
        INTB[Internal Port B]
    end
    LOGA -->|1. Published Stream<br/>Kafka state topic| SAGAA
    SAGAA -->|2. Async Command + Receipts<br/>Kafka commands & receipts topics| LOGB
    SAGAA -->|3. Sync Call<br/>Internal Port Wow-Call| INTB
    SAGAA -->|4. Typed Query<br/>Internal Port HTTP| INTB
```

| What you need | Pattern | Transport | Sender finishes when |
| --- | --- | --- | --- |
| React to facts from another context | **Published Stream** | Kafka (`wow.<ctx>.<agg>.state`) | — (consumer reads continuously) |
| Ask another context to act asynchronously *(default)* | **Command Topic + Receipts** | Kafka (`wow.<ctx>.commands` & `receipts`) | Kafka durably accepts the command |
| Ask another context to act and need its immediate answer | **Synchronous Call** | Target's Internal Port (`Wow-Call`) | Target commits or rejects |
| Read another context's current state or history | **Typed Query Client** | Target's Internal Port (HTTP) | Query responds |

Asynchronous cross-context traffic flows exclusively through Kafka; synchronous calls, reads, and wait signals travel directly to the target's internal port with `Wow-Service` ([The internal port](./identity#the-internal-port)).

## Published Streams {#published-streams}

By default, every aggregate publishes its commits to its own Kafka topic, `wow.<context>.<aggregate>.state`. Each record is a **state event**—the committed events (upgraded to their current revision) plus the aggregate's resulting state—so downstream consumers rarely need callback lookups. Aggregates with huge states can publish events without state, and internal aggregates can stay unpublished.

Consuming another context's published stream feels identical to subscribing to your own log:

- **Same programming model**: `@Projection`, `@Saga`, and `@Reactor` handlers use the exact same checkpointing, at-least-once delivery, deterministic `Request-Id`, per-aggregate parking, and wait signaling.
- **Lease-based consumption**: Topic partitions are leased via Wow's storage leases (not Kafka consumer groups) with offsets stored alongside checkpoints—one consumer per node per topic feeds every local subscription.
- **Contract-checked startup**: Depending on the upstream API jar lets handlers consume strongly typed event classes; if a consumer expects state from an event-only stream, startup fails immediately.

## Commands to Another Context {#commands-to-another-context}

The default way a saga triggers work in another context is writing to its Kafka command topic (`wow.<context>.commands`), partitioned identically to the target's log. Once Kafka accepts the command, the sender moves on—decoupled from target availability.

The target's intake executes each command on its partition owner with full deduplication (`Request-Id` derived from the triggering commit), Decide, and atomic Append.

- **Business rejections travel back cleanly**: A rejection (such as insufficient stock or declined payment) is a business outcome, not a crash. Before advancing its checkpoint, the target writes a **rejection receipt** (and an optional success receipt when `@OnCommitted` is declared) to the sender's receipts topic (`wow.<context>.receipts`). The sending saga handles rejections via `@OnRejected` to compensate—or parks only that saga aggregate if unhandled.
- **Technical failures stay isolated**: Transient execution errors go to the target's failure ledger (parking only that target aggregate), never masquerading as business rejections.
- **Safe security boundaries**: Commands relayed on behalf of an external caller are re-admitted and re-authorized at the target; Kafka topic ACLs control which services may write command and receipt topics ([Secure a Deployment](../operate/security)).

## Synchronous Calls {#synchronous-calls}

When a saga genuinely cannot continue without an immediate answer—such as an assigned ID, resulting version, or instant rejection—it invokes the target's command gateway synchronously via Wow's typed client:

- Travels straight to the target's internal port with `Wow-Service`.
- Preserves the deterministic derived `Request-Id` (replay-safe) and inherits the root command's scope, operator, and request facts.
- Propagates active wait plans so an upstream caller waiting on a chain observes downstream stages.
- Returns business rejections directly without retrying; technical failures use the handler's normal retry budget and per-aggregate parking.

Use synchronous calls only when target availability is already a hard precondition; prefer the command topic with receipts everywhere else.

## Typed Clients {#typed-clients}

Non-saga code (such as custom service routes or scheduled jobs) uses Wow's **typed command client** and **query API** (or shared `<State>View` caches via `wow-cocache`). Whether the target context lives in the same JVM or across the cluster, your calling code is identical—in-process calls run locally with zero serialization, while remote calls discover peers automatically via Kubernetes headless Service DNS SRV from the upstream API module's `contract` jar (overridable via `wow.peers.<context>.url` or `wow-spring-cloud`). No hand-written URL paths or raw HTTP boilerplate required.

Errors arrive as typed problem codes indicating retry safety: transient busy (`429`) and unavailable (`503`) errors are retryable, query timeouts (`504`) are never retried blindly, and streamed queries resume from their last cursor.

## Cross-Context Wait Chains

A caller's wait plan can span seamlessly across contexts—for example, waiting until `ordering` commits, `payment`'s saga processes the event, and `inventory` commits the stock reservation. Each downstream hop reads `(service, nodeId)` from the message's transport data and signals the originating node directly ([Waiting for Outcomes](./waits)).

## Go Deeper

- Publish and consume state-event streams: [Publish and Consume Streams](../guide/published-streams)
- Call other services asynchronously or synchronously: [Call Other Services](../guide/calling-services)
- Build a two-context system end to end: [Tutorial: Two Contexts End to End](../start/tutorial)
- Inspect Kafka envelopes, topic naming, and receipt payloads: [Wire Protocols (`Kafka envelope`)](../reference/protocols#kafka-envelope)
