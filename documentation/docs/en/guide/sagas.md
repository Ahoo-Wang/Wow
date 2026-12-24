---
title: Write a Saga
description: Derive commands from committed events, act on their success and their rejections, call another context synchronously, and schedule commands, with deterministic requests.
outline: deep
---

# Write a Saga

A saga turns what one aggregate decided into commands for others: an order awaiting validation reserves its stock, a confirmed reservation confirms the order, a refused one cancels it. The saga holds no state of its own. It reads committed events and returns commands, and the runtime sends them. This page writes the eShop's order process. [Subscriptions, Failures and Replay](../concepts/subscriptions) explains how a saga is delivered its events.

## Derive commands from events

A saga is a class annotated `@Saga`. Each handler, annotated `@OnEvent`, takes a committed event and, if it needs it, the `SagaContext`, and returns the commands it derives as `CommandRequest`s:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#derive -->

```kotlin
@OnEvent
fun onOrderSubmitted(
    event: StateTypedEvent<OrderState, OrderSubmitted>
): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
```

- **What it takes.** A `StateTypedEvent<S, E>` calls the handler once for each event `E` in a committed stream, with `event` that event and `state` the aggregate's state after the whole commit. A `StateEvent<S>` calls it once per stream, with all its `events`. The state type `S` selects the aggregates of the module's context whose state it is. The aggregate's access attributes are members of its state (`@Access`), so a saga reads them from `state`, as of the commit, rather than from the snapshot, which may lag behind it.
- **What it costs.** A `StateEvent<S>` handler takes every commit of its aggregates: each is decoded and its state read before the handler sees it. A handler that names its event (`E`, or `StateTypedEvent<S, E>` when it needs the state) is passed over for a commit without one, before that work: its position moves on, and a wait at its hop is answered at once. So name the event a handler acts on. An operator then sees no `handle <subscription>` span and no `wow.subscription.lag` sample for a commit the handler does not take.
- **What it returns.** One `CommandRequest`, several (a `List`, any `Iterable`, a `Sequence`, a `Flow`, or a Reactor `Mono` or `Flux`), or `null`, an empty list or `Unit` for none. The runtime turns each request into a deterministic command (below).
- **Which commands.** When the return type names the command classes (`CommandRequest<ReserveStock>`, a list of them, a sealed type), the compiler knows them. When it does not, as with `List<CommandRequest<*>>`, declare them in `@Sends(derives = [...])`, so the Manifest lists them and a wait can follow the saga into their contexts; a handler that does neither does not compile. The runtime holds the handler to them: sending a class it does not declare fails the handling for good, and the aggregate parks at once.
- **Its name.** Each handler is a subscription of its own, `<processor>.<function>`, with its own checkpoint, and nothing orders it with the saga's other handlers ([Order between handlers](#order-between-handlers)): `OrderProcessSaga.onOrderAwaitingValidation`. `@Name("…")` on the function names it instead, so renaming the function with `@Name("<its former name>")` keeps the subscription, its checkpoint and its executions. To order several typed handlers of one saga together without merging them into one function, give them the same `@OnEvent(subscription = "…")` ([Share one ordered subscription](#share-one-ordered-subscription)); `@Name` stays each handler's own name. The processor's name, each handler's name and any shared subscription's name follow the [rule of every name](./aggregates) (`[A-Za-z][A-Za-z0-9_-]*`).
- **Its dependencies.** The saga's constructor parameters, bound from the application's beans.

## Build the commands

| Request | Derives |
| --- | --- |
| `body.toCommandRequest(id)` | A command to the aggregate `id` of the type that decides `body`'s class, in the tenant of the commit |
| `body.toCommandRequest()` | A creating command to a new aggregate of that type, whose id the target gives it; a command whose body names its aggregate (`@AggregateId`), to that aggregate |
| `body.toCommandRequest(to = ref)` | A command to the aggregate `ref` names, of any type and tenant |
| `body.toCommandRequest { type(type) }` | A creating command to a new aggregate of `type`, whose id the target gives it |

