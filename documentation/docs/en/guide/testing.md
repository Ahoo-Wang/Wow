---
title: Test Domain Code
description: Test aggregates, sagas, projections, reactors, schedules, service routes, and access policies in milliseconds against the real Wow kernel — no server, database, or broker required.
outline: deep
---

# Test Domain Code

With most frameworks, testing business logic means booting Spring, wiring mocks, or spinning up containers just to verify a state transition. Wow's `wow-test` DSL runs your domain **directly on the real kernel with an in-memory log** in milliseconds — checking event determinism, state purity, Manifest schema conformance, and saga idempotency automatically on every test run. Use this page for fast in-memory domain tests; to test HTTP routes, Spring wiring, and real database or broker containers, see [Test a Service](./testing-services).

For the exhaustive step and expectation API tables across every spec, see [Test DSL Reference](../reference/test-dsl).

## Set up

Add `me.ahoo.wow:wow-test` to `testImplementation` (version managed by `wow-bom`). All spec entry points live in `me.ahoo.wow.test`:

- `aggregateSpec` / `aggregateSpecTests` — test aggregates, conflicts, schedules, and access policies.
- `sagaSpec` / `sagaSpecTests` — test sagas, receipts, synchronous calls, and `expectDeterministic()`.
- `projectionSpec` / `reactorSpec` — test read-model updates, redelivery idempotency, and retry classification.
- `scheduleSpec` / `scheduleSpecTests` — test `@OnSchedule` jobs by advancing a virtual clock.

