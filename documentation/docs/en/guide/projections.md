---
title: Projections and Reactors
description: Write a read model from committed events with a projection, act on them with a reactor, keep both idempotent, choose where they start, and test them.
outline: deep
---

# Projections and Reactors

Building read models and external notifications normally means hand-wiring message consumers, checkpoint tables, and dead-letter queues where a single poison event stalls an entire partition. Wow turns every `@Projection` and `@Reactor` into a durable, replayable subscription with **per-aggregate parking**, declarative retry budgets, and deterministic invocation keys for downstream idempotency.

Both follow an aggregate's committed events and return nothing: a **projection** updates a read model (such as a denormalized table), while a **reactor** triggers an external side effect (such as sending a notification or calling a third-party system). Processors that send commands are sagas instead: [Write a Saga](./sagas). This page writes one of each for eShop's order; see [Subscriptions, Failures and Replay](../concepts/subscriptions) for the delivery model.

## Do you need a projection?

Every aggregate already keeps a snapshot of its state, and the snapshot is queryable. Write a projection when the read model needs another shape than the state (a row per buyer, a summary across aggregates), or another store (a search index, a table another system reads).

## Write a projection

A projection is a class annotated `@Projection`. Each handler, annotated `@OnEvent`, takes a committed event; its dependencies are the constructor's parameters, bound from the application's beans:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSummaryProjection.kt#project -->

```kotlin
@Blocking
@OnEvent
fun onEvent(event: StateEvent<OrderState>) {
    val state = event.state
    summaries.save(
        OrderSummary(
            tenantId = event.ref.tenantId,
            orderId = event.ref.id,
            buyerId = event.scope.ownerId,
            status = state.status,
            totalAmount = state.totalAmount,
            units = state.quantities().values.sum(),
            updatedAt = event.commitTime,
        ),
        version = event.version,
    )
}
```

- `StateEvent<OrderState>` calls the handler once for each commit of every order, with `state` the order's state after the commit. Take `StateTypedEvent<S, E>` instead to be called only for the events of type `E`, once per such event.
- A deletion is a commit too: every aggregate takes `DeleteAggregate` unless it narrows its `lifecycle`, and a `StateEvent<S>` handler receives that commit with the state as it was and `event.events` holding `AggregateDeleted`. A read model that must not show deleted aggregates marks the row as deleted there, instead of removing it, so that the version guard keeps working, and takes the mark off at `AggregateRestored`.
- A `StateEvent<S>` handler takes every commit, decoded and with its state read. One that names its event (`E`, or `StateTypedEvent<S, E>` when it needs the state) is passed over for a commit without one, before that work, its position still moving on. So name the event a projection reads; an operator then sees no `handle <subscription>` span and no `wow.subscription.lag` sample for a commit it does not take.
- `scope.ownerId` is the aggregate's owner after the commit, here the buyer; `commitTime` is when it committed.
- `@Blocking` runs the handler on a virtual thread, since it writes to a store outside Wow. A handler may also be `suspend`, or return a Reactor `Mono`.
- The handler is a subscription of its own, `OrderSummaryProjection.onEvent`.

## Keep it idempotent

A commit may be handled more than once: after a failed attempt, a replay, or a lease handover between nodes. A projection's write is therefore guarded by the version it writes, so handling a commit again, or an older commit late, never replaces a newer row. The order summaries keep the newest version of each order:

<!-- sample: examples/eshop/ordering/ordering-server/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingPorts.kt#save -->

```kotlin
override fun save(summary: OrderSummary, version: Int) {
    summaries.merge(summary.tenantId to summary.orderId, Versioned(version, summary)) { saved, newer ->
        if (newer.version > saved.version) newer else saved
    }
}
```

In SQL the same guard is an upsert that only updates a row whose version is lower than the commit's.

## Write a reactor

A reactor is a class annotated `@Reactor`. Its handlers take the same events, and the context gives each call an idempotency key for the outside call:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/ShipmentNotifier.kt#notifier -->

```kotlin
/**
 * Tells the buyer of a shipped order that it is on its way. The notification service is a remote call that may be
 * slow or briefly down, so the reactor gives it its own budget: five attempts, from one second apart up to thirty, and
 * ten seconds for each, before the order is parked for the handler in the failure ledger. A buyer the service does not
 * know is a failure no retry can fix, so it parks the order at once.
 *
 * A reactor starts at the end of the log: deploying it does not notify the buyers of the orders shipped before.
 */
@Reactor
@Retry(
    maxAttempts = 5,
    initialBackoff = "1s",
    maxBackoff = "30s",
    timeout = "10s",
    unrecoverable = [UnknownBuyerException::class],
)
class ShipmentNotifier(private val notifications: BuyerNotifications) {
    @OnEvent
    suspend fun onOrderShipped(event: StateTypedEvent<OrderState, OrderShipped>, context: SubscriptionContext) {
        val buyer = event.scope.ownerId ?: return
        notifications.orderShipped(buyer, event.ref.id, key = context.invocationKey)
    }
}
```

