---
title: Write an Aggregate
description: Write an aggregate's commands, command functions, and state; take domain services, reserve keys, undo external side effects, and schedule commands from a decision.
outline: deep
---

# Write an Aggregate

::: tip Write your domain once — skip the plumbing
In a typical Spring service, one business action requires a controller, request DTO, Bean Validation wiring, optimistic-locking retry loop, idempotency table, transactional outbox, and OpenAPI annotations. In Wow, **you write only the command data class, the `onCommand` decision function, and the `onSourcing` state handler** — and get atomic single-writer commits, `Wow-Request-Id` deduplication (**Write**), automatic REST routes, OpenAPI 3.1, typed clients, and queryable snapshots (**Use**) out of the box.
:::

An aggregate is the unit that decides: it takes one command at a time, inspects its current state, and returns events. (For cross-aggregate workflows see [Write a Saga](./sagas); for custom read tables see [Projections and Reactors](./projections).) This page builds the eShop's `Order` aggregate step by step. [Deciding and Evolving](../concepts/programming-model) explains the model behind it.

## Where the code goes

An aggregate spans two modules of its context:

| Module | Holds | Read by |
| --- | --- | --- |
| `*-api` | Commands and events (plain data classes) | The service, plus every peer that sends its commands or reads its events |
| `*-domain` | The `@AggregateRoot` class and its state class | The service only |

At build time, the KSP compiler generates the aggregate's model factory, bindings, query fields, and Manifest fragment. Nothing is scanned by reflection at startup.

## Write the commands

A command is a data class in `*-api`. It carries only what the caller asks for — never caller identity (`tenant`, `owner`, `space` come from the authenticated caller; expected version comes from `If-Match`). Commands cannot have generic type parameters (write one concrete command class per payload type; generic properties like `List<OrderItem>` and bound generic supertypes are fine). A payload-less command is a `data object` (e.g. `ShipOrder`).

<!-- sample: examples/eshop/ordering/ordering-api/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/api/order/OrderCommands.kt#submit-order -->

```kotlin
/**
 * Submits an order of [items]. The basket context sends it when its buyer checks out, with no order id: the ordering
 * numbers the order it creates. The order belongs to the buyer: a saga's command carries the scope of the basket it is
 * derived from, whose owner is its buyer, and the order takes its owner from the command that creates it. An order has
 * items, each valid ([OrderItem]'s constraints): the gateway checks that before the order decides.
 */
@CreateAggregate
@Summary("Submit an order")
data class SubmitOrder(
    @field:NotEmpty val items: List<@Valid OrderItem>,
)
```

Whether a command may create its aggregate is declared on the command class:

| Annotation | Accepted when | Default HTTP routes |
| --- | --- | --- |
| `@CreateAggregate` | Aggregate does not exist yet (else `wow.aggregate.exists`) | `POST /<context>/<aggregate>/<command>` (server assigns ID) and `…/{id}/<command>` |
| `@AllowCreate` | Whether or not the aggregate exists | Same as above |
| Neither | Aggregate already exists (else `wow.aggregate.not-found`) | `POST /<context>/<aggregate>/{id}/<command>` |

Creating commands sent without `{id}` reuse the aggregate ID created by an earlier attempt with the same `Wow-Request-Id`, so retries never create duplicates. Aggregates with `idSource = AggregateIdSource.OWNER` serve every command without `{id}` as the caller's own ([One aggregate per owner](./ownership#one-aggregate-per-owner)).

### Check its shape

Put input-shape rules (positive quantities, non-blank strings, non-empty lists) on command properties as Jakarta Bean Validation constraints using Kotlin's `@field:` target. To check what a property holds, use `@field:Valid` for a single nested object, and `List<@Valid OrderItem>` for the elements of a collection, with `-Xemit-jvm-type-annotations` enabled on that Kotlin module: without the flag Kotlin leaves the annotation out of the class file and no element is checked.

