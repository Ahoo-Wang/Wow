# Testing

The job: prove a rule before writing it. The V10 test DSL (`me.ahoo.wow.test`, artifact `wow-test`, Kotlin only) runs a domain in memory against its generated model: no container, no Spring. Write the spec first, see it fail for the right reason, then make it pass. Verify the DSL's members in the target's `wow-test` version.

## Aggregates

`aggregateSpec(model, id, tenantId, start) { … }`, the model from the generated factory (`accountModel()`, its context defaulting to the module's, services stubbed):

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt#withdraw -->

```kotlin
@Test
fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
    given(AccountOpened("Alice"), Deposited(100))
    whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
    whenCommand(Withdraw(30)) {
        expectEvents(Withdrawn(30))
        expectState { balance.assert().isEqualTo(70) }
    }
}
```

- Arrange: `given(events…)`, `givenCommands(commands…)` (each must commit or change nothing; a rejection or throw fails, naming the command), or `givenState(state, version)` / `givenState(version) { … }` as the first step (copied through JSON; later commits continue from it).
- Act: `whenCommand(command, target = …, caller = …) { … }`; `aggregateSpec(model, caller = Caller.of(…))` and `asCaller(caller) { … }` set the default caller, whose scope, operator and app (`app_id`) the command carries as the gateway derives them. Without a caller, or with one that has no owner, a command reaches only an aggregate that records no owner; staff is `Caller.of(..., tenantLevel = true)`. The default tenant is `Caller.DEFAULT_TENANT` (`DEFAULT_TENANT`).
- Assert: `expectEvents(...)`, `expectEventTypes(X::class)`, `expectEvent<E> { }`, `expectUnchanged`, `expectRejected(code) { }` (a local or full code), `expectError<T> { }`, `expectNoError`, `expectState { }`, `expectScope`, `expectAccess(mapOf(name to value))` (the access attributes after the command, a multiple one's values in any order), `expectScheduled`, `expectScheduleCancelled`, `expectUpgradesReadPublishedRecords(record)` (an event's upgrades give one body on an earlier record whether run before or after masking it by the schema: required of an upgrade written on the event's class, which consumers run on the published record).
- An access policy: `accessPolicySpec(model, policy) { given(events…); whenCaller(subject, claims, roles) { expectRead(); expectNoRead(); expectWrite(); expectNoWrite() } }`, evaluated as the kernel and the queries do; `givenState(state, scope)` gives the built-in owner and space (`reads.md`).
- A rejection is checked by code (`expectRejected`); an exception decide throws by type (`expectError<T>`), and an unchecked one fails the spec. After a command that committed nothing, `expectState` checks the current state.
- The spec fails a decide function that mutates the state.
- Time: `advanceTime(d) { … }` fails when nothing was due (without a block it never fails); `expectNothingDue(within = d)` shows a cancelled schedule does not fire.

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSpec.kt#schedule -->

```kotlin
@Test
fun `an unpaid order should cancel itself once its grace period has passed`() = orderSpec {
    given(submitted, OrderAwaitingValidation, OrderStockItemConfirmed(MUG))
    whenCommand(
        ConfirmOrderStock(CAP)
    ) { expectScheduled(Order.PAYMENT_GRACE_PERIOD, CancelOrder(Order.PAYMENT_TIMEOUT), ScheduleRule.after(GRACE)) }
    advanceTime(GRACE) {
        expectEvents(OrderCancelled(Order.PAYMENT_TIMEOUT))
        expectState {
            status.assert().isEqualTo(OrderStatus.CANCELLED)
            cancelReason.assert().isEqualTo(Order.PAYMENT_TIMEOUT)
        }
    }
}
```

## Shared prefixes: forks

`ref("name")` marks a point; `fork("name") { … }`, `fork(from = "name") { … }`, or a `fork` inside a `whenCommand` block runs on a copy of everything the spec holds (log, state, timers, reservations, ids, clock), so the prefix is not run again and mocked services are not called again. `@TestFactory fun x() = aggregateSpecTests(model) { … }` makes each step a test and each fork a container (`sagaSpecTests`, `projectionSpecTests`, `reactorSpecTests` likewise).

<!-- sample: examples/eshop/payment/payment-domain/src/test/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentSpec.kt#fork -->

```kotlin
@Test
fun `a requested payment should end confirmed and refunded, or failed`() = paymentSpec {
    givenCommands(RequestPayment(ORDER, AMOUNT))
    ref("requested")
    fork("confirmed") {
        givenCommands(ConfirmPayment(TRANSACTION))
        whenCommand(RefundPayment(REFUSED)) { expectEvents(PaymentRefunded(REFUSED)) }
    }
    fork("failed") {
        givenCommands(FailPayment(DECLINED))
        whenCommand(ConfirmPayment(TRANSACTION)) {
            expectRejected(Payment.Rejections.WRONG_STATUS)
            expectState { status.assert().isEqualTo(PaymentStatus.FAILED) }
        }
    }
    // The forks left the payment as requested.
    whenCommand(RefundPayment(REFUSED)) {
        expectRejected(Payment.Rejections.WRONG_STATUS)
        expectState { status.assert().isEqualTo(PaymentStatus.REQUESTED) }
    }
    fork(from = "requested") {
        whenCommand(FailPayment(DECLINED)) { expectEvents(PaymentFailed(DECLINED)) }
    }
}
```

## Sagas

`sagaSpec(<processor>Handlers(services…)) { givenAggregate(model, id, *history); whenEvent(event, by = Command::class) { … } }`: the model sources the state and version; a peer view's commit is built with `stateEvent(ref, state, *events, version = …)` and handed to `whenEvent`. The compiler generates `<processor>Handlers(dependencies)` per processor (`orderProcessSagaHandlers`), which builds that processor alone with its own services.

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSagaTest.kt#rejected -->

```kotlin
@Test
fun `a reservation the inventory refused should cancel the order`() = sagaSpec(handlers) {
    val order = givenAggregate(model, ORDER, OrderSubmitted(items))
    whenEvent(OrderAwaitingValidation, by = AwaitStockValidation::class) {
        val cap = commands.single { it.ref.id == "cap" }
        whenRejected(cap, EshopInventoryContract.Stock.Errors.INSUFFICIENT, "Only 0 of cap are available, not 1.") {
            expectHandledBy("onReserveRejected")
            expectCommand(
                CancelOrder("cap cannot be reserved: Only 0 of cap are available, not 1."),
                to = order.ref
            )
            // The same receipt again derives the same request.
            expectDeterministic()
        }
    }
}
```

- Assert: `expectCommands(bodies)` or `expectCommands(ref to body, …)`, `expectCommandTypes`, `expectCommand(body, to)`, `expectCommand<C> { }`, `expectNoCommand`, `expectScheduled`, `expectScheduleCancelled`, `expectNoSchedule`, `expectHandledBy(...)`, `expectDeterministic()`, `expectError<T>`; `expectRetried(attempt)` and `expectParked(attempt)` read the handler's `@Retry`; then `whenRejected(command, code, message) { … }` (a code of the target's contract or `FrameworkCodes`) and `whenCommitted(command, version) { … }` for the receipts.
- `whenEvent` calls every handler that reads the event. Events of another context's stream are `publishedEvent(name, body)`.
- Reads through the query API (`wow-test-query`): `givenSnapshots(model, id, *events)` holds the snapshot the model's own sourcing builds from the events, at the version of the last one, and refuses an event the model does not source; `givenSnapshots(type, id to state)` holds a state as given, for one no model of the test sources; several aggregates go in one `givenQueries(memoryQueries { snapshot(model, id, *events); … })`. Prefer the events: a state given as a JSON map skips the state's schema, so a misspelled field is dropped silently and reads back as its default.
- `expectDeterministic()` handles the commit again with a fresh context and expects the same commands: the idempotency of the saga, tested.

## Projections and reactors

`projectionSpec(handlers)`, `reactorSpec(handlers)`: pass a fake of the port they write to through the handlers' dependencies, `whenEvent(...)`, then assert on the fake. Test a projection twice with the same commit, and an older version after a newer one: its version guard is the behavior.

## Server tests

Command constraints are checked at admission, which `aggregateSpec` does not run: test them here, a request that breaks one answering 400 `wow.command.invalid` with the violation's `path` and `code` (the constraint's name in lower kebab case, `positive`).