`context.invocationKey` stays identical every time the same handler processes the same commit—pass it to the external system as an idempotency key so a retried delivery sends the notification once:

- **Format:** `executionId` (`context.subscription:ref@version`, where the subscription's context holds no dot and `ref` is `context.aggregate/tenant/id`) for a whole-stream handler, or `executionId:position` for a single-event handler (where `position` is the event's 0-based stored position in the commit, counting earlier retired events on own-context logs and equal to `eventIndex` when none were retired).
- **Collision-free escaping:** `%` and `:` in the subscription name, and `%` and `/` in the tenant or id, are percent-escaped (`%25`, `%3A`, `%2F`) so no two executions share a key; names without those characters stay verbatim.
- **Retry budget:** `@Retry` configures the reactor's own backoff, timeout, and unrecoverable exceptions; see [Failures and Retries](./failures) and [Retry and Idempotency](../reference/retry-and-idempotency).

## Where they start

A subscription that has no checkpoint yet in a partition starts by its kind:

| Kind | Starts | So that |
| --- | --- | --- |
| Projection | At the beginning of the log | Deploying it fills its read model with the history |
| Projection, on another context's stream | At the beginning of the topic | It fills its read model with what was published before |
| Reactor | At the end of the log | Deploying it does not notify anyone about the past |
| Reactor, on another context's stream | Where its service joins the stream: at the beginning when no other subscription of the service has read it yet, else at the end (`JOIN` in the Manifest) | A service that joins later still gets what was published before, and a reactor added later does not act on the history again |

Override the default with `@OnEvent(start = ...)` or the host key `wow.subscriptions.[<context>.<processor.function>].start`, accepting `beginning`, `end`, or an ISO-8601 instant:

- **Instant start semantics:** Starts at each partition's first entry (in log order) whose written time is at or after the instant, then processes every entry after it regardless of written time—written times are not monotonic along the log, and an imported commit's written time is when the import ran, not its declared commit time ([Import from Another System](./importing#what-the-declared-time-changes)). If no entry meets the instant yet, the subscription starts at the end.
- **First-start scan:** To locate that entry, the first start in a partition scans from the beginning without handling earlier entries, so on a long log it takes some time; the node logs when the scan begins and ends. The scan runs beside the partition's other work: the node starts, takes commands, and runs its other subscriptions meanwhile. Subscriptions that start at one instant share a scan, and the node runs at most `wow.subscription.max-catch-ups` scans at once across all its logs and topics, with permits of their own so scans do not block catch-ups. The start is saved as the checkpoint only once found, so a node stopped before that scans again; until then the subscription never reads as caught up: its `wow.subscription.backlog` stays above 0 and its `wow.subscription.progress` at 0.
- **Checkpoints always win:** Start settings only apply before the subscription has a checkpoint; once checkpointed, it always resumes from its checkpoint.

## Rebuild a read model

Because a projection's position is its checkpoint, its read model can always be rebuilt from the log. To change a read model's shape, deploy the new projection under a new name: it starts at the beginning, catches up, and the reads switch to its store once it has. Then remove the old one ([Rebuild and Replay](../operate/replay#a-read-model-a-new-subscription) explains how to record the removal in the Manifest baseline). [Subscriptions, Failures and Replay](../concepts/subscriptions#replay-and-backfill) describes the options.

## Test them

`projectionSpec` and `reactorSpec` hand the generated handlers committed events, and the test checks what the fake port then holds. Handing the same commit twice is how a test shows that a projection is idempotent:

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSummaryProjectionTest.kt#test -->

```kotlin
@Test
fun `the same commit handled again should save the same summary`() = projectionSpec(handlers) {
    submitted()
    whenEvent(OrderAwaitingValidation, by = AwaitStockValidation::class)
    // A subscription hands a commit at least once: the same commit again saves the same summary, at its version.
    whenRedelivered()
    saved.distinct().size.assert().isEqualTo(1)
}
```

[Test Domain Code](./testing#projections-and-reactors) describes the specs.
