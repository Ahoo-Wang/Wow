---
title: Migrate the Source
description: Rewrite a 9.x service's Kotlin source for V10 with the wow-migrate Skill—what every 9.x construct becomes, what `migration-map.json` records, and what requires manual decisions.
---

# Migrate the Source

Rewriting a 9.x service for V10 turns reflection-based plumbing into compile-time Kotlin contracts: annotations drop 9.x attributes, command bodies carry only business data, domain exceptions become typed rejections, and processors become independent subscriptions. The `wow-migrate` Agent Skill walks you through the rewrite and writes every rename and structural change into `migration-map.json` for [Migrate the Data](./data). For the exhaustive lookup reference the Skill follows, see `skills/wow-migrate/references/v9-to-v10.md`.

## Before you start

- **Map the estate first.** Build the estate's API dependency graph (cycles included) before editing code, and rewrite from the leaves up: shared libraries → api modules → domains → servers, base services before consumers ([Cut Over](./cutover#find-the-estate)).
- **Start on the last 9.x minor.** V10 migrates from the last 9.x minor release only; upgrade within 9.x first.
- **Use Gradle, JDK 21, and Kotlin with KSP.** V10 generates model bindings and Manifests at build time in Gradle. Maven services move to Gradle as part of migration.
- **Pin the target V10 version.** Verify every annotation, signature, route, and config key against the exact V10 version you target.
- **Rewrite source; convert data.** Never edit stored 9.x events to fit new code—`migration-map.json` and `migrate-data` handle the conversion.

## Run the Skill

Install the `ahoo-wow-skills` plugin from the Ahoo Skills Hub—or copy `skills/wow-migrate` from your pinned Wow tag into your agent's skills directory—and ask the agent to migrate your service, naming both the 9.x and V10 versions.

- **Staged gates:** The Skill works through build → source → map → runtime verification against real HTTP requests.
- **Never guesses:** Whenever a semantic decision cannot be inferred (such as key tenancy or resource ownership), it asks or leaves a non-compiling `TODO(wow-migrate)` marker.

A source rewrite is accepted once the service compiles under the V10 compiler and its domain tests pass. Data correctness is proven next, when `migrate-data compare` verifies rebuilt states against 9.x snapshots.

## The build

