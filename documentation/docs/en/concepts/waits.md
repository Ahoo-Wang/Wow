---
title: Waiting for Outcomes
description: How declarative wait plans solve stale read-after-write UX in event-sourced systems and let callers follow multi-step sagas across contexts.
---

# Waiting for Outcomes

The #1 complaint teams have with event sourcing and CQRS is **broken read-after-write UX**: a user clicks *Save*, the API returns `202 Accepted`, the page reloads, and the new record isn't there yet. Developers end up writing brittle `setTimeout` polling loops or abandoning async projections altogether.

Wow turns waiting into a **first-class declarative protocol**. Every command specifies how far along the pipeline the caller wants to wait—from fire-and-forget `accepted`, to the default `snapshot` (instant read-after-write), all the way to multi-hop saga chains crossing multiple bounded contexts.

## Wait Stages

```mermaid
flowchart LR
    A[accepted<br/>Passed admission] --> B[committed<br/>Appended to log]
    B --> C[snapshot<br/>Snapshot written · Default]
    C --> D[queryable<br/>Query copy updated]
    B --> E[handled&#40;sub&#41;<br/>Projection / Reactor / Saga]
    E -. saga derives command .-> F[committed&#40;other-ctx&#41;<br/>→ snapshot&#40;other-ctx&#41;]
```

| Stage | What has happened | When to use it |
| --- | --- | --- |
| `accepted` | Passed admission (durable when routed via a Kafka command topic; in-memory intake retries recoverable errors and parks unrecovered ones while the node stays up) | High-throughput fire-and-forget intake |
| `committed` | Events appended to the log (or settled via rejection, no-change, or duplicate) | Service-to-service calls or write-heavy APIs |
| `snapshot` | Built-in `wow.snapshot` subscription wrote the commit *(default on public routes)* | Forms, UI saves, and tests that immediately read back state |
| `queryable` | The store serving snapshot queries (such as an Elasticsearch copy) holds the commit | Lists backed by a secondary search/query store |
| `handled(sub)` | A named projection, reactor, or saga (in this context or another) handled the commit | Workflows that wait for a specific downstream outcome |

On the wire (`Wow-Wait` header, JSON `hop.stage`, and TypeScript `WaitPlan`), stages are lowercase (`accepted`, `committed`, `snapshot`, `queryable`, `handled(...)`). In Kotlin, use `Hop.accepted()`, `Hop.committed()`, `Hop.snapshot()`, `Hop.queryable()`, and `Hop.handled(subscription)`.

## The Default Is the Snapshot {#the-default-is-the-snapshot}

On public routes, a command with no explicit wait header automatically waits for **`snapshot`**. When the HTTP response returns, the aggregate's snapshot already reflects the commit—so the very next list or detail query sees your own write with zero client-side polling, except when queries read a replica or a cached count ([Reading Your Own Writes](./read-models#reading-your-own-writes)).

- **Clear trade-offs**: Waiting for `snapshot` adds one fast local subscription hop after the log append. If the snapshot subscription lags past the timeout, the response reports `wow.wait.timeout` **along with `committed`**, so the caller knows the fact was safely persisted. If snapshots are disabled on an aggregate, the default falls back to `committed`.
- **Secondary query stores**: When snapshot queries read an Elasticsearch copy instead of the primary store, wait for `queryable` so reloaded lists include the write (on Elasticsearch, set `refresh: wait-for` as well, since its default `refresh: none` lags until the next index refresh: [Elasticsearch](../operate/elasticsearch#reading-your-own-write)).
- **Service-to-service boundary**: Commands sent between services over Kafka or the internal port (service mode) default to `committed` and stop at commit—callers that immediately read state pass the returned version as a minimum version ([Reading your own writes](./read-models#reading-your-own-writes)).

## Waiting for a Chain {#waiting-for-a-chain}

A **wait plan** can chain hops across sagas and bounded contexts. Over HTTP, pass a single header:

```http
Wow-Wait: committed > handled(payment/PaymentSaga.onOrderSubmitted) > committed(inventory)
Wow-Wait-Timeout: 10s
```

In Kotlin, you never hardcode subscription names as strings. The compiler generates type-safe wait constants on `<Context>Contract.Wait` in each context's API module:

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#wait-plan -->

```kotlin
/** A submission's plan to its chain's end: the order-process saga set the order awaiting its validation. */
val TO_VALIDATION: WaitPlan = WaitPlan.of(
    EshopOrderingContract.Wait.ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED,
    EshopOrderingContract.Wait.SNAPSHOT,
)
```

Five rules keep multi-hop chains predictable:

1. **Only a saga hop can continue a chain.** Subsequent hops apply to the commands that saga derived; projection and reactor hops terminate the chain.
2. **All derived commands must finish.** A saga hop advances once every command it derived reaches the next hop.
3. **Early termination is explicit.** If a saga handles a commit and intentionally emits no further commands (for example, payment declined), the wait finishes at that hop with `chainEnded: true` and remaining hops marked `pending`—never falsely reporting final success.
4. **Failures short-circuit immediately.** Any rejection or parked aggregate ends the wait at once with the exact error instead of waiting for timeout.
5. **Validated at admission and arrival.** Known contexts are checked against their Manifests before the command runs; hops for unknown contexts are checked when the chain arrives (unless `wow.wait.unknown-contexts: refuse` rejects them upfront).

Callers requesting `Accept: text/event-stream` receive live Server-Sent Events (SSE) as each hop completes; ordinary callers receive the final hop or first failure.

## Timeouts and Duplicates

Waits default to a 10-second timeout (capped by the service at 1 minute by default). **A timeout never means the command failed**—it only means the caller stopped waiting, and the response names the last hop reached (such as `committed`).

For duplicate requests (`Request-Id` already committed), Wow checks local subscription checkpoints and parked records to answer single-hop waits immediately; longer cross-context chains stop at `committed` marked as duplicate so the caller decides next steps.

## How a Wait Works {#how-a-wait-works}

Waits are **purely observational**—losing a wait signal never affects data durability or consistency. Signals are low-latency, best-effort, and never persisted to disk.

```mermaid
sequenceDiagram
    autonumber
    participant Caller
    participant A as Context A (Originating Node)
    participant B as Context B (Subscription / Command)
    Caller->>A: Command + Wait Plan: committed(A) > handled(B/…)
    A->>A: Register wait before dispatch (id, service, node, hops, deadline)
    A-->>B: Published stream / command topic carries wait context
    B->>A: Direct signal to originating node over internal port
    A-->>Caller: Chain complete (or SSE hop stream)
```

- **Registered before dispatch**: Early signals from fast downstream hops are buffered and replayed in chain order.
- **Direct one-hop signaling**: The wait context carries only `(service, nodeId)`—never a raw IP. Any downstream node resolves that pair via cluster membership and posts the signal straight back to the originating node's internal port, bypassing load balancers.
- **Zero handler overhead**: Subscriptions emit signals after processing, completely outside checkpoint commits and retry budgets.
- **Internal-only security**: The signal endpoint lives exclusively on the internal port so external callers can never forge command outcomes ([The internal port](./identity#the-internal-port)).

## Go Deeper

- Send commands with wait plans from TypeScript: [Send Commands](../typescript/commands)
- Use `Wow-Wait` headers and SSE streams over HTTP: [Serve and Call the HTTP API](../guide/http)
- Understand wait boundaries in service calls: [Call Other Services](../guide/calling-services)
- See the exact `Wow-Wait` header grammar, hop limits, and SSE wire framing: [HTTP API (`Wow-Wait`)](../reference/http#wow-wait), [Retry and Idempotency](../reference/retry-and-idempotency)
