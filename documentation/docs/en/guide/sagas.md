---
title: Write a Saga
description: Build stateless, deterministic, replay-safe workflows without manual outbox or idempotency tables — deriving commands, handling receipts and rejections, calling peers, and scheduling deadlines.
outline: deep
---

# Write a Saga

Cross-aggregate and cross-service workflows usually force teams to maintain transactional outbox tables, correlation state machines, and hand-rolled idempotency keys. In Wow, **a saga is stateless, deterministic, and replay-safe out of the box**: it reads committed events from the log and returns commands, while the runtime guarantees delivery, derives deterministic request IDs, and deduplicates retries automatically.

This guide builds the eShop's order process. For the underlying delivery model, see [Subscriptions, Failures and Replay](../concepts/subscriptions).

## Derive commands from events

Annotate a class with `@Saga` and each handler with `@OnEvent`. A handler takes a committed event (and optionally `SagaContext`) and returns one or more `CommandRequest`s:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#derive -->

```kotlin
@OnEvent
fun onOrderSubmitted(
    event: StateTypedEvent<OrderState, OrderSubmitted>
): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
```

- **Name the specific event type whenever possible.** Prefer `StateTypedEvent<S, E>` (or bare `E`) over `StateEvent<S>`: commits without `E` are skipped *before* decoding state, saving CPU and avoiding noise in traces and lag metrics. Access attributes (`@Access`) live directly on `event.state` as of the commit, so you never read a lagging snapshot.
- **Return types.** Return a single `CommandRequest`, a collection (`List`, `Iterable`, `Sequence`, `Flow`, or Reactor `Mono`/`Flux`), or `null` / `emptyList()` / `Unit` for no action.
- **Contract declaration (`@Sends`).** When the return type names concrete command classes (e.g., `CommandRequest<ReserveStock>`), KSP records them automatically. For wildcard returns (`List<CommandRequest<*>>`), declare `@Sends(derives = [...])` so the Manifest knows every target and `Wow-Wait` can follow the chain. Sending an undeclared command class parks the aggregate immediately.
- **Naming & checkpoints.** Each handler runs as its own subscription `<processor>.<function>` (override with `@Name("…")` when refactoring so you preserve its checkpoint). Constructor parameters are injected from Spring beans. Names follow `[A-Za-z][A-Za-z0-9_-]*` ([Write an Aggregate](./aggregates)).

## Build the commands {#build-the-commands}

Import `me.ahoo.wow.api.client.toCommandRequest` to construct derived requests:

| Expression | Target |
| --- | --- |
| `body.toCommandRequest(id)` | Aggregate `id` of the type deciding `body` in the commit's tenant |
| `body.toCommandRequest()` | Creates a new aggregate (server assigns ID), or targets the aggregate named by `@AggregateId` in `body` |
| `body.toCommandRequest(to = ref)` | Exact `AggregateRef` (any aggregate type and tenant) |
| `body.toCommandRequest { type(type) }` | Creates a new aggregate of explicit `type` |

Inside the builder block you can also set `targetTenant`, `targetScope` (`TargetScope.of(tenant, scope)`), `requestId`, and `expectedVersion`. Commands with `@AggregateId` in their body need no explicit ID.

### Deterministic request IDs & idempotency

Every derived command automatically receives a deterministic `wow:` request ID computed from `(subscription, source ref, source version, event stored position, target ref, command stable wire name, business key)` — where the stable wire name is the command's first `@Alias` when declared, else its current name or system name (never its JVM class name, so moving packages or renaming with `@Alias` preserves the same ID), and per-event handlers use the event's 0-based stored position in the commit (counting earlier retired events; `ExecutionSagaContext.derivedId(…, eventIndex = position)`). Retries and replays therefore always produce the exact same request ID and targets execute it once ([Retry and Idempotency](../reference/retry-and-idempotency)).

- **Inherits caller scope:** Derived commands carry the commit's operator, owner, and space (so a basket checkout creates an order owned by that buyer). Because derived commands are trusted, test target selection in `sagaSpec`.
- **No waits inside derived requests:** Setting `wait` or `timeout` on a derived request fails the handler.
- **Never target a randomly drawn ID:** Using `context.ids.next()` as a target aggregate ID produces a different request ID on retry, so Wow rejects it immediately (`IllegalArgumentException`) and parks the source aggregate. Instead, derive the target ID from the source aggregate ID, an event business key, or `context.ids.deterministic(type, key, …)` (`Ids.deterministic(...)`) — or omit the ID on a creating command and act on the created aggregate from `@OnCommitted`.