`toCommandRequest` is a function of every command, imported from the client package: `import me.ahoo.wow.api.client.toCommandRequest`. Its block sets the request's other fields by the names of `CommandRequest.Builder`: `to(ref)`, `type`, `targetTenant`, `targetScope`, `requestId`, `expectedVersion`. `CommandRequest.of`, `CommandRequest.to` and the builder make the same request.

A command whose body names its aggregate ([Name the aggregate in the body](./aggregates#name-the-aggregate-in-the-body)) needs no id, in this context or another: a request that names one beside the body names the same aggregate, and one that names another, or a body that names a blank id, fails the handler. A request without a type finds the target's type from the commands each context declares: this service's own Manifest, and the contract each peer's api jar carries. The handler fails when no context on the class path decides the class, or when several aggregates do; give the request its type then. `targetScope` (`TargetScope.of(tenant, scope)`), or `targetTenant` alone, sends the command to another tenant or scope: a scope left out keeps the commit's, as a ref's tenant does (`to(ref)`). `expectedVersion` asks the target for that version.

Every derived command is deterministic:

- Its id and request id come from the execution (`subscription:ref@version`) and what it asks, prefixed `wow:`, which no caller's request id may start with: its target, its command's stable wire name (its first `@Alias` when declared, else its current name, or its system name — never its JVM class name, so moving packages or renaming with `@Alias` keeps the same id) and its business key. A handler that sends one command of a type to a target needs no key. One that sends several commands of one type to one target gives each a `requestId` of its own, a business key such as the item it is about ([below](#several-commands-to-one-target)), so that handling the commit again derives the same requests in whatever order the handler builds them, even when a read answers in another order, and each target decides each one once. Without them the handler fails unrecoverable and parks, its message naming the handler, the command type and the target. A handler of each event of a type (`@OnEvent` taking one event) tells its calls apart by their event's stored position in the commit (counting earlier retired events on own-context logs), so a call that sends one command to a target needs no key, however many such events the stream holds, and a key tells apart the commands of one call: two calls that key their commands by one value send two requests (a test computes such an id with `ExecutionSagaContext.derivedId(…, eventIndex = position)`). Two commands equal in type, target and body under two keys are two requests; a key handled again with another body is the same request, and its target answers it with the first one's commit, as any repeated request. The command's own request id is that derived id, never the `requestId` the request gives, and the derived id includes the commit being handled: a business key set there tells requests of one handling apart (of one call, for a handler of each event), and does not deduplicate the commands of two commits.
- It carries the operator, the owner and the space of the commit it is derived from. An aggregate it creates belongs to the same owner: a basket's checkout creates an order that belongs to the basket's buyer. Derived commands are trusted, so the target's scope guard does not check them: a wrong target is not refused. Test the targets in `sagaSpec`.
- The subscription sends it and waits for nothing: a request with a `wait` or a `timeout` fails the handler.
- `context.ids.next()` and `context.ids.next(type)` draw new ids on every handling, as the node's generators do. A derived command's request id comes from its target, the target's id included, so a command whose target is named by a drawn id would be another request each time the commit is handled, to another aggregate. Wow refuses it: a command a handler returns, schedules, cancels or calls whose target's id it drew via `context.ids.next` in the same handling fails the handler unrecoverable (an `IllegalArgumentException`), and the aggregate parks with a message saying what to do. Name the target by an id computed from what is handled — the source aggregate's id, a business key of the event, or `context.ids.deterministic(type, key, …)` (also callable statically as `Ids.deterministic(type, key, …)`, which computes a stable UUID from the length-prefixed aggregate type and business key parts and is accepted as a target id across retries, replays, nodes and `sagaSpec`) — or send the creating request without an id (its request id is the same on every handling, and the target's admission gives it the aggregate its first attempt created) and send what follows the creation from the `@OnCommitted` handler of its receipt, which names the aggregate created. A drawn id in a command's body is not refused. `sagaSpec` refuses the same way on the first handling.

### Several commands to one target {#several-commands-to-one-target}

An order whose lines reserve stock in one warehouse sends one reservation per line to the same aggregate, so each is keyed by the item it reserves:

<!-- sample: fragment -->

```kotlin
@OnEvent
fun onOrderPlaced(event: StateTypedEvent<OrderState, OrderPlaced>): List<CommandRequest<Reserve>> =
    event.event.lines.map { line ->
        Reserve(line.sku, line.quantity).toCommandRequest("warehouse-1") { requestId(line.sku) }
    }
```

Handling the commit again, after a reservation failed, reserves each sku once, whatever order the lines come in. The eShop's delivery job keys each stock receipt by its delivery note's number the same way ([Scheduling](./scheduling)).

## Where the commands go

| The target | How it is sent | The saga's hop is done when |
| --- | --- | --- |
| This context | The node decides it within the saga's handling | It is committed |
| Another context | Its command topic, `wow.<context>.commands` | The broker has it |

A service that executes the commands of other contexts sets `wow.kafka.command-intake.enabled: true`. A node whose sagas send another context's commands needs a command transport, Kafka (`wow.kafka.bootstrap-servers`) in production, and does not start without one. [Kafka](../operate/kafka) describes the topics.

## Order between handlers {#order-between-handlers}

Each handler is a subscription of its own, with its own checkpoint, so nothing orders two handlers of one saga, for one aggregate either. One handler takes an aggregate's commits in version order, and takes the next only once the commands it derived from the one before are done, as the table above says; a command topic keeps one aggregate's commands in the order they were sent ([Kafka](../operate/kafka#partitions)). Two handlers do not wait for each other. After a backlog (a restart, a deployment, a handler that is slow, retries or has parked the aggregate) both catch up at once, and the command one handler derives from a later event may reach its target before the command another handler derives from an earlier event.

Two handlers that send to one target show it, an order process written with a handler per event: it reserves an order's stock when the order awaits its validation, and releases it when the order is cancelled.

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

In a quiet system the reservations are sent long before any cancellation, and the commands arrive in order. After a backlog, an order cancelled while it awaits its validation may have its release reach a stock first: the stock holds nothing for the order yet, so the release changes nothing, and the reservation that follows holds the units for good, with no rejection and no parked entry. A step whose target rejects it while its prerequisite is missing fails the other way, as a stock rejects a `CommitReservation` with `no-reservation` when it holds nothing for the order: an `@OnRejected` handler that accepts every code drops that step, with an INFO line as its only trace ([Handle a rejection](#handle-a-rejection)).

### Share one ordered subscription {#share-one-ordered-subscription}

When several typed `@OnEvent` handlers of one `@Saga` read the same source aggregate and their derived commands must arrive in commit order, put them in one shared subscription with `@OnEvent(subscription = "…")`:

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

- **Declaration and rules.** Sagas only. The `@OnEvent` handlers of one `@Saga` that name the same `subscription` compile into one ordered subscription, `<processor>.<subscription>` (`OrderProcessSaga.stock`), while `@Name` stays each member's own name. Every member handles each event (`StateTypedEvent<S, E>` or `E`; `StateEvent<S>` is refused), and all members must share the same source aggregates, state type, `start` and `@Retry` budget. The shared name must differ from every handler name of the processor and have at least two members.
- **Dispatch and failure.** A commit's events are dispatched in order, and for each event every matching member runs in source declaration order; the commit's derived commands are executed once, after every member has run. The subscription's event filter is the union of its members' event types, so commits none of them takes are still passed over before state is read. One retry budget governs the whole handling of a commit, and a parked commit holds the source aggregate's later commits for every member. Across contexts, a shared subscription orders the arrival of its commands at each target aggregate, not their business success.
- **Identity, receipts and waits.** Each member keeps its own execution identity, `ExecutionId(context, "<processor>.<member>", ref, version)`, so every command id and request id it derives is identical to running it alone, and `@OnRejected` / `@OnCommitted` receipts still route by the member's name. The failure ledger, `wow.subscriptions.[<context>.<processor.subscription>].*` settings, metrics and spans name the shared subscription (`OrderProcessSaga.stock`); an unhandled cross-context rejection receipt for any member parks the source aggregate under the shared subscription. Every member's name remains a valid `handled` hop, answered by the shared subscription.
- **Seamless migration (taking over).** Moving existing standalone handlers into a shared subscription the baseline does not have yet is additive in `checkWowManifest`. When the shared subscription starts in a partition where it has no checkpoint of its own and no operator `wow.subscriptions.[<context>.<processor.subscription>].start` override is set, it reads its members' former checkpoints there and starts at the lowest of them. Any commits re-handled between the former checkpoints derive the exact same deterministic request ids, so targets deduplicate them without losing or repeating commands. An operator's `start` decides where the shared subscription reads from, and then the former checkpoints are not read; it does not decide what becomes of the members' parked aggregates.
- **Parked aggregates under a former name.** Whatever its checkpoint or its `start` says, the shared subscription takes the entries parked under its members' former names over into its own ledger entry, at every start of a partition and at every scan of the parked entries (`wow.subscription.parked.scan-interval`). Each is retried under the shared name and holds the aggregate's later commits for every member. In a rolling upgrade a node of the release before still runs the member alone: it parks under the member's name, which the next start or scan of a node of the new release takes over, and while it reads a partition it does not hold the aggregates parked under the shared name. A rollback to a release that does not have the shared subscription leaves what the shared subscription holds parked under its name: that release does not retry it, and reports it at its first start as left under a name it no longer has. A release before that has the shared subscription retries and resolves it without the moved handler, as the next item says.
- **Moving into a shared subscription that already runs.** Into a shared subscription the baseline already has, the move is breaking: that subscription reads on from its own checkpoint, so the commits between the handler's former checkpoint and the shared subscription's, in each partition, are not handled by that handler. A node of the release before that runs the shared subscription retries and resolves its parked aggregates, those taken over from the handler included, without the handler. `GET /wow/ops/subscriptions` shows both positions. Deploy the move with every node of the release before stopped, once the handler stands at or past the shared subscription in every partition; while commands are written nobody can know that at the instant of the deploy, so a new major version, or `-Pwow.manifest.allowBreaking`, records the move once that loss is accepted.
- **Leaving a shared subscription.** Removing a member handler from a shared subscription is breaking too. In a rolling upgrade, nodes of the new release park the standalone member's failures and rejection receipts under the member's own name; nodes of the release before still run the shared subscription with that member and, at every start and parked-entry scan, adopt those entries into the shared subscription's ledger entry. When a partition then passes to a node of the new release, its shared subscription no longer includes the member: it retries and resolves those adopted entries without the member, so the standalone handler never sees them. Deploy the change with every node of the release before stopped, or keep the member in the shared subscription; record the break with a new major version or `-Pwow.manifest.allowBreaking` once that stop is planned.

Other ways to order dependent steps:

- **One handler over a sealed parent or `StateEvent<S>`.** Its subscription keeps the order too. A handler of the whole commit (`StateEvent<S>`) dispatches on each event's type, or a handler of `StateTypedEvent<S, E>` takes a common sealed supertype `E` declared beside the events in the api. When the events come from another context whose api has no sealed parent over them, or when you want to keep typed handlers and migrate live checkpoints without draining writes, prefer `@OnEvent(subscription = "…")` above.
- **A dependent step is derived from the event its prerequisite commits**, when the saga reads the target's stream, or from the prerequisite's receipt in an `@OnCommitted` handler ([Opt in to a receipt](#act-on-a-command-s-success)): it then follows its prerequisite whichever handler runs ahead, as for the commands of one handler ([Handle a rejection](#handle-a-rejection)).
- **A rejection that means "not there yet" is not accepted.** The handler names the codes it accepts with `rejected.accept(code, …)` and leaves that one out: the source aggregate parks under the subscription of the handler that derived the command (or its shared subscription), at that execution's version, and is retried automatically (`wow.subscription.parked.*`: first after three minutes, doubling, ten retries, set per subscription with `wow.subscriptions.[<context>.<processor.function>].parked.*`). The retry runs that handler again, which derives the same command, and the target decides it anew, since a rejection without events commits nothing: once the prerequisite has committed, the command commits. That holds for a command to another context too: its rejection receipt parks the source aggregate under the deriving subscription rather than `wow.receipts.<context>`, so the retry runs the deriving handler again (and any later commits of that aggregate, with the same ids).

## Learn that a command succeeded

A derived command answers the saga nothing by default: the saga's hop ends once the command is committed in its own context, or once the broker has it for another. Its success already has a fact of its own, the events the target commits, so a saga learns of it the way it learns of anything:

- **Follow the target's stream.** Handle the event the success produces, as any other event. The payment saga requests a payment, and pays the order once that payment's own `PaymentSucceeded` is committed:

  <!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

  ```kotlin
  @OnEvent
  fun onPaymentSucceeded(
      event: StateTypedEvent<PaymentState, PaymentSucceeded>
  ): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
  ```

  A target of another context is followed on its published stream: the handler takes that context's event class, whose aggregate its contract names ([Publish and Consume Streams](./published-streams)).

- **Set a deadline.** When the success may never come, schedule the command that compensates, and cancel it when the success arrives. Both are steps at the order, the cancel depending on the schedule, so one handler takes both events, through their sealed supertype `StockValidation` (declared beside them in the api):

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

  Split into a handler of each event, the cancel could reach the order before the schedule after a backlog, cancel nothing, and leave the deadline set ([Order between handlers](#order-between-handlers)); it would then cancel an order whose stock was confirmed, since the eShop's `Order` takes `CancelOrder` until it is paid. The target schedules the command for itself, so it must decide it. A scheduled command the target refuses when it falls due is logged and not retried, and no `@OnRejected` sees it: cancel the schedule on the success, as above, or give the target a command it refuses by its state once the success is in. Any handler of the saga schedules and cancels, an `@OnRejected` or `@OnCommitted` one included.

- **A success that writes nothing** produces no event, so the saga sees nothing: a target that accepts a command with `Decision.NoOp` commits nothing. When someone must know, let the target decide a business event instead.

### Opt in to a receipt {#act-on-a-command-s-success}

A saga that must know that its own command committed, because the target's stream is not published to it or because the success produces no event, declares an `@OnCommitted` handler of the command's type. It takes a `CommandReceipt.Committed<C>` and returns the commands it derives in turn:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#committed -->

```kotlin
/** A product the inventory reserved confirms it on the order that asked for it. */
@OnCommitted
fun onReserveCommitted(
    committed: CommandReceipt.Committed<ReserveStock>
): CommandRequest<ConfirmOrderStock> =
    ConfirmOrderStock(committed.ref.id).toCommandRequest(committed.source.id)
```

`source` is the aggregate whose commit derived the command, here the order; `ref` is the aggregate the command was committed on, here the product's stock. Only the commands an `@OnCommitted` handler takes ask for a receipt of their commit, so no other command costs one; every command to another context asks for its rejection's receipt ([Handle a rejection](#handle-a-rejection)). A command that an `@OnRejected` or `@OnCommitted` handler derives asks for no receipt of its commit, even of a class an `@OnCommitted` handler takes: its commit is handed to no handler, in the saga's context or in another. A command to another context carries the request with it, and the target sends the receipt back on `wow.<sender>.receipts` once the command is committed. The receipt carries the command's result, not the target's state.

A receipt comes for a command the target accepted without change too (`Decision.NoOp`), with its version unchanged, and for one it had already committed, marked as a duplicate. An `@OnCommitted` handler, like an `@OnRejected` one, takes the `SagaContext` when it needs it: it derives, schedules and calls as an `@OnEvent` handler does, and declares what it sends in its own `@Sends`.

## Handle a rejection

A derived command may be refused: the stock is short, the order was cancelled meanwhile. A rejection is a business outcome, so the saga handles it in an `@OnRejected` handler of the command's type, which takes a `CommandReceipt.Rejected<C>` and returns the commands that compensate. A rejection no handler takes is not passed over as 9.x passed over a failed derived command: it parks the saga's source aggregate, whatever context the command went to, as below.

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#rejected -->

```kotlin
/** A product the inventory cannot reserve cancels the order that asked for it. */
@OnRejected
fun onReserveRejected(rejected: CommandReceipt.Rejected<ReserveStock>): CommandRequest<CancelOrder> =
    CancelOrder("${rejected.ref.id} cannot be reserved: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

`CommandReceipt.Rejected` names the command (`commandId`, `commandType`, `ref`), its `error` (code, message, violations, extensions), the saga's `executionId` and its `source`, the aggregate whose commit derived the command; it does not carry the command's body. A rejection from another context comes back as a receipt. The runtime hands each rejection over at least once: the handler runs again when its handling is retried, and for an old copy of a receipt after a restart. Its derived commands keep their ids, so they are deduplicated; any other effect has to be idempotent.

Each derived command is settled on its own: a rejected command stops none of the others, and each rejection goes to its handler. The commands to one aggregate run in the order the saga derived them; those to different aggregates run concurrently, so work that depends on another command's outcome is not derived beside it: derive it from the event the first command commits. The rejections of the saga's own context's commands that it has no handler for park the aggregate once for the saga's subscription, as a failure would, listing every rejected command. A command to another context always asks for its rejection's receipt, and for its commit's only when an `@OnCommitted` handler takes it. A rejection no handler takes parks the source aggregate when its receipt comes back, at once, under the deriving handler's subscription at that execution's version, its reason naming the command, the code and the message. Its parked retry runs the deriving handler again, deriving the same command so the target decides it anew ([Parked aggregates](./failures#parked-aggregates)); any later commits of that aggregate are run again with the same ids. When the deriving handler is gone, no longer takes the source aggregate or reads a source that cannot be re-read by version, the receipt parks under `wow.receipts.<context>` marked unrecoverable: no automatic retries run, and an operator's skip or a release ends it. So the saga's context needs its receipts topic whenever one of its sagas may send commands to another context: a lifecycle or schedule command counts, since every aggregate decides it ([Kafka](../operate/kafka#creating-topics)). A command whose class the context's own aggregates decide, sent to another context's aggregate by a saga whose context has no receipts topic, would ask for a receipt nobody reads: that handling fails at once, unrecoverable, before any command is executed, and its reason names the class to declare an `@OnRejected` handler of. A rejection that needs no compensation is accepted by naming its code: `rejected.accept(code, …)` returns for a code it names, and the handler derives nothing. Any other code is one the handler does not expect, so it does not take it: the saga's aggregate parks at once under the deriving handler's subscription, as for a rejection no handler takes, its reason naming the handler, the command and the code, and a wait at the saga's hop ends rejected. That holds for a rejection from another context too, whose receipt the handler takes:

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

A handler that compensates one code and accepts another returns a nullable request: `if (rejected.error.code == …) CancelOrder(…).toCommandRequest(rejected.source.id) else { rejected.accept(…); null }`, declared `CommandRequest<CancelOrder>?`. A handler that returns `Unit` without calling `accept` accepts every code, as a 9.x saga went on after any failed derived command. It accepts too a rejection that only the lack of order between the saga's handlers produces, a step that reached its target before the step it depends on ([Order between handlers](#order-between-handlers)): the checkpoint moves on and the step is lost. So name the codes a handler expects. Each rejection a handler accepts, deriving nothing, is logged at INFO under the logger `wow.saga.rejection` in the saga's service, naming the handler, the command, its target and the code ([Observability](../operate/observability)): an accepted rejection is never dropped in silence.

`CommandReceipt.Rejected<*>` and `CommandReceipt.Committed<*>` take every command the saga derives, and `Rejected<*>` the commands it calls too.

A compensation is not compensated. A command that an `@OnRejected` or an `@OnCommitted` handler derives, and that is rejected in turn, is not handed to an `@OnRejected` handler: every command the handler derived is still executed, and their rejections park the aggregate once, listing each, as a rejection no handler takes does. That holds whatever context the command went to. A rejection within the saga's context parks the aggregate under the subscription that ran the handler: the saga's own, for a receipt of its own context's command, or `wow.receipts.<context>` (marked unrecoverable, with no automatic retries), for one from another context. A command sent to another context asks for its rejection's receipt, which parks the aggregate under `wow.receipts.<context>` marked unrecoverable when it comes back, its reason saying a compensation is not compensated. A handover of several steps, where one receipt derives the next command and that command's rejection must be compensated, therefore derives the next command from an `@OnEvent` handler, from an event the first command commits, so that its rejection reaches its own `@OnRejected` handler.

## Call another context synchronously

By default a saga derives its commands and the command topic delivers them. When the target being online is a precondition and the saga needs the result now, the handler calls the target's command gateway instead, with `context.call`:

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSaga.kt#call -->

```kotlin
@OnEvent
@Sends(calls = [SubmitOrder::class])
suspend fun onBasketCheckedOut(event: StateTypedEvent<BasketState, BasketCheckedOut>, context: SagaContext) {
    val checkedOut = event.event
    context.call(SubmitOrder(checkedOut.items.map { OrderItem(it.productId, it.unitPrice, it.quantity) }))
}
```

- The handler declares the classes it calls in `@Sends(calls = [...])`. The Manifest lists them, a wait follows the call, and `call` refuses any other class.
- `call` takes the command, its id and a block of the request's other fields, as `toCommandRequest` does, imported with `import me.ahoo.wow.api.subscribe.call`; a request already built is passed as it is, `context.call(request)`, and a request given with a block fails the handling. The request is derived as a returned one is, and `call` returns the command's result once it is committed on the target: its deterministic request id makes every retry the same request, which the target decides once. A call waits for the commit, so its request takes no `wait` or `timeout`.
- A creation may name no id, as the checkout's `SubmitOrder` does: the target gives the aggregate its id (the ordering numbers the order, `SO-261031-42`), and the result names it. A retry or a replay is the same request, answered with the same aggregate, and takes no other id.
- A refusal throws `CommandRejectedException`, a business outcome that is not retried. A handler that lets it through hands it to the saga's `@OnRejected` handler of the called command, as a derived command's rejection; without one, the aggregate parks at once. A call that fails or reaches no result throws `WowProblemException`, retryable with the same request id: the handler fails and is retried, then parks the aggregate. These are the exceptions a `CommandClient` throws.
- The node reaches the target on its internal port: its nodes are found by DNS from the service its contract names, or at `wow.peers.<context>.url` ([Configure a peer](./calling-services#configure-a-peer-over-http)). A node does not start when a handler calls a context it cannot reach. A command of the service's own contexts, and a system command, is derived, never called: the build refuses such a call, as it refuses a call of a command that no context of the service or of the peer contracts on its class path decides, naming the handler and the command.

## Schedule a command

`context.schedule(key, rule, command, id)` (`import me.ahoo.wow.api.subscribe.schedule`; a block sets the request's other fields, and `context.schedule(key, rule, request)` takes a request already built) asks the target to schedule the command for itself under `key`; `context.cancelSchedule(key, target)` cancels it. Both record into the context: the runtime sends them after the commands the handler returns, in the order the handler called them. On a deleted target, `cancelSchedule` cancels the schedule if the target still keeps one and changes nothing otherwise, so a lagging saga does not park; on a target that does not exist, it is rejected with `wow.aggregate.not-found` (handled by `@OnRejected` of `CancelSchedule`, or parking the saga without one), as `schedule` is on a missing or deleted target. Any handler of the saga may schedule, an `@OnSchedule` job's too. The handler declares the scheduled commands' classes in `@Sends(schedules = [...])`, which the Manifest lists by full type name. An aggregate can also schedule commands from its own decision, with the `DecideScope`: [Write an Aggregate](./aggregates#ask-the-kernel-for-more).

## Where it starts

A saga's subscription that has no checkpoint in a partition starts at the end of its own context's log, so deploying it does not act on the history again. One that reads another context's stream starts where its service joins the stream: at the beginning when no other subscription of the service has read it yet, so a service that joins later still gets what was published before, else at the end, so a handler added later does not send commands for events its service read long ago (`JOIN` in the Manifest). `@OnEvent(start = ...)` overrides it, and so does the host's `wow.subscriptions.[<context>.<processor.function>].start`. After its first checkpoint a subscription goes on from there.

## Test it

`sagaSpec` hands a saga committed events, receipts and rejections, and checks the commands it derives: [Test Domain Code](./testing#sagas).

## Next

- [Publish and Consume Streams](./published-streams): read another context's events in a saga.