Start the application with `wowServer<App>(profiles…)` (`wow-test-spring-boot`: random loopback ports, short drain and stop timeouts) and drive it with its typed clients, `server.commands(caller)` and `server.queries(caller)`, which send the api module's command objects and read its state classes as that caller (the development identity headers, so start it in `dev` without a `CallerResolver` of the application's); poll what no wait plan sees with `eventually("what") { condition }`, and keep `server.http.post/get` for the wire itself, asserting a problem through `Answer.problem`; the memory backend serves its snapshot queries (unless `wow.query.memory.enabled` is `false`), and a test server in a development profile keeps its topics in its JVM with no configuration (`wow.transport=auto`; its loopback ports state no development, and a server started without a profile refuses what a deployment refuses: no durable backend, no `CallerResolver`, nothing saying who authorizes the public port, topics in memory): give `wowServer<App>("dev", topics = InMemoryTopics())` only for topics the test writes to before the node starts or that servers share, and declare no topics bean. A saga that calls another service synchronously is tested against `fakePeer(context)` (its api module's contract on the class path) given as `wowServer(…, peers = listOf(peer))`; the fake refuses what the peer's `wow.callers.<service>.commands` refuse, none by default, which refuses every `wow.*` command, so a saga that calls a peer's system command passes the peer's permit as `fakePeer(context, callers = mapOf(service to listOf(command)))`: take each call with `peer.called<Command>()` (its command, `service`, `scope`, `operator`) and set the answer with `peer.answer { PeerAnswer.rejected(code) }` or `PeerAnswer.timedOut()`. End-to-end tests across services on containers belong in the service's `integrationTest` source set (Testcontainers), as the eShop's `examples/eshop/e2e` does.

## Gotchas

- A JUnit test function must return `Unit`: an expression body that returns a value is skipped silently. `aggregateSpec` and `sagaSpec` return `Unit`; count executed tests in `build/test-results` when it matters.
- `ModelProvider.processors(...)` builds every processor of the module and needs all their services; prefer the generated `<processor>Handlers` per processor.