### Several commands to one target {#several-commands-to-one-target}

If one handler sends multiple commands of the same type to the *same* target aggregate, give each a stable business key via `requestId(...)` (otherwise the handler fails and parks to prevent non-deterministic ordering):

<!-- sample: fragment -->

```kotlin
@OnEvent
fun onOrderPlaced(event: StateTypedEvent<OrderState, OrderPlaced>): List<CommandRequest<Reserve>> =
    event.event.lines.map { line ->
        Reserve(line.sku, line.quantity).toCommandRequest("warehouse-1") { requestId(line.sku) }
    }
```

## Where the commands go

| Target context | Delivery mechanism | Saga hop completes when |
| --- | --- | --- |
| Same context | Executed directly on the node | Command is committed |
| Another context | Published to `wow.<context>.commands` (Kafka) | Broker acknowledges the record |

Services receiving cross-context commands enable `wow.kafka.command-intake.enabled: true`. Any node whose sagas send cross-context commands requires Kafka (`wow.kafka.bootstrap-servers`) in production ([Kafka](../operate/kafka)).

## Order between handlers {#order-between-handlers}

By default, each `@OnEvent` handler has its own independent subscription and checkpoint. Within one handler, an aggregate's commits run strictly in version order; **across two separate handlers, there is no ordering guarantee**. After a backlog or retry, `onOrderCancelled` can deliver `ReleaseReservation` *before* `onOrderAwaitingValidation` delivers `ReserveStock`:

<!-- sample: fragment -->

```kotlin
@OnEvent
fun onOrderAwaitingValidation(
    event: StateTypedEvent<OrderState, OrderAwaitingValidation>
): List<CommandRequest<ReserveStock>> = event.state.quantities().map { (productId, quantity) ->
    ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
}

@OnEvent
fun onOrderCancelled(
    event: StateTypedEvent<OrderState, OrderCancelled>
): List<CommandRequest<ReleaseReservation>> = event.state.products().map { productId ->
    ReleaseReservation(event.ref.id).toCommandRequest(productId)
}
```

### Share one ordered subscription {#share-one-ordered-subscription}

When multiple typed `@OnEvent` handlers on the same `@Saga` read the same source aggregate and their derived commands must arrive in commit order, group them under `@OnEvent(subscription = "…")`:

<!-- sample: fragment -->

```kotlin
@OnEvent(subscription = "stock")
fun onOrderAwaitingValidation(
    event: StateTypedEvent<OrderState, OrderAwaitingValidation>
): List<CommandRequest<ReserveStock>> = event.state.quantities().map { (productId, quantity) ->
    ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
}

@OnEvent(subscription = "stock")
fun onOrderCancelled(
    event: StateTypedEvent<OrderState, OrderCancelled>
): List<CommandRequest<ReleaseReservation>> = event.state.products().map { productId ->
    ReleaseReservation(event.ref.id).toCommandRequest(productId)
}
```

- **Rules:** Sagas only, at least two typed handlers (`StateTypedEvent<S, E>` or `E`; not `StateEvent<S>`), sharing the same source aggregate, state type, `start`, and `@Retry` budget. The compiled subscription name is `<processor>.<subscription>` (`OrderProcessSaga.stock`), while each member keeps its own `@Name`, deterministic execution ID, receipt routing, and `handled` wait hop.
- **Dispatch & parking:** Events in a commit run in order across matching members, and derived commands execute once after all members finish. Unrelated commits are still skipped before reading state. One retry budget and failure-ledger entry (`OrderProcessSaga.stock`) governs the group.
- **Alternatives for ordering:** Handle a common sealed event supertype in one handler, trigger the second step from the first step's committed event or `@OnCommitted` receipt, or leave a "prerequisite missing" rejection unaccepted so parked retries replay once the prerequisite commits.

<details>
<summary>Rolling-upgrade and migration rules for shared subscriptions</summary>