Add `me.ahoo.wow:wow-test-query` when processor or route tests query in-memory snapshots ([Reads](#reads)). Coming from 9.x `AggregateSpec` / `SagaSpec`? See [Migrate the Source](../migrate/source#tests).

## Aggregates

The quickstart bank account tested with KSP's generated `accountModel()` factory:

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import me.ahoo.test.asserts.assert
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

class AccountSpec {
    private val model = accountModel()

    @Test
    fun `opening an account names its owner`() = aggregateSpec(model, id = "alice") {
        whenCommand(OpenAccount("Alice")) {
            expectEvents(AccountOpened("Alice"))
            expectState { owner.assert().isEqualTo("Alice") }
        }
    }

    @Test
    fun `a deposit adds to the balance`() = aggregateSpec(model, id = "alice") {
        given(AccountOpened("Alice"))
        whenCommand(Deposit(100)) {
            expectEvents(Deposited(100))
            expectState { balance.assert().isEqualTo(100) }
        }
    }

    @Test
    fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
        given(AccountOpened("Alice"), Deposited(100))
        whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
        whenCommand(Withdraw(30)) {
            expectEvents(Withdrawn(30))
            expectState { balance.assert().isEqualTo(70) }
        }
    }
}
```

Pass stub domain services straight into the generated model factory (`orderModel(paymentPolicy = ...)`). When a model declares `@Access` attributes, pass its production policy (`aggregateSpec(model, caller = …, policy = documentAccess)`) — omitting it fails the spec just as a node fails startup.

### Arrange and act {#arrange-and-act}

Core steps in `aggregateSpec` (full parameter list in [Test DSL Reference](../reference/test-dsl)):

- **Setup:** `given(vararg events)` (commits a history), `givenState(version) { … }` (jumps to a state without replaying), `givenRecords(...)` (replays older revisions or retired events), `givenReservation(namespace, key, owner)`, `givenCommands(...)`.
- **Execution:** `whenCommand(command, caller = …, target = …) { … }`, `whenConflicted(command, competing = …, conflicts = 1) { … }` (exercises `onAppendFailure` compensation and optimistic retries), `asCaller(caller) { … }`.
- **Time & branching:** `advanceTime(duration) { … }`, `expectNothingDue(within)`, `ref(name)` & `fork(name, from) { … }`.
- **Upgrades:** `expectUpgradesReadPublishedRecords(record)` verifies an event upgrade works identically on stored and masked published records ([An upgrade that travels](./event-evolution#an-upgrade-that-travels)).

### Expect {#expect}

Core expectations inside `whenCommand { … }` (full table in [Test DSL Reference](../reference/test-dsl)):

- **Events & state:** `expectEvents(...)`, `expectEventTypes(...)`, `expectEvent<E> { … }`, `expectUnchanged()`, `expectVersion(n)`, `expectDeleted()`, `expectState { … }`, `expectState(expected)`.
- **Rejections & errors:** `expectRejected(code) { … }`, `expectError<T> { … }`, `expectNoError()`, `expectCompensated(times) { … }`, `expectContended(attempts)`.
- **Scope, results & schedules:** `expectResult(key, value)`, `expectScope(scope)`, `expectAccess(attributes)`, `expectScheduled(key, command, rule)`, `expectScheduleCancelled(key)`.

::: tip Automatic invariants checked on every commit
Even without explicit assertions, `aggregateSpec` automatically fails your test if:
1. A command function mutates `state` directly instead of returning events.
2. Rebuilding state from the committed events produces different JSON under a later wall clock and alternate JVM default time zones (`GMT+14:00`, `GMT-11:00`) and locales (`tr-TR`, `en-US`) — catching non-deterministic `Instant.now()`, random reads, and implicit default-zone or default-locale reads. If your build enables parallel JUnit 5 execution (`junit.jupiter.execution.parallel.enabled=true`), annotate spec classes (and any other default-sensitive tests) with `@ResourceLock(Resources.TIME_ZONE)` and `@ResourceLock(Resources.LOCALE)`.
3. Any committed event or state disagrees with the compiled Manifest schema or leaks a `@Sensitive` value outside marked paths.
4. Sourcing depends on a map's key order or shares one mutable object across two state members: events are kept with map keys in PostgreSQL `jsonb` order ([JSON Values](../reference/json-values)), and each command decides on the state read back from its JSON in that order (as a snapshot load does), while the replay check rebuilds from the events alone — so sourcing that assumes insertion order, or a command that mutates a shared mutable object added by an earlier command or `given(...)`, fails the replay check (sharing built inside `givenState`, where replay also starts from its JSON, or mutations completed inside `given(...)` history are not detected), and assertions on command outcomes catch command logic that assumes insertion order.
:::

### Start from a state

Skip long event setups by seeding the aggregate at a specific version (the state is round-tripped through JSON like a real snapshot):

<!-- sample: examples/eshop/payment/payment-domain/src/test/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentSpec.kt#given-state -->

```kotlin
@Test
fun `a payment given as succeeded should be refunded`() = paymentSpec {
    givenState(version = 2) {
        onSourcing(PaymentRequested(ORDER, AMOUNT))
        onSourcing(PaymentSucceeded(TRANSACTION))
    }
    whenCommand(RefundPayment(REFUSED), expectedVersion = 2) {
        expectEvents(PaymentRefunded(REFUSED))
        expectState { transactionId.assert().isEqualTo(TRANSACTION) }
    }
}
```

### Fork scenarios that share a beginning {#fork-scenarios-that-share-a-beginning}

Use `fork` and `ref` to branch independent scenarios from a shared prefix — each fork runs on its own isolated copy of the log, timers, reservations, and clock:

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

Pass a differently configured model to test alternative policies on one branch:

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSpec.kt#fork-model -->

```kotlin
// One branch runs with another payment policy: the same model the compiler generated, built with other
// services, on a copy of the order so far.
fork("express", model = orderModel(paymentPolicy = PaymentPolicy(EXPRESS_GRACE))) {
    whenCommand(ConfirmOrderStock(CAP)) {
        expectScheduled(
            Order.PAYMENT_GRACE_PERIOD,
            CancelOrder(Order.PAYMENT_TIMEOUT),
            ScheduleRule.after(EXPRESS_GRACE),
        )
    }
}
```

### A tree of tests {#a-tree-of-tests}

With JUnit `@TestFactory`, `aggregateSpecTests` turns every command and fork into its own dynamic test node so one failing branch never hides the others:

<!-- sample: examples/eshop/payment/payment-domain/src/test/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentSpec.kt#tree -->

```kotlin
/**
 * The same lifecycle as a tree of tests: each command is a test and each fork a container, forked from the checks
 * of the request, so a failing branch is reported on its own and the others still run.
 */
@TestFactory
fun `a payment's lifecycle`() = aggregateSpecTests(paymentModel(), id = ORDER) {
    whenCommand(RequestPayment(ORDER, AMOUNT)) {
        expectEventTypes(PaymentRequested::class)
        fork("confirmed") {
            whenCommand(ConfirmPayment(TRANSACTION)) {
                expectEventTypes(PaymentSucceeded::class)
                fork("refunded") {
                    whenCommand(RefundPayment(REFUSED)) { expectEvents(PaymentRefunded(REFUSED)) }
                    whenCommand(ConfirmPayment(TRANSACTION)) { expectRejected(Payment.Rejections.WRONG_STATUS) }
                }
            }
            whenCommand(FailPayment("too late")) { expectRejected(Payment.Rejections.WRONG_STATUS) }
        }
        fork("failed") {
            whenCommand(FailPayment(DECLINED)) { expectEvents(PaymentFailed(DECLINED)) }
            whenCommand(RefundPayment(REFUSED)) { expectRejected(Payment.Rejections.WRONG_STATUS) }
        }
    }
    whenCommand(RefundPayment(REFUSED)) { expectRejected(Payment.Rejections.WRONG_STATUS) }
}
```

### Scheduled commands {#scheduled-commands}

Advance the spec's virtual clock with `advanceTime` to fire due schedules on the aggregate:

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

Cron rules follow runtime coalescing semantics, failed sends retry up to 10 times before parking, and schedules targeting another aggregate are asserted with `expectScheduled(…, target = …)` and tested in that target's spec.

### Command constraints {#command-constraints}

`aggregateSpec` tests the kernel decision directly and does not run Bean Validation (`@NotBlank`, `@Positive`), HTTP JSON decoding, or header checks — cover those in a server test ([Test a Service](./testing-services)). To unit-test Jakarta constraints inside a domain module, add Hibernate Validator to `testImplementation`:

<!-- sample: fragment -->

```kotlin
// build.gradle.kts: testImplementation("org.hibernate.validator:hibernate-validator:<the server's version>")
private val validator = Validation.byDefaultProvider().configure()
    .messageInterpolator(ParameterMessageInterpolator())
    .buildValidatorFactory().validator

validator.validate(CancelOrder(reason = "")).map { "${it.propertyPath}" }.assert().containsExactly("reason")
```

## Sagas {#sagas}

Every `@Saga`, `@Projection`, or `@Reactor` compiles into a generated `<processor>Handlers(services…)` factory. `sagaSpec` feeds committed events (via `givenAggregate` + `whenEvent`, or hand-built `stateEvent` for peer views) and verifies derived commands plus replay safety with `expectDeterministic()`:

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSagaTest.kt#saga -->

```kotlin
@Test
fun `an order awaiting validation should reserve each product's stock in the inventory`() = sagaSpec(handlers) {
    // The order's model sources its state from its history; the commit after it is version 2.
    val order = givenAggregate(model, ORDER, OrderSubmitted(items))
    whenEvent(OrderAwaitingValidation, by = AwaitStockValidation::class) {
        expectCommands(
            stock.ref(order.ref.tenantId, "mug") to ReserveStock(ORDER, 5),
            stock.ref(order.ref.tenantId, "cap") to ReserveStock(ORDER, 1),
        )
        // Handling the commit again derives the same requests, which the inventory decides once: the spec
        // gives each handling a fresh context, as the runtime does.
        expectDeterministic()
    }
}
```

Each handler receives a JSON round-tripped copy of the state and events with map keys in PostgreSQL `jsonb` order, matching runtime isolation. Full step and expectation tables (`whenEvent`, `whenRedelivered`, `whenDeliveredLate`, `expectCommands`, `expectHandledBy`, etc.) live in [Test DSL Reference](../reference/test-dsl).

### Rejections and receipts {#rejections-and-receipts}

Feed derived command outcomes back to `@OnRejected` or `@OnCommitted` with `whenRejected` and `whenCommitted` (using the target's generated error constants or `FrameworkCodes`):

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

### Synchronous calls {#synchronous-calls}

Stub `context.call` targets with `answerCalls` returning `committedResult`, `rejectedResult`, `failedResult`, or throwing an exception:

<!-- sample: examples/eshop/basket/basket-domain/src/test/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSagaTest.kt#calls -->

```kotlin
@Test
fun `an order the ordering context refuses should park the checkout`() = sagaSpec(handlers) {
    answerCalls { rejectedResult(it, EshopOrderingContract.Order.Errors.WRONG_STATUS) }
    basket()
    whenEvent(checkedOut, by = CheckoutBasket::class, operator = alice) {
        // The saga lets the call's rejection through: a business outcome, so the runtime parks the basket at once.
        val rejected = expectParked().cause as CommandRejectedException
        rejected.code.assert().isEqualTo(EshopOrderingContract.Order.Errors.WRONG_STATUS)
    }
}
```

### Reads {#reads}

For handlers that query snapshots, pass `givenQueries(memoryQueries(access = listOf(documentAccess)) { snapshot(model, id, *events) })` from `wow-test-query`. It runs the real query engine over compiled Manifests and peer `@StateView` contracts, enforcing tenant, owner, access policies, and store capabilities just like a real node.

### Failures, retries and parking {#failures-retries-and-parking}

Use `expectRetried(attempt)` and `expectParked(attempt)` to assert how the runtime classifies thrown exceptions under `@Retry` without waiting out real backoffs ([Test a failure](./failures#test-it)).

## Projections and reactors {#projections-and-reactors}

Pass fake ports (repositories, mail clients) into `<processor>Handlers(...)` and test with `projectionSpec` or `reactorSpec`:

- `whenRedelivered()` verifies at-least-once idempotency ([Test a projection](./projections#test-them)).
- `whenDeliveredLate(version)` verifies out-of-order replay never overwrites newer state.
- `expectRetried()` / `expectParked()` verifies retry budgets and failure classification.

## Scheduled jobs

Test `@OnSchedule` jobs with `scheduleSpec(handlers, start)`: call `enable(job)`, `advanceTime(duration) { expectCommands(...) }`, `reschedule`, `disable`, or `whenTick(tick)`. See the full runnable example in [Scheduled Commands](./scheduling#test-it) and complete API in [Test DSL Reference](../reference/test-dsl).

## Service routes {#service-routes}

Call custom `@ServiceRoute` handlers directly with `routeCall(caller, target, queries, commands, requestId)` using `memoryQueries { … }` and `answeringCommandClient { call -> call.committed(...) }` ([Test a route](./service-routes#test-a-route)). `routeCall` enforces the exact same caller/scope/requestId admission rules as a running node.

## Access policies

Test `accessPolicy<S> { … }` rules directly against aggregate states and caller claims using `accessPolicySpec(model, policy)` ([Test a policy](./ownership#test-a-policy)).

## What the compiler generated {#what-the-compiler-generated}

Verify KSP's generated binding index and Manifest fragment directly in unit tests:

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/OrderingDomainModelProviderTest.kt#provider -->

```kotlin
@Test
fun `the binding index should name the context and the fragment and build the order model`() {
    provider.context.assert().isEqualTo("eshop-ordering")
    provider.fragment.assert().isEqualTo("META-INF/wow/manifest/eshop-ordering/eshop-ordering-domain.json")
    provider.models(Dependencies.of(PaymentPolicy(30.minutes))).map { it.type.toString() }
        .assert().containsExactly("eshop-ordering.order")
    val ports = Dependencies.of(OrderSummaries { _, _ -> }, BuyerNotifications { _, _, _ -> })
    provider.processors(ports).map { it.name }.assert().containsExactlyInAnyOrder(
        "OrderProcessSaga.onOrderSubmitted",
        "OrderProcessSaga.onOrderAwaitingValidation",
        "OrderSummaryProjection.onEvent",
        "ShipmentNotifier.onOrderShipped",
    )
}
```

For public contract assertions without internal APIs, use `queryIndexesOf` / `stateSchemaOf` / `statePropertiesOf` (`wow-test`), `serviceManifest` / `peerContracts` / `snapshotFieldsOf` (`wow-test-query`), and `serviceOpenApi` (`wow-test-spring-boot`). Generated classes carry `@WowGenerated` so coverage tools exclude them automatically ([Coverage](./generated-code#coverage)).

## Beyond domain tests

Keep domain tests fast and in-memory for all business rules. Use server tests (`wowServer<App>("dev")`) for HTTP routes, validation, and authorization, and use the `integrationTest` suite (`./gradlew integrationTest`) for PostgreSQL, MongoDB, Kafka, and ClickHouse container suites ([Test a Service](./testing-services)).
