---
title: Waiting for Outcomes
description: What a caller can wait for after sending a command, why the default is the snapshot, and how a wait follows a chain of commands across contexts.
---

# Waiting for Outcomes

Sending a command and knowing what came of it are two different things. A command can be admitted, committed, and then handled by any number of subscriptions, some of them in other contexts. This page explains what a caller can wait for, what the default is, and how a wait works.

## Three stages

| Stage | What has happened |
| --- | --- |
| `accepted` | The command passed admission. It is durable only when it was written to a Kafka command topic. |
| `committed` | The command's events are appended to the log, or the command was settled without appending: a rejection, no change, or a duplicate. |
| `handled(subscription)` | A named subscription has handled the commit. The subscription may be in another context. |

`snapshot` is short for `handled(wow.snapshot)`: the built-in subscription `wow.snapshot`, which writes snapshots, has written this commit to the aggregate's own snapshot store. `queryable` is short for `handled(wow.queryable)`: the store the aggregate's snapshot queries read has the commit, its copy where its queries read another store ([Elasticsearch](../operate/elasticsearch#reading-your-own-write)), else its own store, at the same moment as `snapshot`. `handled(snapshot)` names an application subscription called `snapshot`. A subscription's kind, projection, saga or reactor, comes from the Manifest, so it needs no stage of its own.

Stages travel in lowercase, as every value Wow puts on the wire does: in the `Wow-Wait` header, in a result's `hop.stage`, and in the TypeScript client's `WaitPlan`. Kotlin names them `Stage.ACCEPTED`, `Stage.COMMITTED` and `Stage.HANDLED`, and builds hops with `Hop.accepted()`, `Hop.committed()`, `Hop.handled(subscription)`, `Hop.snapshot()` and `Hop.queryable()`. The header's keywords are read in any case, but a stage in JSON is read only in lowercase, and a stage a newer writer adds is read as unknown rather than refused.

## The default is the snapshot

A command that names no wait waits for `snapshot`; one that goes to [another service](#to-another-service) waits for `committed`. When a wait for `snapshot` returns, the snapshot already holds the commit's version, so a query the caller sends next sees its own write. This is what most callers want: a form that saves and then shows the saved record, a test that sends a command and then reads the state. The commit is durable when it is reported. On PostgreSQL, when a context keeps its log and all its snapshots on one store, its snapshot is visible at once but durable only with the next commit that waits for its flush, a few hundred milliseconds at most: a crash of PostgreSQL in that moment loses snapshots after the last durable checkpoint, which the snapshot subscription then writes again. A context split over stores writes each snapshot durably.

The default costs a little. The answer comes after the snapshot subscription has handled the commit, not right after the append. If the snapshot subscription is behind, the default wait times out; the result then says that the command reached `committed`, so the caller knows the fact is committed. If it has parked the aggregate, the wait fails at once with `wow.subscription.parked`. An aggregate whose snapshots are turned off has no snapshot stage, and its default wait is `committed`. Only the default falls back this way: a caller that asks for `snapshot` on such an aggregate is refused at admission.

For an aggregate whose snapshot queries read a copy on another store, `snapshot` does not reach the copy: a list the caller reloads next may not hold the commit yet. Such a caller waits for `queryable`, which ends once the copy has the commit, later than `snapshot`. For an aggregate whose only snapshot store is Elasticsearch, `snapshot` and `queryable` are one wait, ended when the index holds the commit: a read by id then has it, and a list has it only with `refresh: wait-for` on that store ([Elasticsearch](../operate/elasticsearch#only-snapshot-store)).

A caller that needs less can wait for `committed` or `accepted`; one that needs more can name a later stage or a chain.

### To another service

A command that a service sends to another through its command topic, or to its internal port (the command client's service mode, the default), is followed to its commit and no further. One that names no wait returns at `committed`, so a query the caller sends next may not see the write yet: read the aggregate's state at the version the result returned ([Reading your own writes](./read-models#reading-your-own-writes)). One whose plan goes past the commit, with a `handled` hop, `snapshot` and `queryable` among them, or a hop in another context, is refused with `wow.wait.invalid` before it is sent. The public routes, which clients call and a service calls in user mode, follow every plan ([Call Other Services](../guide/calling-services#how-far-a-wait-goes)).

## Waiting for a chain

A wait plan is a chain of hops. Each hop is a stage, with a context and, for `handled`, a subscription. For example: the order is committed, then the payment context's saga has handled it, then the command that saga sent is committed in the inventory context.

Over HTTP, the chain is a request header: `Wow-Wait: committed > handled(payment/PaymentSaga.onOrderSubmitted) > committed(inventory)`, with `Wow-Wait-Timeout: 10s`. A hop without a context is in the command's own context; `handled(context/subscription)` sets the context apart with `/`, since a subscription's name (`Processor.function`) holds a dot. The commands along a chain are related by the id of the root command, so a hop recognizes the commands that belong to the wait.

In Kotlin a plan chains the hops a context's `<Context>Contract.Wait` holds, generated in its api module: one per stage of the context, and one per subscription its contract lists that handles a commit (a saga's `@OnRejected` handler alone has none: the rejection it handles ended the wait), so no subscription's name is written by hand ([The contract code of the api module](../guide/generated-code#the-contract-code-of-the-api-module)). The ordering's tests wait for its saga and its snapshot so:

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#wait-plan -->

```kotlin
/** A submission's plan to its chain's end: the order-process saga set the order awaiting its validation. */
val TO_VALIDATION: WaitPlan = WaitPlan.of(
    EshopOrderingContract.Wait.ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED,
    EshopOrderingContract.Wait.SNAPSHOT,
)
```

The snapshot after a saga's hop is that of the context the saga's commands go to, since the hops after it apply to those commands, and a hop's own context is named, not inferred: `OrderProcessSaga.onOrderSubmitted` sends `AwaitStockValidation` to the order itself, so `EshopOrderingContract.Wait.SNAPSHOT` follows it, while `OrderProcessSaga.onOrderAwaitingValidation` sends `ReserveStock` to the inventory, so its plan is `WaitPlan.of(EshopOrderingContract.Wait.ORDER_PROCESS_SAGA__ON_ORDER_AWAITING_VALIDATION, EshopInventoryContract.Wait.SNAPSHOT)`. A snapshot hop of the wrong context is refused at admission (below).

The rules for a chain:

- **Only a saga hop can be followed by another hop.** The hops after it apply to the commands that saga sent for this commit. A projection or reactor hop ends the chain.
- **A saga hop completes when every command it sent reaches the next hop.** The saga's signal lists the commands it derived. If it sent none, the hop completes at once.
- **A chain that ends early says so.** If a saga handles the commit and sends nothing, for example because a payment was declined, while the plan still has hops after it, the wait ends there. Its final result stays at the last hop actually reached, with its real status, marks `chainEnded`, and lists the hops not reached as `pending`. It is not reported as the success of the planned end.
- **A failure anywhere ends the wait at once.** If any hop is rejected or parks, the waiter gets the failure and its reason immediately, not after the timeout. So does a command a context's command topic delivers that is held behind an earlier command of its aggregate the intake parked: it is answered `wow.subscription.parked` at its `committed` hop, saying it was not executed and runs once the parked command is retried or skipped; sending it again with the same request id is safe.
- **A chain is checked at admission.** The plan is checked against the Manifests the node knows: a plan they show to be invalid is rejected before the command runs, not discovered at the timeout. A hop into a context the node knows no Manifest of is let through by default (`wow.wait.unknown-contexts: allow`) and checked where the chain arrives; if it is not there, the wait times out. A plan has at most 16 hops by default.

When the caller accepts `text/event-stream`, the edge sends one result for each hop as it is reached, and closes the stream after the last one. Otherwise it answers with the last hop's result or the first failure.

## Timeouts

A wait times out after 10 seconds unless the request names another timeout. The service caps every timeout, at one minute by default.

A timeout says only that the waiter stopped waiting. It does not mean the command failed. The result reports `wow.wait.timeout` together with the last hop that was reached, so the caller knows where the chain stalled: a command that timed out after `committed` is committed. The deadline travels with the command along the chain, and after it passes no hop sends a signal.

## Duplicates

A request that is a duplicate was committed earlier, and its later stages may have happened long ago, with their signals long sent. When the plan's only hop after `committed` is a subscription in the same context, the node checks its checkpoint and its parked aggregates: a subscription whose checkpoint is past the commit, and that has not parked the aggregate, has handled it. A longer chain, or a hop in another context, cannot be checked that way. The result then stops at `committed`, marked as a duplicate, and the caller decides what to do.

## How a wait works

A wait is an observation. It is not part of what makes the system correct: if a signal is lost, the waiter times out, and the facts are not affected. So signals are best effort: sent at low latency, sent again only after a transient failure while the wait lasts, and never stored. A succeeded HANDLED hop the plan names carries the results the command's decide function put, which come only with its commit. When the hop's signal arrives first, the hop is held for the commit for at most one second, and never past the deadline. A failed or rejected HANDLED hop is never held — it ends the wait at once — so it carries the commit's results only when the commit arrived before settlement. The commit's signal can be lost: the sender drops it when its queue is full, when it keeps failing, or when the origin refuses it, and the owner sends none when it cannot learn its own append's outcome. Then the hop is answered as reached when the second is up, without those results.

```mermaid
sequenceDiagram
    autonumber
    participant Caller
    participant A as Context A, originating node
    participant B as Context B, subscription or command
    Caller->>A: command, wait plan: committed(A) > handled(B/…)
    A->>A: register the wait: id, this service and node id, the hops left, the deadline
    A-->>B: published stream or command topic, carrying the wait context
    B->>A: signal, straight to the originating node
    A-->>Caller: the chain is complete
```

- **The wait is registered before the command is sent.** A later hop's signal can arrive before an earlier one's, for example when a derived command commits before the saga's own hop is reported. The originating node keeps early signals and replays them in chain order.
- **The wait context travels with the messages.** It is transport data. A command on a command topic carries it for a wait that ends at `committed` too; the log entry and the envelope of a published stream only when the wait goes past `committed`. Domain code never sees it.
- **A signal goes straight to the originating node.** The wait context names only that node's service and node id — never an internal address. The signalling node resolves that `(service, node)` to an internal `host:port` on its own side (from its live lease membership within the same service, or from peer discovery and `GET /wow/internal/members` across services), so a hop in any service reaches the origin in one step, without a load balancer and without relaying. A request that fails only for a moment, the node refusing connections or answering 503 while it starts or is replaced, invalidates the cached address on connection failure and is sent again with a short backoff while the wait lasts; the node takes a signal it receives twice once. If the node has gone or cannot be resolved, the caller's connection has gone with it, and the signal is dropped.
- **Signals do not slow the handlers down.** A subscription sends its signal after it has handled an entry, outside its checkpoint and its failure handling.
- **Signals stay inside.** The signal endpoint is on the internal port only, never on the public one: if signals could arrive from outside, anyone could fake the result of any command. The network policy that lets only the platform's own pods reach the internal port is its boundary, and it takes a signal from any service of the system that names itself (`Wow-Service`). See [Identity, tenancy and access](./identity#the-internal-port).