- **Creating a new shared subscription (additive):** Grouping existing standalone handlers into a brand-new shared subscription is additive in `checkWowManifest`. When the new subscription starts without a checkpoint (and no explicit `start` override), it starts from the lowest former checkpoint of its members and automatically adopts any entries parked under the members' former names on partition start and parked scans (`wow.subscription.parked.scan-interval`). Deterministic request IDs deduplicate any re-handled commits cleanly.
- **Moving into an existing shared subscription (breaking):** Moving a handler into an already-running shared subscription skips commits between the handler's checkpoint and the shared subscription's checkpoint (`GET /wow/ops/subscriptions`). Deploy with prior nodes stopped once caught up, and record the break with a new major or `-Pwow.manifest.allowBreaking`.
- **Removing a member from a shared subscription (breaking):** During a mixed-version rollout, older nodes running the shared subscription would adopt the removed handler's parked entries and resolve them without running the standalone handler. Stop prior-release nodes before deploying and record the break explicitly.

</details>

## Learn that a command succeeded

By default, a derived command sends no reply back to the saga. Choose the pattern that matches your workflow:

1. **Follow the target's events (recommended):** Subscribe to the business event the target commits — locally or via a peer's published stream ([Publish and Consume Streams](./published-streams)):

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

```kotlin
@OnEvent
fun onPaymentSucceeded(
    event: StateTypedEvent<PaymentState, PaymentSucceeded>
): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
```

2. **Set a compensating deadline:** When a response might never arrive, schedule a timeout command and cancel it on success — in the same handler (or shared subscription) so cancel never overtakes schedule:

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.subscribe.schedule

private const val STOCK_DEADLINE = "stock-deadline"

@OnEvent
@Sends(derives = [ReserveStock::class], schedules = [CancelOrder::class])
fun onStockValidation(
    event: StateTypedEvent<OrderState, StockValidation>,
    context: SagaContext,
): List<CommandRequest<ReserveStock>> = when (event.event) {
    OrderAwaitingValidation -> {
        context.schedule(STOCK_DEADLINE, ScheduleRule.after(10.minutes), CancelOrder("No stock in time."), event.ref.id)
        event.state.quantities().map { (productId, quantity) ->
            ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
        }
    }
    OrderStockConfirmed -> {
        context.cancelSchedule(STOCK_DEADLINE, event.ref)
        emptyList()
    }
}
```

### Opt in to a receipt {#act-on-a-command-s-success}

When the target's stream is not published to you — or you need confirmation even for `Decision.NoOp` / duplicate commits — add an `@OnCommitted` handler taking `CommandReceipt.Committed<C>`:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#committed -->

```kotlin
/** A product the inventory reserved confirms it on the order that asked for it. */
@OnCommitted
fun onReserveCommitted(
    committed: CommandReceipt.Committed<ReserveStock>
): CommandRequest<ConfirmOrderStock> =
    ConfirmOrderStock(committed.ref.id).toCommandRequest(committed.source.id)