<!-- sample: examples/eshop/basket/basket-api/src/main/kotlin/me/ahoo/wow/example/eshop/basket/api/basket/BasketCommands.kt#add-item -->

```kotlin
/**
 * Adds [quantity] of [productId] at [unitPrice] to the basket, creating the basket on its first item. Adding a product
 * already in the basket adds to its quantity, at the new price. The constraints are the command's shape: the gateway
 * checks them before the basket decides, and answers a violation `wow.command.invalid` (400).
 */
@AllowCreate
@Summary("Add an item to the basket")
data class AddBasketItem(
    val productId: String,
    @field:Positive val unitPrice: BigDecimal,
    @field:Positive val quantity: Int,
)
```

- **Enforced everywhere before deciding:** HTTP routes, in-process `CommandClient`, sagas, timers, and peer commands all pass through validation (`400 wow.command.invalid` with field-level `violations`). Already-committed retries still return their duplicate commit even if a time-sensitive constraint has since expired (except peer relays and sharded schedule jobs), and server-owned non-transformed retries prove their refusal inside the aggregate's lane behind any attempt already in that lane (an earlier attempt on a stalled former owner, a lost append answer, or multi-node `Routing.LOCAL` may still commit; external retries while an attempt is in flight receive `400` at `ACCEPTED` and keep retrying with the same `Wow-Request-Id`).
- **Part of the contract:** constraints become JSON Schema keywords in the Manifest and OpenAPI (`exclusiveMinimum`, `minLength`, etc.), so generated clients and Swagger UI validate before sending. Tightening a constraint is a breaking change ([Manifest Compatibility Rules](../reference/compatibility-rules)).
- **State-dependent rules stay in `onCommand`:** anything needing aggregate state, caller claims, or cross-field business invariants belongs in `onCommand` via `reject(code, message)` ([Rejections and Error Codes](./rejections)).

Add `jakarta.validation:jakarta.validation-api` to `*-api` and a Bean Validation provider (e.g. `spring-boot-starter-validation`) to the server.

### Document its fields

`@Summary` becomes `title` and `@Description` becomes `description` in the Manifest, OpenAPI, TypeScript client doc comments, `<State>View` KDoc, and query field descriptors:

<!-- sample: examples/eshop/basket/basket-api/src/main/kotlin/me/ahoo/wow/example/eshop/basket/api/basket/BasketCommands.kt#change-quantity -->

```kotlin
/** Changes the quantity of [productId] in the basket to [quantity]. */
@Summary("Change an item's quantity")
data class ChangeBasketItemQuantity(
    @Summary("Product")
    @Description("The id of the product whose quantity changes; it is in the basket.")
    val productId: String,
    @Summary("Quantity")
    @field:Positive val quantity: Int,
)
```