| 9.x | V10 |
| --- | --- |
| `wow-spring-boot-starter` with capability variants | `wow-spring-boot` plus one module per technology: `wow-postgres`, `wow-mongo`, `wow-kafka`, `wow-http`, `wow-cosec` |
| `wow-core`, `wow-spring`, `wow-webflux`, `wow-metadata`, `wow-schema` | `wow-kernel`, `wow-runtime`, `wow-http`, `wow-manifest` |
| Manual `ksp("me.ahoo.wow:wow-compiler")` | Role-based Gradle plugins: `id("me.ahoo.wow")` on domain modules (KSP), `id("me.ahoo.wow.api")` on api modules, `id("me.ahoo.wow.service")` on server modules (Manifest tasks) |
| `wow-query` in domain code | `wow-query-api`: query types, Kotlin DSL, and field annotations |
| `ISingleQuery`, `IListQuery`, `IPagedQuery`, `ICursorQuery`, `ICountQuery`, `IPagedList` | Final classes `SingleQuery`, `ListQuery`, `PagedQuery`, `CursorQuery`, `CountQuery`, `PagedList` built via `of` factories or DSL; generic helpers take `Queryable<Q>` or `FilterCapable<Q>` |
| Constructing DSL classes (`ListQueryDsl().apply { … }.build()`) | Entry functions (`listQuery { … }`, `pagedQuery`, `singleQuery`, `cursorQuery`, `countQuery`, `aggregation`, `filter`, `projection`, `sort`, `pagination`): constructors and `build()` are internal. Extension functions like `fun ListQueryDsl.mine()` still work |
| `ListQuery(limit = 0)` for all matches | Omitting `limit` uses the entry's default list size and rejects larger results (and `0`); read all matches via `queryApi.trusted().unbounded()` or `stream` |
| `CursorQuery` without `size` (`CursorQuery.DEFAULT_SIZE` = 10) | Omitting `size` uses `default-list-size` (100), capped at `max-page-size` (100); `DEFAULT_SIZE` is gone—pass `size = 10` explicitly to keep pages of 10 |
| Custom `MaskStrategy`, `mask(value: String)` | `mask(value: SensitiveValue)`: read raw text via `value.value` alongside `level` (lambdas read `it.value`) |
| `limit(Int.MAX_VALUE)` for all matches | Refused: in-process lists cap at `max-list-size` (1,000, failing with `size-out-of-range`) and pages cap at `max-page-size` (100). A 9.x job reading a page of 200 fails (`In-process page size[200] must be between 1 and 100.`), retries, and parks—page by 100 or use `NodeQueryApi.trusted().unbounded()` / `stream` ([Queries](../guide/queries#bounds)). Caller-facing reads must paginate |
| Aggregation truncated at `limit` in key order | Requires both `sort` and `limit` for top-N; any aggregation without both (including sorted without `limit`) fails with `wow.query.too-many-groups` (400) if groups exceed the limit (100 by default) |
| `Pagination.offset()` returning `Int` | Returns `Long` |
| `wow-test` (`AggregateSpec`) | `wow-test` with functional `aggregateSpec` and `sagaSpec` |
| `wow-redis`, `wow-bi`, `wow-apiclient`, `wow-compensation-*` | Removed: no Redis backend; replaced by ClickHouse sink, `CommandClient` / `QueryApi`, and per-node failure ledgers |
| `wow-cocache` | V10 `wow-cocache`: owning context writes one shared cache per aggregate type, readers inject `StateViewCache<V>`; reader-side index/join caches have no counterpart |
| Handlers returning `Mono` or `Flux` | `suspend` functions, or Reactor via `wow-reactor` |

Build requirements and staged-migration pitfalls:

- **Gradle 9+ and Kotlin 2.3+.** Upgrade any Gradle 8 wrapper first.
- **Staged compilation needs aggregate closures.** KSP reads entire source roots and ignores source-set `exclude` rules, so migrating part of a domain requires syncing those files into a separate source directory. Include each aggregate's full closure—every other aggregate whose `<State>Properties` it queries and every target aggregate a saga sends commands to—repeating until closed. When switching back to `src/`, run one clean build (`./gradlew :<module>:clean build`): Wow's plugins declare source roots as task inputs to force full rebuilds, whereas standalone KSP modules can otherwise hit `"No Manifest fragment and no model provider"` ([A build fails over contracts](../operate/troubleshooting#a-build-fails-over-contracts)).
- **Pin `contractPackage` and consolidate api modules.** Every domain module whose api module carries its contract must set `wow { contractPackage = "…" }` from the first aggregate onward so `<Context>Contract` stays at a stable package; otherwise `generateWowContract` fails and prints the exact line ([The contract code of the api module](../guide/generated-code#the-contract-code-of-the-api-module)). All commands and events of one context must live in that single api module.
- **Avoid KSP classpath clashes during mixed-version builds.** If migrating an api module first, declare only `id("me.ahoo.wow.api") version "…" apply false` on the root build (it brings no KSP, leaving 9.x modules on their own KSP version). Applying `me.ahoo.wow` or `me.ahoo.wow.service` at the root adds Wow's KSP to every module's classpath, causing 9.x modules that still pin a KSP version to fail before Wow runs:

```text
Error resolving plugin [id: 'com.google.devtools.ksp', version: '2.3.6']
> The request for this plugin could not be satisfied because the plugin is already on the classpath with an unknown version, so compatibility cannot be checked.
```

Drop the version in those modules (`id("com.google.devtools.ksp")`), or declare Wow plugin versions in `settings.gradle.kts` ([Add Wow to an Existing Service](../start/existing-project)). If a domain module applies `me.ahoo.wow` under a root build declaring only the api plugin, Gradle fails naming the exact `id("com.google.devtools.ksp") version …` line to add.

See [9.x Capabilities in V10](./capabilities) for where every other 9.x feature went.

## Annotations

All retained annotations stay in `me.ahoo.wow.api.annotation`. The V10 compiler reports every removed annotation as a compile error naming its replacement.

| 9.x | V10 |
| --- | --- |
| `@BoundedContext(name, alias, …, aggregates)` | `@BoundedContext(name, description)`; the context name appears in every command, event, and route name, so choose it deliberately |
| `@AggregateRoot(commands = [...])` | `@AggregateRoot(lifecycle, published, publishState, topic, ownership, idSource, snapshot, stateRevision, retiredEvents)`; mounted commands use `@MountedCommand` with a `CommandTransformer` placed in the aggregate's domain module |
| `@OnCommand(returns = [...])` | `@OnCommand(produces = [...])`, needed only when the function returns `Decision` |
| `@Event(revision = "0.0.1")` | `@Revision(n)`; migrated 9.x shapes are revision `1` |
| `EventUpgrader` | `@Upgrade(event, from)` on an `ObjectNode -> ObjectNode` function |
| `DroppedEvent` | `@AggregateRoot(retiredEvents = ["<stored name>"])` |
| `@StatelessSaga`, `@ProjectionProcessor`, `@EventProcessor` | `@Saga`, `@Projection`, `@Reactor` |
| `@OnEvent(vararg aggregates)`, `@OnStateEvent`, `@OnMessage` | `@OnEvent`, taking `StateEvent` or `StateTypedEvent<S, E>` |
| `@Retry(maxRetries, minBackoff, executionTimeout)` | `@Retry(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)` for in-process retries; 9.x long-horizon values move to `wow.subscriptions.[<context>.<processor.function>].parked.*` (`executionTimeout` → `claim-ttl`). Each attempt caps at 5 minutes by default (`0` for unlimited)—set `timeout` explicitly for longer 9.x handlers |
| `@OnError` | Removed: return a rejection with events (`reject(code, message, events)`) declared in `@OnCommand(produces = […])` ([Rejections](../guide/rejections#reject-with-events)), and compensate in a `@Saga`'s `@OnRejected` handler. Rewriting duplicate-id errors has no V10 form: creating an existing aggregate returns `wow.aggregate.exists` before decide runs |
| `@PreparableKey` | `DecideScope.reserve(namespace, key, tenancy)` |
| `@AggregateId` on a command property | Kept: the body names the aggregate and the route omits `{id}`. Delete fields that 9.x only bound from the path ([What a command body holds](#what-a-command-body-holds)) |
| `@TenantId`, `@OwnerId`, `@AggregateVersion` on command fields | Removed: tenant and owner come from the caller; expected version comes from `If-Match` |
| `@StaticTenantId` | Host config `wow.aggregates.[<context>.<aggregate>].tenant`, mirrored in `migrate-data.json`'s `tenants` ([Check the map](./data#_2-check-the-map)) |
| `@StaticAggregateId` | Removed ([9.x Capabilities in V10](./capabilities)) |
| `@AggregateRoute`, `@CommandRoute` | Removed: routes derive from the Manifest |
| `@CommandRoute(enabled = false)` | Platform-only commands (sagas, timers, in-process gateway, internal peers) take `@InternalCommand` so the public port hides them while the internal port accepts them unless restricted by `wow.callers.<service>.commands` ([Keep a command internal](../guide/aggregates#keep-a-command-internal)). Commands formerly called by hand-written user routes stay public on generated routes ([Routes, tenancy and ownership](#routes-tenancy-and-ownership)) |
| `@AggregateOwner(OwnerPolicy.*)`, `@Spaced` | `@AggregateRoot(ownership = Ownership.OWNER \| TENANT)`; owner and space come from the caller. `OwnerPolicy.AGGREGATE_ID` becomes `idSource = AggregateIdSource.OWNER` (legacy instances created without an owner are filled only when the map opts in: [Check the map](./data#_2-check-the-map)). Neither `TENANT` nor `idSource = OWNER` aggregates expose `wow.lifecycle.TransferOwner` ([Lifecycle commands](../guide/aggregates#lifecycle-commands)) |
| `@VoidCommand`, `@Order`, `@EntityObject`, `@ValueObject` | Removed |
| *(none)* | `@ErrorCode`, `@Alias`, `@QueryIndex`, `@Access` |

**Inherited read-model annotations:** V10 inherits `@Sensitive` and `@Query…` annotations from overridden interface getters (such as `@get:Sensitive` on a shared 9.x read interface) onto the state class ([Annotations a property inherits](../guide/queries#annotations-a-property-inherits)). Because `@Sensitive` cannot be dropped by an override, fields previously returned unmasked when the 9.x state did not repeat the annotation are now masked—inspect `x-wow-sensitive` in your merged Manifest once.

## What a command body holds

A command body holds pure business data. Delete tenant, owner, version, and route annotations: tenant, owner, and space come from `command.scope` (the authenticated caller), expected version comes from `If-Match`, and the aggregate reference is `command.ref` unless the body names it.

- **Path-bound ids (`@CommandRoute.PathVariable` + `@AggregateId`):** Delete the field and read `command.ref.id`; the command keeps its `/{id}/` route (a fieldless command becomes an `object`).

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

- **Business-key or computed ids:** Keep `@AggregateId` on the property (never `@get:AggregateId`, which does not compile, and never alongside `@get:JsonIgnore`, which fails the build because Wow JSON serializes the id). Its route omits `{id}`, requires no `CommandTransformer`, and clients send to the route without `{id}` ([HTTP and TypeScript Clients](./http-and-clients#routes); [Name the aggregate in the body](../guide/aggregates#name-the-aggregate-in-the-body)):

<!-- sample: fragment -->

```kotlin
data class AdjustStock(val warehouseId: String, val code: String, val delta: Int) {
    @AggregateId
    val stockId: String get() = "$warehouseId-$code"
}
```

- **Unmarked `id` properties (`Identifier.id`):** V10 never infers an aggregate id from a property's name. Compiler check `UnmarkedAggregateId` flags every unmarked `id` property across domain and api modules (compile error on creating commands, warning on others). If `id` comes from an external or shared interface default getter, override it on the command:

<!-- sample: fragment -->

```kotlin
data class CreateShelf(override val warehouseId: String, override val code: String) : ShelfIdSpec {
    @AggregateId
    override val id: String
        get() = super<ShelfIdSpec>.id
}
```

Leaving a creating command's `id` unmarked causes sagas (`body.toCommandRequest()`) and clients to mint a random generated id—creating a different aggregate and accepting duplicates instead of returning `wow.aggregate.exists`.

- **Inside decide:** `CommandMessage<X>` → `Command<X>`, `command.aggregateId.id` → `command.ref.id`, `command.ownerId` → `command.scope.ownerId`, `CommandResultAccessor` → `DecideScope.putResult`, and in-decide id generation → `scope.ids.next()`.
- **Querying inside decide:** Snapshots update asynchronously after each commit (as in 9.x), so a recent saga write may not be visible yet. Let callers retry missing-row refusals, or have the saga pass the required fact in its command.

## Exceptions become rejections

Replace `require`, `check`, and thrown domain exceptions with `Decision.reject(code, message)` backed by `@ErrorCode` declarations beside the aggregate (default HTTP status 422; set `status` to preserve a 9.x status clients expect):

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#rejections -->

```kotlin
/**
 * The codes the aggregate rejects a command with, by their local names: the compiler and the kernel name them
 * `<context>.order.<code>`, as its peers read them from the api's generated contract.
 */
object Rejections {
    @ErrorCode(description = "The order's status does not allow the command.", status = 409)
    const val WRONG_STATUS = "wrong-status"

    @ErrorCode(description = "A payment pays the order's total amount.")
    const val WRONG_AMOUNT = "wrong-amount"

    @ErrorCode(description = "The order's total quantity exceeds the maximum supported count.")
    const val QUANTITY_OVERFLOW = "quantity-overflow"
}
```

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

- **Structured details:** Move 9.x `bindingErrors` into rejection `extensions` (or `message`), which RFC 9457 problems expose as top-level members; update clients accordingly.
- **Input validation vs domain rejections:** Replace `CommandValidator` and stateless `require` checks on command fields with Jakarta Bean Validation constraints (like `@field:NotEmpty` and `List<@Valid OrderItem>` on `SubmitOrder`; use `@field:Valid` for a single nested object, and `List<@Valid OrderItem>`, with `-Xemit-jvm-type-annotations` enabled on that Kotlin module, for collection elements): admission checks them and answers `wow.command.invalid` (400). Rules needing aggregate state remain rejections.

## Events and state

- **Names.** V10 events use `<context>.<aggregate>.<Name>` (9.x used snake_case like `order_created`). Map old names in `migration-map.json` rather than pinning 9.x spellings with `@Name`.
- **Revisions.** Whenever a V10 event shape differs from what 9.x stored (removed identity field, dropped computed property), bump `@Revision` and write an `@Upgrade` from revision `1` covered by a test using a real 9.x payload.
- **Visibility & completeness.** Annotated `@OnCommand`, `@OnSourcing`, and `@OnEvent` functions cannot be `private` or Kotlin `protected` (compile error—use `internal` or `public`; only unannotated private functions are ignored). Every emitted event must have an `onSourcing` function (empty if state is unchanged), and every non-null state property must be initialized by the creation event (`lateinit` assigned in `onSourcing` is fine). `StateAggregateTagsExtractor` and applied tags become `@Access` attributes ([Tags and attribute-based access](#tags-and-attribute-based-access)).
- **Mutable `val` collections and fields without setters.** Properties like `val items = sortedSetOf<…>()` or body `val`s deserialize as in 9.x (`ALLOW_FINAL_FIELDS_AS_MUTATORS` is enabled in Wow JSON even though Jackson 3 defaults it off). Computed getters without backing fields are written and not read.
- **Date-times with offsets.** `OffsetDateTime` and `ZonedDateTime` preserve their serialized offset (`+08:00` stays `+08:00` instead of normalizing to UTC as in 9.x). Compare instants with `isEqual` or `toInstant()`, not `==`. `ZonedDateTime` serializes with its offset rather than region id and reads back as a fixed offset.
- **No wall-clock calls in `onSourcing`.** Replace `System.currentTimeMillis()` / `LocalDateTime.now()` in `onSourcing` with an event field or `commit.commitTime`; specs fail any sourcing function that reads the clock ([Testing](../guide/testing#expect)).
- **Deleted events.** Delete the class and sourcing function, list the stored name in `retiredEvents`, and map it with `"retire": true`.
- **Wow query types stored in events or state.** The `Condition` protocol is gone and kernel JSON has no codec for `me.ahoo.wow.api.query` types (builds refuse any command, event, state, or route holding them). Store your own model and write an `@Upgrade` from the 9.x JSON.
- **Commit metadata and decision time.** Replace `DomainEvent<E>` parameters in `onSourcing` with `(event: E, commit: EventStream)`: `createTime` → `commit.commitTime`, `header.operator` → `commit.operator?.id`, `version` → `commit.version` ([Read the commit](../guide/aggregates#read-the-commit)). In command functions, replace system clock / injected `Clock` calls with `scope.now` (epoch millis), and pass the decision date into helpers whose defaults call `LocalDate.now()` / `LocalDateTime.now()`. In tests, control time with `aggregateSpec(…, start = instant)` and `advanceTime`.

## Processors

Every processor carries exactly one of `@Saga`, `@Projection`, or `@Reactor`; each `@OnEvent` handler defaults to its own subscription named `processor.function`. Handlers receive `StateEvent` (or `StateTypedEvent<S, E>`), and sagas return `CommandRequest`s that the runtime converts into deterministic commands:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#derive -->

```kotlin
@OnEvent
fun onOrderSubmitted(
    event: StateTypedEvent<OrderState, OrderSubmitted>
): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
```

Key behavioral changes when porting processors:

- **Cross-handler ordering is no longer implicit.** 9.x (9.0–9.9) ran all stateless saga functions in one dispatcher (`<context>.StatelessSagaDispatcher`) that processed one aggregate's events strictly in order across all functions. In V10, separate subscriptions have independent checkpoints with no ordering between them—even for the same aggregate ([Order between handlers](../guide/sagas#order-between-handlers)). Before porting a saga, group functions that read the same aggregate and send ordered steps to dependent targets into a single handler (or shared subscription).
- **Handling rejected derived commands (`@OnRejected`).** Port 9.x `onError` logic to `@OnRejected`. For 9.x sagas that ignored failures (logging and continuing), choose per command:
  - Omit `@OnRejected` *(V10 default)*: any rejection parks the saga's source aggregate until resolved, regardless of target context ([Handle a rejection](../guide/sagas#handle-a-rejection)).
  - Declare `rejected.accept(code, …)` *(recommended when ignoring known codes)*: accepts expected codes (logged under `wow.saga.rejection`) and immediately parks on unexpected rejections.
  - Return `Unit`: accepts every rejection code—safe only when saga handlers have no ordering dependencies, otherwise out-of-order steps can silently drop at `INFO`.
  - Compensations are not compensated: a rejected command emitted by `@OnRejected` or `@OnCommitted` parks the aggregate directly, so multi-step handovers must derive compensable steps from `@OnEvent`.
- **Derived request ids, access attributes, and peer streams.** A 9.x literal `requestId` on a derived command becomes only a business key within the execution's deterministic request id ([Build the commands](../guide/sagas#build-the-commands)). Sagas reading 9.x tags now read access attributes on `event.state`. Cross-context processors read the peer's published stream via its `*-api` jar ([Published Streams](../guide/published-streams)).
- **Backfills and schedules.** Periodic Simba or `@Scheduled` jobs that derive commands move to `@OnSchedule` ([Scheduled Commands](../guide/scheduling)). A 9.x `DomainEventCompensator` backfill cannot be ported as a newly named handler with `start = BEGINNING`: a saga or reactor passes over history imported from 9.x regardless of `start`, with no log or parked entry ([Start V10 and switch traffic](./data#_8-start-v10-and-switch-traffic)). Port a command-sending backfill as an `@OnSchedule` saga job that returns the commands and is run on demand, reading through `context.queries.trusted().unbounded()` (other lists and pages are capped; see [Scheduled jobs](#scheduled-jobs) for cross-tenant scope, `targetTenant`, and on-demand runs). A `@Sensitive(DISPLAY)` field reads masked unless `.revealed()` is chained when a command carries it; `CONFIDENTIAL` fields are never revealed, so take such values from elsewhere. Because each run—and the job's own cron—sends commands under new ids, make the target idempotent (no-op or reject duplicates), give the job a rare cron (such as `cron = "@yearly"`), and remove it in a later release. A backfill that fills a read model is a projection and needs none of this: a new projection reads imported history from the beginning ([Rebuild and Replay](../operate/replay)).

### Scheduled jobs {#scheduled-jobs}

Porting a 9.x scheduled job to `@OnSchedule` introduces four differences—three of them silent:

- **Time zone defaults to UTC.** 9.x evaluated cron in the server's time zone; V10 evaluates in UTC unless you specify `@OnSchedule(timeZone = "Asia/Shanghai")` or `wow.schedules.<name>.time-zone`. Porting a daily job without setting `timeZone` silently shifts its schedule by your zone offset.
- **Multi-tenant execution.** `SYSTEM` jobs (default) run once in the default tenant (`context.queries` reads the default tenant; use `context.queries.trusted()` across tenants and `targetTenant` on derived commands). `TENANT` jobs run per enabled tenant via `wow.schedule.EnableJob` (`POST /<context>/schedule/<job>/wow.schedule.enable-job`): the host auto-enables none, so enable existing tenants at migration and new tenants at onboarding.
- **On-demand runs.** Job aggregates accept enable, reschedule, and disable; trigger immediate runs for backfills or testing via `POST /wow/ops/schedules/run-job` ([Run a job or timer on demand](../guide/scheduling#run-on-demand)), or keep an application endpoint that sends the commands directly.
- **Cron only (no fixed rate/delay).** Convert configured fixed rates into `wow.schedules.<name>.cron` (for example, `0 */5 * * * *` for every five minutes).

A 9.x scheduler that sends a command and waits for processing before sending the next cannot be a plain `@OnSchedule` derivation (adding a wait or timeout to a derived request permanently fails and parks the job). Use one of two supported patterns:

- **Commands to another context:** call each sequentially with `context.call(request)` (returns on peer commit, declared in `@Sends(calls = [...])`; calling the job's own context refuses startup).
- **Commands to the same context, or waiting past commit:** keep the scheduler outside the service as a single process calling `CommandClient` with `wait` (target the public port in user mode to wait past commit: [How far a wait goes](../guide/calling-services#how-far-a-wait-goes)). Wow provides no external lock, so running it inside service nodes runs it on every node.

## Reserved keys

A 9.x `PrepareKey` becomes a reservation acquired inside decide: it commits with the events, and the built-in `wow.reservation` subscription confirms it from the log. Because 9.x keys were global while V10 keys default to per-aggregate-type and per-tenant (unless `ReservationTenancy.SYSTEM`), decide the tenancy for each key and mirror its `namespace` and `tenancy` in `migration-map.json`'s `reservations`. Keys shared across multiple aggregate types become a dedicated aggregate whose id hashes any personal value ([Unique Keys](../guide/unique-keys#a-key-unique-across-aggregate-types)).

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#take -->

```kotlin
/** Takes [name] for this brand, or rejects the command when another brand holds it. */
private suspend fun take(name: String, scope: DecideScope) {
    if (!scope.reserve(CatalogNames.BRAND_NAMES, CatalogNames.key(name))) {
        reject(Rejections.NAME_TAKEN, "Another brand is named \"${name.trim()}\".")
    }
}
```

Migrating 9.x `reprepare`:

- **Renaming a key on the same aggregate:** reserve the new key and release the old one in a single decision.
- **Moving a key between aggregates:** has no single-call equivalent ([Move a key to another aggregate](../guide/unique-keys#move-a-key-to-another-aggregate)). Choose either a [saga handover](../guide/unique-keys#handover-through-a-saga) (eventually consistent) or [modeling the key as its own aggregate](../guide/unique-keys#key-held-as-an-aggregate) when the key must hold an owner atomically at every moment.

See [Unique Keys](../guide/unique-keys) for the full reservation model.

## Routes, tenancy and ownership

- **Manifest-derived routes & ownership.** Routes follow `POST /<context>/<aggregate>/<id>/<command>` with no tenant/owner path prefixes. Fixed tenants move to host configuration; tenant-shared resources use `Ownership.TENANT`; owner-addressed aggregates (`OwnerPolicy.AGGREGATE_ID`, such as a user's cart) use `idSource = AggregateIdSource.OWNER` and drop manual ownership checks ([One aggregate per owner](../guide/ownership#one-aggregate-per-owner)). A domain command may emit both its domain event and `OwnerTransferred` in one atomic commit (unless ownership is fixed), while `wow.lifecycle.TransferOwner` handles standalone transfers. Rewrite custom 9.x starter routes using transformers, snapshot queries, and `Decision.NoOp` ([HTTP and TypeScript Clients](./http-and-clients)).
- **Stricter aggregate id syntax.** V10 refuses ids containing `/`, `;`, `\`, control characters, leading/trailing whitespace, `.` / `..`, >256 characters, or >512 UTF-8 bytes ([Aggregate ids](../reference/http#aggregate-ids)). Change generators that build ids like `"$warehouseId/$sku"` to safe separators (`-`) before cut-over; `migrate-data check` flags existing invalid ids for cleanup or exclusion ([Migrate the Data](./data#_2-check-the-map)).
- **Deciding `@CommandRoute(enabled = false)`.** Check who invoked it in 9.x before porting:
  - *Internal-only* (sagas, timers, other services): mark `@InternalCommand`.
  - *Called via a hand-written user controller:* keep it public on its generated route, moving custom id logic into a `CommandTransformer` and cross-scope logic into `Wow-Scope`. (For example, the 9.x view store's `SetViewPreferences`, `SetDatasetWording`, `ClearDatasetWording`, and `ClaimView` stay public in V10—the first three derive ids via transformers, and `ClaimView` uses `Wow-Scope`.)

## Tags and attribute-based access

V10 replaces 9.x tags with typed **access attributes** (`@Access` members on state) evaluated by an **access policy** bean against caller claims ([Ownership and Access](../guide/ownership#declare-access-attributes)):

- **Derived tags (`StateAggregateTagsExtractor`):** become one `@Access` property or zero-arg state function per key (`String`, number, `Boolean`, enum, or `Set` of them), recomputed on every commit.
- **Applied tags (`ApplyResourceTags`):** become `@Access` fields on state updated by the aggregate's own domain command and event (such as `TagOrder` / `OrderTagged`). The sourcing function replaces all applied fields (clearing absent ones, matching 9.x full-map replacement), and the command's route replaces `PUT …/{id}/tags`.
- **Both applied and derived:** the extractor always won in 9.x, so make it an `@Access` function and omit the applied event values.
- **Unused keys:** drop keys no policy reads and record why in `migration-map.json` (dropping a key can change read visibility).
- **ABAC rules:** convert 9.x `abac.*` rules into an `AccessPolicy<State>` bean combining comparisons with `allOf`:

<!-- sample: fragment -->

```kotlin
@Bean
fun orderAccess(): AccessPolicy<OrderState> = accessPolicy {
    read { caller ->
        allOf(
            OrderStateAccess.REGION isIn caller.claims("region"),
            OrderStateAccess.TEAMS containsAny caller.claims("teams"),
        )
    }
    write { caller -> ownerAndSpace(caller) }
}
```

Claims match principal attribute names verbatim (including any `abac.` prefix unless your IdP strips it). Because a policy replaces default owner/space checks for both reads and writes, keep `ownerAndSpace(caller)` wherever 9.x relied on it ([Write an access policy](../guide/ownership#write-an-access-policy)). Watch three fail-closed defaults that differ from 9.x:

- **Callers without claims:** denied by default (9.x allowed them everywhere); add an explicit rule such as `allowIf(caller.hasRole("auditor"))`.
- **Aggregates missing an attribute:** match no comparison (9.x treated them as public); declare public rows explicitly with `isNull()` inside `anyOf` or `allowAll()`.
- **Unstamped imported streams:** hidden under access policies until `migrate-data snapshot` (or the access walk) stamps them ([Migrate the Data](./data#_7-the-access-attributes)).

Map the 9.x tags event in `migration-map.json` with `"tags": true` and map each tag key to its attribute ([The map](../reference/migrate-data#tags)).

## The migration map

Every rename, context move, revision change, retirement, and reservation is recorded in `migration-map.json` (format `1`):

<!-- sample: fragment -->

```json
{
  "format": 1,
  "headers": { "app_id": "app_id" },
  "aggregates": [
    {
      "from": "example-service.order",
      "to": "example.order",
      "commands": [{ "from": "create_order", "to": "CreateOrder" }],
      "events": [
        { "from": "order_created", "fromRevision": "0.0.1", "to": "OrderCreated", "toRevision": 1, "upgrade": "upgradeOrderCreatedFrom1" },
        { "from": "order_archived", "to": "OrderArchived", "retire": true }
      ],
      "reservations": [{ "from": "order_no", "namespace": "order.number", "tenancy": "TENANT" }]
    }
  ]
}
```

Map every command and event 9.x code *can* emit—not just what exists in the store today—because anything 9.x writes before cut-over stops the import if unmapped. Record renamed state properties under `"state": {"fields": …}` so `compare` aligns them. `migrate-data check` validates the full map before writing anything ([Migrate the Data](./data)).

## Tests {#tests}

`AggregateSpec<A, S>` becomes the functional `aggregateSpec` over the generated model (`given`, `whenCommand`, `expectEvents`, `expectRejected(code)`, `expectState`). Keep every 9.x scenario and add coverage for each new rejection code, `@Upgrade` function, and scope guard replacing a removed ownership policy ([Testing](../guide/testing)).

::: warning Consecutive `whenCommand` calls chain
In 9.x, sibling `whenCommand` calls inside one `on { … }` or `givenEvent(…) { … }` block each started from that given: they were independent scenarios. In V10 a spec is one sequence, and each `whenCommand` runs on the aggregate the previous one left. A 9.x spec rewritten call for call compiles, then runs its later scenarios on the wrong state. Rewrite each group of siblings into `fork(…) { whenCommand(…) { … } }` branches after the given, one per sibling ([Fork scenarios](../guide/testing#fork-scenarios-that-share-a-beginning)).
:::

### Aggregate specs {#aggregate-specs}

| 9.x | V10 |
| --- | --- |
| `class XSpec : AggregateSpec<A, S>({ on { … } })` (`@TestFactory`) | `@Test fun x() = aggregateSpec(model) { … }` (single test) or `@TestFactory fun x() = aggregateSpecTests(model) { … }` (one test per step and fork) |
| `aggregateVerifier<A, S>()` chained stages (Kotlin or Java) | `aggregateSpec`: `.whenCommand(c).expect…().verify()` → `whenCommand(c) { expect… }`; `.then()` / `.then(false)` → next `whenCommand`; `.fork { … }` → `fork(name) { … }` inside checks. Kotlin only |
| `inject { register(service) }` | Pass dependencies to the generated model factory (`orderModel(name, inventory)`); parameters are named after service types (`inventoryService` for `InventoryService`), disambiguated by `@DependencyName` ([Test Domain Code](../guide/testing#arrange-and-act)). Override per branch via `fork(name, model = …)` |
| `inject { register(clock) }` | `aggregateSpec(model, start = instant)` with `advanceTime(duration)` driving `DecideScope.now` |
| `name("…")` | `@Test` function name, or step/fork names in `aggregateSpecTests` |
| `givenOwnerId(…)`, `givenSpaceId(…)` | `scope = Scope(owner, space)` on `given` / `givenState`; `target = TargetScope.of(scope = Scope(owner, space))` on `whenCommand` |
| `givenEvent(event) { … }`, `givenEvent(arrayOf(…)) { … }` | Standalone `given(vararg events)`; `givenState(state, version)` stays; `givenState(stateAggregate)` → `givenState(state, version, scope)` |
| `whenCommand(command, header, ownerId, spaceId)` | `whenCommand(command, target, requestId, expectedVersion, headers, operator, caller) { … }` |
| Sibling `whenCommand` calls on one given | `fork(…)` branches (see warning above) |
| `ref("name")`, `fork("name") { … }` on verified stage | `ref("name")` and `fork(name, from = "name") { … }`, or `fork { … }` inside checks |
| `.verify()`, `.verify(false)` | Automatic at block end (fails fast on first assertion); in `aggregateSpecTests`, each step fails independently |
| Verified stage `stateRoot`, `stateAggregate`, `verifiedResult` | `expectState { … }`, `expectVersion`, `expectScope`, `expectDeleted`, plus `error` and `results` inside checks |
| `TestValidator` | Removed: validation runs in admission's `CommandValidator`; test at HTTP layer or with a Bean Validation provider in domain tests ([Command constraints](../guide/testing#command-constraints)) |
| `TestGlobalIdGeneratorFactory` | Not needed: `DecideScope.ids` emits deterministic sequential ids in specs |

### Aggregate expectations {#aggregate-expectations}

| 9.x | V10 |
| --- | --- |
| `expectNoError()` | `expectNoError()` |
| `expect { … }` over `ExpectedResult` | Expectations below, plus `error` and `results` |
| `expectError()`, `expectError { … }`, `expectErrorType(X::class)` | `expectError<X> { … }` for thrown exceptions; `expectRejected(code)` for returned/thrown rejections |
| `expectEventType(A::class, B::class)` | `expectEventTypes(A::class, B::class)` |
| `expectEventCount(n)` | `expectEventCount(n)` |
| `expectEvent<E> { … }`, `expectEventBody<E> { … }` (first match) | `expectEvent<E> { … }` (requires **exact** single event of type `E`); `expectEvents(…)` for multiple |
| `expectEventStream { … }`, `expectEventIterator { … }` | `expectEvents(…)` / `expectEventTypes(…)` for the stream; `expectEventEnvelope<E> { … }` for envelope metadata |
| Event `aggregateId`, `version`, `commandId`, `requestId`, `header` | `expectEventEnvelope<E> { ref.id; version; commandId; requestId; headers }` |
| Event operator and create time | `expectEventEnvelope<E> { operator; commitTime }` (for single-event commits) |
| `expectState { … }`, `expectState(Consumer)` | `expectState { … }` or `expectState(expected)` |
| `Consumer` and `Class` overloads | Removed (Kotlin-only DSL; avoids lambda overload ambiguity) |
| `expectStateAggregate { aggregateId }` | Spec's `id` |
| `expectStateAggregate { version }` | `expectVersion(n)` |
| `expectStateAggregate { deleted }` | `expectDeleted()` |
| `expectStateAggregate { ownerId; spaceId }`, tags | `expectScope(scope)`, `expectAccess(attributes)` |

Note: `expectEvent` and saga `expectCommand` now require **exactly one** match (9.x picked the first); commands committing no events use `expectUnchanged()`.

### Saga specs {#saga-specs}

| 9.x | V10 |
| --- | --- |
| `class XSpec : SagaSpec<T>({ on { … } })`, `sagaVerifier<T>()` | `sagaSpec(<saga>Handlers(…)) { … }` or `sagaSpecTests` |
| `inject { … }` | Constructor arguments to generated handlers factory; `givenQueries(queries)` for reads |
| Command gateway and message factory | Removed: `answerCalls { … }` stubs synchronous calls |
| `functionFilter { … }`, `functionName("onX")` | `whenEvent(event, handler = "onX")` |
| `whenEvent(event)`, `whenEvent(event, state, ownerId, spaceId)` | Own context: `givenAggregate(model, id, history…)` then `whenEvent(events, by = …)`; external state: `whenEvent(stateEvent(ref, state, events…, scope = …))`; peer event: `publishedEvent(name, body)` |
| `expectCommandType(X::class)` | `expectCommandTypes(X::class)` |
| `expectCommandCount(n)` | `expectCommandCount(n)` |
| `expectCommandBody<C> { … }` (first match) | `expectCommand<C> { … }` or `expectCommand(body, to = ref)` (exact single match); `expectCommands(…)` for multiple |
| `expectCommand<C> { … }` (message envelope) | `expectCommandEnvelope<C> { … }` (`ref`, ids, scope, request facts, operator, `body`) |
| `expectCommandStream`, `expectCommandIterator` | `commands`, `expectCommands(…)`, `expectCommandTypes(…)` |
| `expectNoCommand()`, `expectNoError()`, `expectError…` | Same names; `expectError<X>()` as on aggregate specs |
| `expect { … }`, `.verify()` | Expectations above plus `commands`, `calls`, `handled`, `error`; check blocks are optional |

New in V10 (no 9.x counterpart):

- `whenRejected`, `whenCommitted`, `answerCalls`, and `expectCalls` for saga receipts and synchronous calls;
- `whenRedelivered` and `whenDeliveredLate` to test redelivery and out-of-order resilience;
- `expectRetried`, `expectParked`, `expectDeterministic` (sagas), and `expectHandledBy`;
- Forks and test trees for processors;
- In-memory snapshot queries (`givenQueries` / `wow-test-query`'s `givenSnapshots`), schedule assertions, plus `projectionSpec`, `reactorSpec`, and `scheduleSpec` (each with its `*Tests` twin).

See [Test Domain Code](../guide/testing) for examples.

## What the Skill cannot do

The Skill reports every unsupported 9.x construct it encounters along with the decision taken—it never fakes or emulates removed behavior:

- **Custom routes, HTTP methods, and path/header variables:** clients and gateway rules must move to Manifest routes.
- **Removed annotations and Swagger metadata:** `bindingErrors`, `@VoidCommand`, `@Order`, and Swagger annotations have no V10 form, except `@Schema`'s `title` and `description` which V10 reads as summary/description ([Document its fields](../guide/aggregates#document-its-fields)).
- **9.x Redis event store:** `migrate-data` reads MongoDB only.
- **Java domain models and `AggregateVerifier` tests:** unsupported—rewrite in Kotlin.
- **Host Jackson customization & classpath modules:** `WowJson` uses its own mapper, ignoring `spring.jackson.*`, customizer/mapper beans, classpath Jackson modules, and fields without public getters. For case-insensitive enum parsing, annotate the specific property with `@field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_VALUES])` (putting it on the enum class has no effect).
- **Strict JSON types on commands:** Coercions 9.x allowed (`"7"` for a number, `1` for `String`, `1.5` for integer) now fail with `wow.command.malformed` naming the property ([JSON Values](../reference/json-values)).
- **Unknown properties on commands:** 9.x silently ignored extra or misspelled fields; V10 rejects them with `wow.command.malformed` (`unknown-property`). Send only Manifest-declared members (computed command properties are recognized). Upgrade service nodes before clients start sending newly added fields. (Events, snapshots, and cluster messages still ignore unknown properties for backward compatibility.)
- **State-event resend / per-version re-dispatch:** not in 10.0 (planned for 10.x); retry parked entries instead.
- **Runtime-registered `MessageFunction`:** rewrite as an annotated processor.

Next: [Configuration Keys](./configuration), [HTTP and TypeScript Clients](./http-and-clients), then [Migrate the Data](./data) and [Cut Over](./cutover).