```

On first handling, only command classes with an `@OnCommitted` handler request commit receipts (zero overhead for all other commands); a parked retry of a log saga also requests commit receipts for the version it is parked at so its awaited retries settle once the target commits. Cross-context receipts return on `wow.<sender>.receipts` carrying `source`, `ref`, and result metadata (never target state). Commands derived *inside* `@OnCommitted` or `@OnRejected` never request receipts of their own.

## Handle a rejection {#handle-a-rejection}

A proven rejection of a derived command (`COMMITTED`/`HANDLED`, or `wow.command.request-voided`) is a business outcome, not a retryable crash. Handle it with `@OnRejected` taking `CommandReceipt.Rejected<C>` and return compensating commands (unproven admission refusals at `ACCEPTED`, such as authorization denials or unlocatable targets, retry as `wow.command.unknown` and park instead of compensating):

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#rejected -->

```kotlin
/** A product the inventory cannot reserve cancels the order that asked for it. */
@OnRejected
fun onReserveRejected(rejected: CommandReceipt.Rejected<ReserveStock>): CommandRequest<CancelOrder> =
    CancelOrder("${rejected.ref.id} cannot be reserved: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

- **At-least-once delivery:** The runtime hands each rejection over at least once (re-running on retry or an old receipt copy after restart); derived commands keep their deterministic IDs so they deduplicate, while any other side effect must be idempotent.
- **No silent drops:** Unlike Wow 9.x, any rejection without a matching `@OnRejected` handler **parks the saga's source aggregate** under the deriving subscription (same-context or cross-context via `wow.<sender>.receipts`), so nothing is ever lost quietly. Services whose sagas send cross-context commands therefore need a receipts topic ([Kafka](../operate/kafka#creating-topics)).
- **Explicitly accept expected no-op rejections:** Call `rejected.accept(code, …)` to acknowledge rejection codes that need no compensation (logged at `INFO` under `wow.saga.rejection`). Any unlisted code still parks the aggregate immediately:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#release-rejected -->

```kotlin
/**
 * A release the inventory rejects for a product it has no stock of needs no compensation: that product reserved
 * nothing either, so the handler accepts that code and derives nothing. Any other code is one it does not expect:
 * the order parks at once, its reason naming the code, as without a handler.
 */
@OnRejected
fun onReleaseRejected(rejected: CommandReceipt.Rejected<ReleaseReservation>) =
    rejected.accept(FrameworkCodes.AGGREGATE_NOT_FOUND)
```

- **Wildcard & compensation boundaries:** `CommandReceipt.Rejected<*>` / `Committed<*>` catch all commands of the saga. Avoid returning bare `Unit` without `rejected.accept(...)` — that swallows unexpected rejections. A compensation is never compensated: if a command derived inside `@OnRejected` or `@OnCommitted` is itself rejected, the aggregate parks (marked unrecoverable for cross-context receipts). Multi-step compensations should trigger from the first compensation's committed event in an `@OnEvent` handler.

## Call another context synchronously {#call-another-context-synchronously}

When a peer being reachable is a precondition and the saga needs the committed result immediately (such as receiving a server-generated order number), use `context.call` (`import me.ahoo.wow.api.subscribe.call`):

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSaga.kt#call -->

```kotlin
@OnEvent
@Sends(calls = [SubmitOrder::class])
suspend fun onBasketCheckedOut(event: StateTypedEvent<BasketState, BasketCheckedOut>, context: SagaContext) {
    val checkedOut = event.event
    context.call(SubmitOrder(checkedOut.items.map { OrderItem(it.productId, it.unitPrice, it.quantity) }))
}
```

- Declare called commands in `@Sends(calls = [...])` (same-context and system commands must be derived, never called).
- `context.call` sends over the peer's internal port ([Configure a peer](./calling-services#configure-a-peer-over-http)) with a deterministic request ID and waits for commit. Retries return the exact same created aggregate.
- A proven rejection (`COMMITTED`/`HANDLED`, or `wow.command.request-voided`) throws `CommandRejectedException` (unhandled, it routes to `@OnRejected` or parks immediately; note that an admission-refused id-less creation voids its request ID atomically, so if an unhandled one parks due to a defective validator, recover by skipping the parked event, or assign a deterministic aggregate ID whenever operator fix-and-retry after parking is needed). An unproven admission refusal (such as an authorization denial, a `CommandTransformer` `RejectedException` or post-transform validation refusal, or a sharded job refusal at `ACCEPTED`) or transport/server failure throws `WowProblemException` and retries under the handler's budget ([Retry and Idempotency](../reference/retry-and-idempotency)).

## Schedule a command {#schedule-a-command}

Use `context.schedule(key, rule, command, id)` and `context.cancelSchedule(key, target)` (`import me.ahoo.wow.api.subscribe.schedule`), declaring scheduled command classes in `@Sends(schedules = [...])`. Schedules execute after returned commands in call order. Cancelling on a deleted target is a safe no-op; scheduling on a missing/deleted target returns a rejection routed to `@OnRejected` (or parks without one). Aggregates can also schedule directly from `DecideScope` ([Scheduled Commands](./scheduling)).

## Where a saga starts

- **Own context's log:** Starts at the **tail** (end) when no checkpoint exists, so deploying a new saga does not fire commands for historical events.
- **Another context's published stream:** Uses `JOIN` semantics — starts at the **beginning** if no subscription in this service has read that stream yet, or at the **tail** if the service already consumes it.
- Override per handler with `@OnEvent(start = ...)` or `wow.subscriptions.[<context>.<processor.function>].start`.

## Test it

Test derived commands, determinism (`expectDeterministic()`), rejections, receipts, and synchronous calls without a server using `sagaSpec` ([Test Domain Code](./testing#sagas)).

## Next

- [Publish and Consume Streams](./published-streams) — consume events from other bounded contexts.
- [Failures and Retries](./failures) — tune retry budgets and inspect parked aggregates.
- [Retry and Idempotency](../reference/retry-and-idempotency) — exact request-ID derivation and cross-layer retry matrix.