Properties inherit missing `@Summary`/`@Description` from overridden interface or superclass properties. Wording changes never break Manifest compatibility. If your classes already carry Swagger `@Schema(title, description)`, Wow reads those as a fallback when `@Summary`/`@Description` are absent ([Swagger `@Schema` fallback](../reference/schema-and-serialization#swagger-schema-fallback-for-field-documentation)).

### Name the aggregate in the body

When a command's business payload already contains the aggregate ID (e.g. `productId` on a stock restock), mark that property `@AggregateId` so callers do not repeat it in the URL or `CommandRequest`:

<!-- sample: fragment -->

```kotlin
@AllowCreate
@Summary("Restock a product")
data class RestockProduct(
    @AggregateId val productId: String,
    @field:Positive val quantity: Int,
)
```

- Served at `POST /<context>/<aggregate>/<command>` (without `{id}`); sagas send it with `body.toCommandRequest()`. Admission extracts the ID before authorization so access policies see `<aggregate>/<id>`.
- Supports a stored `String`, a computed `val` (`val stockId: String get() = "$warehouseId-$sku"`), or a nullable `String?` on a creating command (falling back to server-generated ID when `null`). Blank/invalid IDs or conflicting explicit IDs answer `400 wow.command.malformed`.
- Put `@AggregateId` directly on the Kotlin property (not `@get:AggregateId`); it must be readable/writable by Jackson (not `@JsonIgnore`), and cannot be used on `@Unaddressed`, mounted, or `AggregateIdSource.OWNER` commands.
- **Migration guardrail (`UnmarkedAggregateId`):** Wow 10 never infers aggregate ID from a property merely named `id`. A command with an unmarked `String` property named `id` fails compilation on creating commands (warning on updates): mark it `@AggregateId`, delete redundant path-bound IDs and read `command.ref.id` ([Migrate the Source](../migrate/source#what-a-command-body-holds)), or annotate `@Suppress("UnmarkedAggregateId")` if `id` identifies something else.

### Keep a command internal

Commands triggered only by internal sagas, timers, or cluster peers — never by end users — carry `@InternalCommand`:

<!-- sample: examples/eshop/payment/payment-api/src/main/kotlin/me/ahoo/wow/example/eshop/payment/api/payment/PaymentCommands.kt#internal -->

```kotlin
/**
 * Records that the gateway approved the payment, under its [transactionId]. The gateway saga sends it, and only it:
 * the command is internal, so the public port serves no route of it, and a client cannot confirm a payment the gateway
 * never charged.
 */
@InternalCommand
@Summary("Confirm a payment")
data class ConfirmPayment(
    val transactionId: String,
)
```

- **Public port answers `404`:** hides the route completely (indistinguishable from an unknown path), and omits it from OpenAPI and generated TypeScript clients.
- **Internal port & platform paths work normally:** sagas, timers, in-process `CommandClient`, and peers on the internal port (bounded by `wow.callers.<service>.commands` and network isolation, [Close the internal port](../operate/security#close-the-internal-port)) can send it.
- Changing a public command to `@InternalCommand` is a breaking change in `checkWowManifest`; system commands are never internal.

## Write the root

Annotate the aggregate root class `@AggregateRoot` and inject its state via constructor. The compiler binds every non-private function annotated `@OnCommand` or named `onCommand`:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#submit -->

```kotlin
fun onCommand(command: SubmitOrder): OrderSubmitted {
    var totalUnits = 0L
    for (item in command.items) {
        totalUnits += item.quantity
        if (totalUnits > Int.MAX_VALUE) {
            reject(
                Rejections.QUANTITY_OVERFLOW,
                "The order's total quantity exceeds the maximum supported count.",
            )
        }
    }
    return OrderSubmitted(command.items)
}
```

**Supported return types:**

| Return value | Meaning |
| --- | --- |
| `Decision.events(e1, e2, …)` or event / `List<Event>` | Appends these events atomically as one stream |
| `Decision.NoOp`, `Unit`, `null`, or empty list | Accepted; no events written |
| `Decision.reject(code, message)` or `reject(…)` | Refused with declared error code ([Rejections and Error Codes](./rejections)) |

**Key compiler rules:**
- **One final command class per function:** command functions cannot take sealed types, interfaces, abstract classes, or open classes (each command is a distinct route); share logic via private helpers.
- **Declare produced events for `Decision`:** when returning `Decision`, list all possible event classes in `@OnCommand(produces = [...])` so the Manifest and kernel enforce them (use `@Suppress("UnlistedEvents")` if the function only rejects or returns `NoOp`). Non-sealed interface/abstract return types are compile errors.
- **Handler placement:** `@OnCommand`/`@AfterCommand` live on the `@AggregateRoot` class; `@OnSourcing` lives on the state class (or a root that is its own state); `@OnEvent`/`@OnSchedule`/`@OnRejected`/`@OnCommitted` live on processors. Mixing two handler kinds on one function fails the build.
- **Aggregate naming:** defaults to snake_case of the root class (`Order` → `order`, `ViewPreferences` → `view_preferences`) or `@Name`. Names follow `[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?`; `schedule` and `snapshot` are reserved in every context.

## Read the admitted command

Take `Command<X>` instead of `X` when the decision needs admission metadata:

| Member | Holds |
| --- | --- |
| `body` | The command `X` |
| `ref` | Context, aggregate name, tenant, and aggregate ID |
| `scope` | Caller's owner and space (filtered by aggregate ownership) |
| `headers` | Configured request facts (`wow.http.request-facts`), e.g. `app_id` |
| `causation`, `operator` | Causation chain and accountable operator |

<!-- sample: fragment -->

```kotlin
fun onCommand(command: Command<SubmitFeedback>): FeedbackSubmitted =
    FeedbackSubmitted(command.body.text, app = command.headers["app_id"])
```

You do not need manual ownership checks inside `onCommand`: the kernel enforces default ownership and `AccessPolicy` rules automatically ([Ownership and Access](./ownership#what-the-kernel-checks)).

## Take domain services

Parameters after the command are domain services (bound once from Spring beans by type, or by bean name via `@DependencyName("…")`) or `DecideScope`:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#confirm-stock -->

```kotlin
/**
 * Confirms one product. A confirmation the order does not wait for changes nothing: one read again from the
 * stock stream, or one that arrives after another product's shortage cancelled the order (that reservation is
 * released when the inventory hears of the cancellation).
 */
// Decision: the last confirmation produces two events, the item's and the order's.
@OnCommand(
    produces = [OrderStockItemConfirmed::class, OrderStockConfirmed::class],
    schedules = [CancelOrder::class],
)
fun onCommand(command: ConfirmOrderStock, paymentPolicy: PaymentPolicy, scope: DecideScope): Decision {
    val waiting = state.status == OrderStatus.AWAITING_VALIDATION &&
        command.productId in state.products() &&
        command.productId !in state.confirmedProducts
    if (!waiting) {
        return Decision.NoOp
    }
    val confirmed = OrderStockItemConfirmed(command.productId)
    if (state.confirmedProducts + command.productId != state.products()) {
        return Decision.events(confirmed)
    }
    scope.schedule(
        PAYMENT_GRACE_PERIOD,
        ScheduleRule.after(paymentPolicy.gracePeriod),
        CancelOrder(PAYMENT_TIMEOUT)
    )
    return Decision.events(confirmed, OrderStockConfirmed)
}
```

- **I/O execution modes:** mark blocking I/O (e.g. JDBC) `@Blocking` (runs on a virtual thread), use `suspend`, or return Reactor `Mono` (with `wow-reactor`).
- **Decide timeout:** I/O decide functions + after hooks are bounded by `wow.executor.decide-timeout` (default 2 min, configurable per aggregate; `0` disables) and answer `504 wow.command.decide-timeout` with nothing committed. See [Retry and Idempotency](../reference/retry-and-idempotency#kernel-write-path-retries-and-compensations) for virtual-thread interruption and retry details.

### Query the read side

Take `QueryApi` (or `NodeQueryApi` for trusted cross-tenant reads) from `me.ahoo.wow.api.read` as a service parameter when a decision must check another aggregate's snapshot. Prefer passing known facts in the command (via a `CommandTransformer` or saga) when possible, because reads re-run on conflict retries and snapshots follow the log asynchronously.

Read as `scope.command.recordedCaller` (the command's tenant, the caller's acting scope — or the command's scope when no caller is attached — and operator; deterministic across retries and topic deliveries, with no roles/claims). Even on an `Ownership.TENANT` aggregate (whose command scope drops the owner) or an `AggregateIdSource.OWNER` aggregate (whose command scope records the aggregate's id), `recordedCaller` preserves the caller's own acting scope and tenant-level statement. With no owner in that scope, it reads the whole tenant only when the caller reaches the whole tenant, or when no caller is attached and a commit derived the command; otherwise it reads only what records no owner:

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: QueryApi, scope: DecideScope): BookLent {
    queries.of(scope.command.recordedCaller).snapshots<AccountState>().state(command.accountId)
        ?: reject("library.book.no-account", "No account ${command.accountId}.")
    return BookLent(command.accountId)
}
```

For reads that must bypass policies (such as counting across an owner's aggregates), take `NodeQueryApi` and call `trusted()` — **always filter by `scope.command.ref.tenantId` yourself**:

::: warning Trusted reads cross tenants
`trusted()` reads every tenant. Always include `tenantId(scope.command.ref.tenantId)` in multi-tenant services.
:::

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: NodeQueryApi, scope: DecideScope): BookLent {
    val lent = queries.trusted().snapshots<BookState>().count(
        countQuery {
            filter {
                tenantId(scope.command.ref.tenantId)
                "state.account" eq command.accountId
            }
        },
    )
    if (lent.count >= MAX_BOOKS) {
        reject("library.book.too-many", "Account ${command.accountId} has $MAX_BOOKS books.")
    }
    return BookLent(command.accountId)
}
```

Unexpected read errors fail the command (`500 wow.command.failed`). In `aggregateSpec`, pass `memoryQueries { snapshots(...) }` as `QueryApi` ([Test Domain Code](./testing)).

## Ask the kernel for more

`DecideScope` exposes kernel capabilities atomically tied to the command's commit:

| Member | Does |
| --- | --- |
| `command` | The admitted `Command<*>` |
| `now` | Decision timestamp in epoch ms (normally recorded as commit time — always use this instead of system clock so tests control time; under manual `run-job` / `fire-timer` with `now`, `now` holds the simulated instant while the stream commits at the node clock) |
| `ids` | Node ID generators |
| `putResult(key, value)` | Attaches a transient key/value to the caller's response, captured at the call as an immutable JSON value (readers see JSON types, unserializable or JSON-`null` values fail the call; not persisted and omitted on duplicate retries) |
| `reject(code, message)` | Rejects the command with code and optional `extensions` ([Rejections](./rejections#reject-with-a-code)) |
| `reserve(namespace, key)` / `release(namespace, key)` | Atomically reserves or releases a unique key across aggregates ([Unique Keys](./unique-keys#reserve-a-key)) |
| `onAppendFailure { … }` / `attemptKey()` | Registers compensation for an external side effect if events fail to append ([below](#undo-an-outside-act)) |
| `afterAppend { … }` | Best-effort hook tried once after append; failures are logged and counted (`wow.command.hook.failures`), not raised (use a saga/reactor for durable work) |
| `schedule(key, rule, command, target)` / `cancelSchedule(key)` | Schedules or cancels a command atomically with the events (declare command classes in `@OnCommand(schedules = [...])`) |

Parallel child coroutines launched inside a suspending decision may call `DecideScope` concurrently (all reservations share one hold); calling `reserve`, `release`, `schedule`, or `cancelSchedule` after the decision has ended, or `onAppendFailure`, `afterAppend`, or `putResult` after the attempt has settled, fails with `Misuse.State`.

<!-- sample: fragment -->

```kotlin
fun onCommand(command: QuoteShipping, scope: DecideScope): ShippingQuoted {
    val cost = rates.costOf(state.weight, command.destination)
    scope.putResult("cost", cost)
    return ShippingQuoted(command.destination, cost)
}
```

## Undo an outside act

When a decision performs an external side effect before appending (such as authorizing a payment card), key it with `scope.attemptKey()` and register its undo via `scope.onAppendFailure`:

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: PayOrder, scope: DecideScope): Decision {
    val authorization = payments.authorize(state.totalAmount, key = scope.attemptKey())
    scope.onAppendFailure { payments.void(authorization) }
    return Decision.events(OrderPaid(authorization.id))
}
```

- **Two patterns:**
  1. **Undone external acts** take `scope.attemptKey()` (fresh on every attempt/retry) so retries after a conflict or rejection do not receive the voided call's cached response.
  2. **Standing Wow client calls** (not undone) automatically derive deterministic request IDs from the deciding command and call order ([Retry and Idempotency](../reference/retry-and-idempotency#derived-request-ids-in-decide-functions-and-service-routes)).
- **When `onAppendFailure` runs:** on rejection, `Decision.NoOp`, thrown exception, version conflict (before re-deciding), definitive store refusal, voided request, batch member not appended, or duplicate request detection — latest-first, awaited unconditionally. Each compensation or `afterAppend` action is tried once; every failure is counted in `wow.command.hook.failures` (`wow.kind=compensation` or `after-append`), and a non-fatal one either joins the failure the compensation undoes or is logged (naming the command id, command type, aggregate and reason).
- **When it cannot run:** unknown append outcome (`wow.command.unknown`) or process crash — pair irreversible outside acts with external expiry or reconciliation (which also covers a compensation that failed).
- **Reserved keys (`reserve`):** automatically register their own compensation (given up when events are surely not appended). Reserved and released keys travel with the appended events, and the built-in `wow.reservation` subscription confirms and releases them from the log so unknown outcomes or crashes lose none; the kernel also releases them right after append so released keys are free immediately. Only a hold named by no appended entry expires after 30 s for the next reservation to take.
- **Testing:** use `whenConflicted`, `expectCompensated`, and `expectContended` in `aggregateSpec` ([Test Domain Code](./testing)).

## Write the state

The state class holds one pure, I/O-free sourcing function per event, annotated `@OnSourcing` or named `onSourcing`:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderState.kt#sourcing -->

```kotlin
fun onSourcing(event: OrderSubmitted) {
    items = event.items
    totalAmount = event.items.fold(BigDecimal.ZERO) { total, item ->
        total + item.unitPrice.multiply(BigDecimal(item.quantity))
    }
    status = OrderStatus.SUBMITTED
}
```

- **Mutable or immutable:** return `Unit` to mutate in place, or return the exact state type for immutable evolution (nullable, supertype, or subtype returns are refused at build time).
- **Serializable fields:** initialize every property before the first event, keep mutable collections in a public `val` or `var` with `private set` (not behind a getter-only `val` over a private field), and avoid generic type parameters on states, roots, or events or `me.ahoo.wow.api.query` types inside states/events. See [Schema Introspection and Serialization Rules](../reference/schema-and-serialization#states-and-snapshot-round-trip-probing).
- **Keep each mutable object in one member:** a snapshot stores the state as JSON without object identity, so one mutable object held in two members reads back as two separate objects after a snapshot load and later mutations through one member diverge from the other. Store the object in one member and its identifier in the other — `aggregateSpec` catches this when a later command mutates an object added by an earlier command or `given(...)` (though not sharing built inside `givenState` or mutations already completed inside `given(...)` history).
- **Never mutate state in `onCommand`:** `aggregateSpec` compares state before and after every decision and fails if mutated directly.
- **Access attributes:** mark state members `@Access` to feed your `AccessPolicy` ([Ownership and Access](./ownership#declare-access-attributes)).

### Construct the initial state

The generated model constructs an empty state using one of four constructor shapes (primary constructor if valid, else fewest-argument accessible constructor):

| Constructor | Passed by kernel |
| --- | --- |
| `()` | No arguments (**recommended** — ID and tenant already live in `ref` and streams) |
| All parameters have defaults | No arguments (defaults kept; note `(id: String = "")` does **not** receive the aggregate ID) |
| `(id: String)` (no default) | Aggregate ID |
| `(id: String, tenantId: String)` (no default) | Aggregate ID and tenant ID (by position) |

### Read the commit

Take `EventStream` as the second parameter of `onSourcing` to read deterministic commit metadata (`commitTime`, `operator`, `version`, command IDs) — identical on live decide and every future replay:

<!-- sample: fragment -->

```kotlin
fun onSourcing(event: OrderPaid, commit: EventStream) {
    paidAt = commit.commitTime
    paidBy = commit.operator?.id
}
```

`commit.commitTime` equals the decision's `scope.now` for normal and `@OccurredAt` commands; when a manual `run-job` or `fire-timer` passes an explicit `now`, `scope.now` holds that simulated instant while `commit.commitTime` stays on the node clock (carry the decision time on the event if domain state needs it). Immutable states take `(event, commit): OrderState`; DSL models use `evolve<E> { event, commit -> … }`.

### Read no clock

A state must be a pure function of its events: **never read system clocks, random sources, or the JVM's default time zone or locale** in state properties or sourcing functions. Take time from events or `commit.commitTime`, take IDs from `scope.ids`, pass an explicit `ZoneId` or `Locale` (such as `ZoneOffset.UTC` or `Locale.ROOT`), and store deadlines rather than computing `isExpired` inside the state.

`aggregateSpec` automatically replays every commit after advancing the JVM clock and under another default time zone and locale, failing if the serialized state JSON differs. When the Detekt Gradle plugin (`io.gitlab.arturbosch.detekt`) is applied, `me.ahoo.wow` (and single-module `me.ahoo.wow.service` builds that declare aggregates) automatically runs Wow's purity rules in `check` via `wowDetektPurity` (`wow { detektPurity = true }` by default; set `detektPurity = false` to opt out) and layers them onto `detektMain` to refuse clock, random, default-zone, and default-locale calls at build time. For non-aggregate adapters in a domain module (such as `@ServiceRoute` handlers or infrastructure helpers), exclude their paths explicitly via `wow { detektPurityExcludes.add("com/example/adapter/") }` (trailing `/` matches all nested files; relative patterns are anchored to match Detekt's absolute paths, patterns broad enough to match an entire main source root fail the build instead of silently exempting aggregates, and on `detektMain` a project's own detekt rules — including custom `ForbiddenMethodCall`/`ForbiddenImport` lists — still run) or annotate locally with `@Suppress("ForbiddenMethodCall")` / `@file:Suppress("ForbiddenImport")`.

## Run code after every command

Annotate a root method `@AfterCommand` (or name it `afterCommand`) to run after every matching command (`include`/`exclude`) that was not rejected. It receives the pre-command state, can append additional events in the same atomic commit, or reject/abort the entire command (running `onAppendFailure` compensations with nothing written).

## Lifecycle commands

Every aggregate automatically supports four system commands from `me.ahoo.wow.api.lifecycle`: `DeleteAggregate`, `RestoreAggregate`, `TransferOwner`, and `TransferSpace`.

- A deleted aggregate refuses all commands except `RestoreAggregate`, `CancelSchedule`, and command functions marked `@OnCommand(onDeleted = true)`.
- Redundant lifecycle transitions (restoring a live aggregate, transferring to the current owner/space, or returning redundant `AggregateDeleted`/`AggregateRestored` events) become no-ops and release any tentative key reservations.
- Narrow the enabled set via `@AggregateRoot(lifecycle = [...])` (empty disables all). Aggregates with `Ownership.TENANT` or `AggregateIdSource.OWNER` automatically exclude `TransferOwner` (explicitly listing it fails compilation).

## Test it

Test command functions, rejections, conflicts, timers, and state determinism in milliseconds with `aggregateSpec`: [Test Domain Code](./testing).

## Next

- [Rejections and Error Codes](./rejections): declare domain error codes with HTTP statuses and structured extensions.
- [Write a Saga](./sagas): turn committed events into reliable cross-aggregate workflows.
- [Import from Another System](./importing): migrate aggregates with their original historical timestamps.
