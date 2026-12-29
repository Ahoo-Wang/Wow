# Wow 9.x to V10 Domain Source Migration

Use this reference when rewriting a downstream Wow 9.x domain module for V10, or porting a 9.x platform module under `platform/`. `main` holds no 9.x source: read 9.x modules (the example, `view-store/`, `compensation/`, `dataset-registry/`) on `v9` or `v10-9x-baseline`. Compare V10 style against `examples/eshop` and `platform/view-store` on `main`.

Pin the target V10 version (or a `main` commit baseline) and verify every annotation, signature, route, key, and artifact against it (`mavenCentral()` in `pluginManagement.repositories` serves `wow-bom`, `wow-kernel`, `wow-gradle-plugin`, and plugin markers `me.ahoo.wow`, `me.ahoo.wow.api`, `me.ahoo.wow.service`). Record unverified items as `MISSING EVIDENCE`.

| Topic | Companion Reference |
|---|---|
| Command bodies, decide functions, rejections, events, upgrades, retired events, state classes | [v9-to-v10-commands-and-events.md](v9-to-v10-commands-and-events.md) |
| Sagas, projections, reactors, schedules, `PrepareKey`, routing, tenancy, ownership, tags/ABAC, compensation | [v9-to-v10-processes-and-access.md](v9-to-v10-processes-and-access.md) |
| Starter routes, host config & CoSec 8, CosId 5, request headers, `wow-cocache`, JSON, datasets, custom functions, tests | [v9-to-v10-host-and-tests.md](v9-to-v10-host-and-tests.md) |
| Kotlin `CommandClient` / REST clients, peer contexts, 9.x `wow-apiclient` → `wow-client`, queries | [v9-to-v10-clients-and-queries.md](v9-to-v10-clients-and-queries.md) |
| TypeScript callers, HTTP routes/headers, `wow-generator` from Manifest, React hooks | [http-and-clients.md](http-and-clients.md) |
| `wow-migrate-data` execution, checkpoints, `compare`, `snapshot`, access walk | [data.md](data.md) |
| Cut-over window, standby, external producers, rollback (`export`) | [cutover-evidence.md](cutover-evidence.md) |

## Preconditions and gates

- Upgrade to the last 9.x minor first (https://wow.ahoo.me/9.x/guide/migration); V10 migrates from that minor only (the migration layer lives through 10.x and leaves in 11.0).
- V10 needs JDK 21, **Gradle 9+**, **Kotlin JVM 2.3+** with KSP, and Jackson 3 (`tools.jackson`) in domain code that touches JSON. Maven builds and Java domains are not supported: move to Gradle and rewrite Java domains in Kotlin ([Java domains](#java-domains)), or stay on 9.x.
- Source migration is a semantic rewrite; stored history moves via `wow-migrate-data` (`data.md`). Never hand-edit stored events. Accept source when it compiles under the V10 compiler with green domain tests; accept data only after `compare` signs off every difference class (`cutover-evidence.md`).
- **Map format 1 (`migration-map.json`, `MigrationMap.kt`):** strict JSON (`format: 1`, unknown keys refused). Start with `migrate-data draft-map --config <file>` once the V10 Manifest builds (never overwrites without `--force`; `--dry-run` prints): it maps `snake_case`/`kebab-case` names, lifecycle events, stripped `service` context suffix, and renamed aggregates, listing the rest in `exceptions` (`UNMATCHED`, `AMBIGUOUS`, `UNSOURCED`, `RENAMED`, `REVIEW`); resolve and delete `exceptions` before `check` (confirm the pinned target lists `draft-map`, else write by hand).
  - `aggregates[]`: `from` (`<9.x context.aggregate>`) → `to` (`<V10 context.aggregate>`), `commands[]` (`from`/`to`, every `upstream_name` 9.x code can still produce), `events[]` (`from`, `fromRevision`, `to`, `toRevision` = revision of the 9.x shape in V10, `upgrade` recorded only; unqualified V10 names stay in the target aggregate).
  - `retire: true` maps a deleted 9.x event (`DroppedEvent`) to a name in `@AggregateRoot(retiredEvents)` (skipped on load, version kept). `drop: true` omits it (`check` refuses empty streams, so prefer `retire`).
  - `lifecycle`: a 9.x domain event implementing a lifecycle interface maps to its domain event with `"lifecycle": {"to": "wow.lifecycle.<AggregateDeleted|AggregateRestored|OwnerTransferred|SpaceTransferred>", "fields": {"<9.x>": "<ownerId|spaceId>"}}` (9.x `AggregateRecovered` → `AggregateRestored`; import writes it right after). Mapping straight to `OwnerTransferred`/`SpaceTransferred` requires naming `ownerId`/`spaceId` in `fields` (even `"ownerId": "ownerId"`).
  - `state`: `fields` (`{"<9.x>": "<V10>"}`) and `ignore` (dotted paths present on one side by design) for `compare`.
  - `reservations[]`: every 9.x `PrepareKey` mapped to `namespace`, `tenancy` (`"TENANT"` | `"SYSTEM"`), and optional `ownerId` (dotted path in 9.x value).
  - `tags[]` and `"tags": true`: map every 9.x tag key to a Manifest access attribute (`to`, `source`: `APPLIED` default, `DERIVED`, or `BOTH`; omitted keys need `reason`). Map 9.x `default_resource_tags_applied` with `"tags": true` to the domain event (every applied key written, absent as `null`/`[]`) and `default_apply_resource_tags` to its command; `compare` checks `$access.<attribute>` (details in `data.md` and [Tags and access policies](v9-to-v10-processes-and-access.md#tags-and-access-policies)).
  - `defaultCommand`: fallback V10 command for a 9.x stream missing one; `missingOwner: "aggregate-id"`: fills blank 9.x `ownerId` on `idSource = OWNER` aggregates (stamps `wow.migrate.owner: aggregate-id`).
  - `headers`: 9.x stream headers kept as V10 request facts (all others dropped; 9.x framework headers refused). Keep `"app_id": "app_id"` (`RequestFacts.APP_ID`) if history reads it; 9.x `device_id` becomes `CoSec-Device-Id`, recorded only when listed in `wow.http.request-facts`.
  - `subscriptions[]`: 9.x processors with unresolved executions (`from`, `to` defaulting to 9.x processor name, `functions` map; dotted values are full subscription names). Requires `compensation: {database, service}` matching `wow.service`; check warns when aggregate is excluded or subscription does not read that aggregate's own log.
  - `excluded[]` (top level, manual only): `aggregate`, optional `stream` or `prepareKey`, and `reason`.
- `wow-migrate-data` reads a 9.x **MongoDB** event store and its `prepare_<name>` collections only; a 9.x **Redis** store (`wow-redis`) cannot be imported yet (`MISSING EVIDENCE`). Full import/checkpoint/index rules: `data.md`. Rollback (`export --dry-run` / `export`), point-of-no-return types (`toRevision`, merged aggregates, `Decimal128`, `ScheduleSet`/`ScheduleCancelled`, unmapped delete/restore), and key-text deletion: `cutover-evidence.md`.
- When a rewrite is uncertain, ask the user or leave `TODO(wow-migrate)` in code that does not compile. Never guess a semantic rewrite into code that compiles.

## Build and dependencies

| 9.x | V10 |
|---|---|
| `wow-spring-boot-starter` with capability variants (`mongo-support`, `kafka-support`, ...) | `wow-spring-boot` (wiring only) plus one module per technology the host uses: `wow-postgres`, `wow-mongo`, `wow-elasticsearch`, `wow-kafka`, `wow-http`, `wow-cosec` |
| `spring-boot-starter-webflux`, `-webclient` and `-jackson`, which the 9.x starter brought | `wow-spring-boot` brings `spring-boot-starter` and `spring-boot-webflux` only. Declare the starter of each Boot API the application's own code uses (`WebClient.Builder`, a `JsonMapper` bean), and `spring-boot-elasticsearch` for Boot's client beside `wow-elasticsearch` |
| `wow-core`, `wow-spring`, `wow-webflux`, `wow-rest-contract`, `wow-mock`, `wow-metadata`, `wow-schema` | Replaced: `wow-kernel` and `wow-runtime` (core), `wow-http` (routes, problem+json, SSE), `wow-manifest` (contract) |
| `wow-redis`, `wow-bi` | Removed (no Redis backend; ClickHouse sink replaces BI sync). The sink creates single-node tables, with no command table: a 9.x cluster (`ON CLUSTER`, replicated and distributed tables) is rebuilt by hand from the published columns, and a command history from the commits (site: Operate › ClickHouse, *Run it on a cluster* and *Commands are not written*) |
| `wow-apiclient` | Removed; see [Clients of other services](v9-to-v10-clients-and-queries.md#clients-of-other-services) |
| `wow-cocache` | `wow-cocache` of the V10 version in a new shape: the owner writes, readers inject `StateViewCache<V>`; see [State caches](v9-to-v10-host-and-tests.md#state-caches-9x-wow-cocache) |
| `wow-compensation-*` (the 9.x compensation service) | Retired: each node's failure ledger and its operator routes, see [Compensation and failed executions](v9-to-v10-processes-and-access.md#compensation-and-failed-executions) |
| `wow-opentelemetry` (the per-component instrumenters, the `wow.operation` meters) | `wow-observability`, settings under `wow.observability.*`: every metric and span is renamed, with no alias, so rebuild dashboards and alerts from the docs page Migrate › Metrics and Spans (`/migrate/metrics`) |
| `wow-query` (protocol, DSL and engine) | `wow-query-api` (query types, the Kotlin DSL `me.ahoo.wow.api.query.dsl`, the field annotations) for domain and client code; `wow-query` (the engine), which `wow-http` brings to a server, read from application code through `QueryApi` / `NodeQueryApi` (`me.ahoo.wow.api.read`); see [Queries](v9-to-v10-clients-and-queries.md#queries) |
| `wow-bom` 9.x | `wow-bom` of the V10 version, which constrains the V10 modules only |
| `wow-models` (`EnumText`, `StatusCapable`, the `*Capable` interfaces, the `Tree` aggregate) | `wow-models` of the V10 version (the project `:models`, `extensions/models`): the same packages (`me.ahoo.wow.models.common`, `me.ahoo.wow.models.tree`), so imports stay; a `Tree` subclass binds through the compiler (annotate its concrete create command `@AllowCreate`, and add `@get:NotBlank` or implement `NotBlankNameCapable` if blank names should fail at 400 admission rather than 422 `tree.name-blank` in decide) |
| `ksp("me.ahoo.wow:wow-compiler")` by hand | Gradle plugins by role, of one version, each adding `platform("me.ahoo.wow:wow-bom:<its version>")`: `id("me.ahoo.wow")` on the domain module (KSP with `wow-compiler`, `wow-kernel`, `generateWowManifestFragment`), `id("me.ahoo.wow.api")` on the api module, which declares `wowContract(project(":<x>-domain"))`, and `id("me.ahoo.wow.service")` on the server (`mergeWowManifest`, `checkWowManifest`, the `integrationTest` suite); a single-module service applies `me.ahoo.wow.service` alone |
| `wow-test` (`AggregateSpec<A, S>`) | The functional `aggregateSpec` and `sagaSpec` DSL (`me.ahoo.wow.test`), still the artifact `wow-test` (the project `:test-dsl` in the Wow repository): `testImplementation("me.ahoo.wow:wow-test:<version>")` |
| In-memory stores and buses (`InMemoryEventStore`, `InMemorySnapshotStore`, ..., `wow-mock`) | No public in-memory store class: domain tests use `wow-test` (`aggregateSpec`, `sagaSpec` run on in-memory stores), a host uses `wow.backend: memory`, and a test server (`wowServer`) keeps its topics in memory with no configuration, or takes the `InMemoryTopics` (`me.ahoo.wow.kernel.memory`) a test gives it (`topics = …`). The kernel's other `InMemory*` stores are `@InternalWowApi` |
| Domain handlers returning `Mono`/`Flux` | `suspend`, or keep Reactor through `wow-reactor` (compile error without it) |

Artifact ids keep the `wow-` prefix (`me.ahoo.wow:wow-kernel`); V10 Gradle project names in the Wow repository do not. No module may depend on both a 9.x and a V10 module.

KSP reads a Kotlin source set's whole directories and ignores its `include` and `exclude` filters. A staged migration that compiles part of a domain module (some aggregates rewritten, the rest not yet) cannot hide the rest with `exclude`: sync the files it compiles into a directory of their own (a Gradle `Sync` task) and point the source set at it, or move the rest out of the source directories.

Before, the 9.x example domain:

```kotlin
plugins {
    alias(libs.plugins.ksp)
}
dependencies {
    api(project(":example-api"))
    api(project(":wow-spring"))
    ksp(project(":wow-compiler"))
    testImplementation(project(":wow-test"))
}
```

After, a downstream V10 domain module:

```kotlin
plugins {
    kotlin("jvm")
    // Brings wow-kernel and the BOM of its version.
    id("me.ahoo.wow") version "<pinned V10 version>"
}
dependencies {
    api(project(":ordering-api"))
}
```

and its api module, which declares the domain module whose contract it carries:

```kotlin
plugins {
    kotlin("jvm")
    // Brings wow-api and the BOM of its version.
    id("me.ahoo.wow.api") version "<pinned V10 version>"
}
dependencies {
    wowContract(project(":ordering-domain"))
}
```

The eShop's modules apply the plugins as a downstream build does: `me.ahoo.wow` on each domain module, `me.ahoo.wow.api` on its api module, `me.ahoo.wow.service` on its server. The plugin passes the KSP options itself (`wow.model=generate`, `wow.manifest.module=<module name>`, the project path's segments as directories placed under the module's bounded context as `META-INF/wow/manifest/<context>/<module>.json`); `wow { context = "…" }` sets `wow.context`, needed only when the module has no single `@BoundedContext`.

- **Contract package (`wow { contractPackage = "…" }`), service name (`wow { service = "…" }`), and single api module:** Each domain module whose api module carries its contract must declare `wow { contractPackage = "…" }`, the package of the generated `<Context>Contract` so it never moves as aggregates are added. Set `wow { service = "<v10-service>" }` (matching `wow.service` / `spring.application.name`) and choose any custom `wow.log.store` / `wow.aggregates.[<type>].log.store` before V10 starts or imports data: renaming a service after V10 writes subscription checkpoints refuses startup (`RenamedServiceException`), and moving an aggregate's log store after its first commit refuses startup (`MovedLogs`). All command and event classes of a context must live in that one api module paired with its domain module via `wowContract(...)`; a 9.x project that split some commands or events into a second api module fails contract assembly and must move them into the context's api module.
- **One Manifest fragment per context:** A bounded context may be declared by one module's Manifest fragment only. A 9.x project that kept sagas or processors in the server module declares the context twice (domain and server) and `mergeWowManifest` fails; move those sagas/processors into the domain module.

## Annotation mapping

V10 annotations keep the package `me.ahoo.wow.api.annotation`, so kept names need no import change, but they lose every 9.x-only attribute. The V10 compiler reports any other annotation of that package as a compile error naming its replacement.

| 9.x | V10 | Rewrite |
|---|---|---|
| `@BoundedContext(name, alias, description, scopes, packageScopes, aggregates)` | `@BoundedContext(name, description)` | The aggregate list comes from `@AggregateRoot`; a fixed tenant moves to host configuration. The context name is part of every command, event and route name, so decide it explicitly (the port chose the 9.x alias `example` over `example-service`; the eShop names its contexts `eshop-<context>`) and record it in the map. |
| `@AggregateRoot(commands = [...])` | `@AggregateRoot(lifecycle = [...], published, publishState, topic, revealsDisplay, ownership, idSource, snapshot, stateRevision, retiredEvents, accessRevision)` | A 9.x mounted command becomes a class annotated `@MountedCommand(aggregate = "<aggregate>", transformsTo = [...])`: served under the aggregate's routes, decided by no aggregate, and turned into a command an aggregate decides by exactly one `CommandTransformer` of the service (the service does not start with none or two). The `@MountedCommand` class lives in the domain module of its aggregate, since the compiler finds mounted commands only among the classes of the module it compiles: one that 9.x kept in the api module, beside the other commands, moves to the domain module. The transformer refuses with `reject(code, message)`, a code declared with `@ErrorCode` on the aggregate the command is mounted under, which the caller gets as a domain rejection; anything else it throws is answered 500. One that sends a command of its own, as a 9.x rewriter that created a record first did, takes `CommandClient`. `retiredEvents` lists deleted events (see [Retired events](v9-to-v10-commands-and-events.md#retired-events-9x-droppedevent)). `lifecycle` lists the system commands kept (all four by default, except `wow.lifecycle.TransferOwner` is omitted by default—and refused if listed explicitly—on aggregates whose owner is fixed: `ownership = Ownership.TENANT` or `idSource = AggregateIdSource.OWNER`). `published = false` keeps the aggregate's state events out of the context's published streams, `publishState = false` publishes them without the state, and `topic` overrides `wow.<context>.<aggregate>.state` (a Kafka topic name, at most 249 characters). |
| `@OnCommand(returns = [...])` | `@OnCommand(produces = [...], schedules = [...])` | `produces` is needed only when the function returns `Decision`; a concrete or sealed return type is inferred. `schedules` declares commands scheduled via `DecideScope.schedule` (stored scheduled commands have no `@Revision`, so their stored fields follow event-read compatibility rules forever). |
| `@OnSourcing`, `@CreateAggregate`, `@AllowCreate`, `@AfterCommand(include, exclude)`, `@Description`, `@Summary`, `@WowSpi` | Same | Unchanged. |
| `@Blocking` | Same | Keep it on a function that blocks its thread (JDBC, a blocking client): a command function (`@OnCommand`), an after hook, a subscription handler (`@OnEvent`, `@OnRejected`, `@OnCommitted`) or a job. Its call then runs on a virtual thread; an unmarked synchronous function runs inline as pure computation, so a blocking one left unmarked stalls the worker. It is a compile error on `@OnSourcing` and `@Upgrade` functions and on `@Access` members, and a warning on a function returning a Reactor publisher. |
| `DroppedEvent` (an `EventUpgrader` returning `toDroppedEventRecord()`) | `@AggregateRoot(retiredEvents = ["<stored name>"])` | See [Retired events](v9-to-v10-commands-and-events.md#retired-events-9x-droppedevent). |
| `@Name` on a class | Same | Names an aggregate, processor, command or event. |
| `@Name` on a parameter | `@DependencyName` on the parameter (`@Name` takes classes and functions only) | The binding index resolves the service by type and qualifier. |
| `@Event(revision = "0.0.1")` | `@Revision(n)` | Integer revision; a migrated 9.x shape is revision 1. |
| `EventUpgrader` (SPI class) | `@Upgrade(event = X::class, from = n)` on a function | See [Events](v9-to-v10-commands-and-events.md#events). |
| none | `@Alias("OldName")` | Former names of a command or event, for later renames. |
| none | `@ErrorCode(description, status = 422)` | On a `const val` rejection code. A code without a dot is a local name: declare it in an `object` nested in the `@AggregateRoot` class (`object Rejections { const val WRONG_STATUS = "wrong-status" }`); the compiler, the kernel and the Manifest name it `context.aggregate.wrong-status`, and peers read it from the api's generated `<Context>Contract.<Aggregate>.Errors`. A code with a dot is full (`context.code` for one the context shares). |
| `@StatelessSaga` | `@Saga` | See [Sagas, projections, reactors](v9-to-v10-processes-and-access.md#sagas-projections-reactors). |
| `@ProjectionProcessor` | `@Projection` | Same. |
| `@EventProcessor` | `@Reactor` | Same. |
| `@OnEvent(vararg aggregates)`, `@OnStateEvent`, `@OnMessage` | `@OnEvent` | One handler kind, taking a `StateEvent`. Another context's events are taken by type (`StateTypedEvent<<State>View, E>`: the api's event class and the state view its api generates), the aggregate found from its contract; `aggregates = [<Context>Contract.<Aggregate>.QUALIFIED_NAME]` names it for a handler of the whole stream; a saga's handler declares what it sends with `@Sends(derives = [Command::class], schedules = [...], calls = [...])`: command classes of its context or a peer's api, or a sealed type for its subclasses; a returned `CommandRequest<S>` of a sealed `S` derives them without `derives`, a handler returning untyped requests (`CommandRequest<*>`) must declare them, and the service's build fails on a class neither the service nor a peer contract decides. A handler that sends nothing returns `Unit`. |
| none | `@OnRejected` | A saga's handler for the rejection of a command it derived or called (`CommandReceipt.Rejected<C>`, or `CommandReceipt.Rejected<*>` for any), returning the commands that compensate, or `Unit` to accept the rejection whatever its code (`rejected.accept(code, …)` accepts only the codes it names, parking on any other; a catch-all is 9.x's going on after a failed derived command only for a saga whose functions do not depend on each other, since it accepts too the rejection of a step that reached its target before the step it depends on, and that step is lost, logged at INFO: see [Sagas, projections, reactors](v9-to-v10-processes-and-access.md#sagas-projections-reactors)) (an `@OnCommitted` handler likewise, with `CommandReceipt.Committed<C>`; a handler of both carries both annotations and takes `CommandReceipt<C>`). Without one, a rejected derived or called command parks the aggregate at once; 9.x had no such outcome. **A compensation is not compensated:** a command derived by an `@OnRejected` or `@OnCommitted` handler that is itself rejected is never handed to an `@OnRejected` handler—every command the handler derived still executes, and their rejections park the aggregate once. A multi-step handover that needs compensation for step B must derive B from an `@OnEvent` handler (on an event committed by step A). |
| `@Retry(maxRetries, minBackoff, executionTimeout)` | `@Retry(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)` and `wow.subscriptions.[<context>.<name>].parked.*` | V10's `@Retry`, on a processor or its `@OnEvent` handler, is the in-process budget before the aggregate parks; an attempt runs at most 5 minutes unless its `timeout` says otherwise (`0` for none), so a 9.x handler or job that ran longer sets its own. The 9.x settings are the parked entry's long-horizon retries: `wow.subscriptions.[<context>.<processor.function>].parked.max-retries`, `initial-backoff` (9.x `minBackoff`) and `claim-ttl` (9.x `executionTimeout`: how long a retry's claim on the entry holds before another retry may start). |
| `@Retry(recoverable, unrecoverable)`, `RecoverableExceptionProvider`, `RecoverableException`, `RecoverableType` | `@Retry(recoverable, unrecoverable, systemic)` and `FailureClassifier` (`me.ahoo.wow.spi.subscription`) | Same attributes (plus `systemic`); the nearer listed class decides. A `RecoverableExceptionProvider` becomes a `FailureClassifier` bean returning a `FailureClass`: 9.x `UNRECOVERABLE` → `UNRECOVERABLE` (parks at once, no automatic retries), `RECOVERABLE` and `UNKNOWN` → `RECOVERABLE` (retried within the budget, then parked). A store, broker or connection that is down is `SYSTEMIC` (V10 only): the subscription pauses the partition and retries until it is back, parking nothing (`wow.subscription.systemic.*`). `@Retry(enabled = false)` has no V10 form. |
| `@OnError` | Removed | A 9.x `@OnError` that turned the framework's `DuplicateAggregateIdException` into a domain message has no V10 form: a creation of an existing aggregate (`@CreateAggregate`) is answered `wow.aggregate.exists` (409) before decide runs, so clients that matched the 9.x message match the code. Otherwise: return a rejection, with the events to record when the refusal should be kept (`reject(code, message, events = listOf(...))`); compensate in a `@Saga`'s `@OnRejected` handler. |
| `@PreparableKey` | Removed | `DecideScope.reserve(namespace, key, tenancy)`; decide the tenancy of every key. See [Reserved keys](v9-to-v10-processes-and-access.md#reserved-keys-9x-preparekey). |
| `@AggregateId` on a command property | Kept: same name, package and meaning | The body names the aggregate; the command's route has no `{id}`. A field 9.x bound from the path is deleted instead. See [Command bodies](v9-to-v10-commands-and-events.md#command-bodies-hold-business-data). |
| `@TenantId`, `@OwnerId`, `@AggregateVersion` on command fields | Removed (compile error) | See [Command bodies](v9-to-v10-commands-and-events.md#command-bodies-hold-business-data). |
| `@StaticTenantId`, `@StaticAggregateId` | Removed | Fixed tenant is host configuration. |
| `@AggregateName` | `@Name` on the aggregate root | |
| `@AggregateRoute`, `@CommandRoute` (`PathVariable`, `HeaderVariable`) | Removed | Routes come from the Manifest. |
| `@CommandRoute(enabled = false)` | `@InternalCommand` (`me.ahoo.wow.api.annotation`) on the command class, when only the platform sent it; otherwise nothing: the command stays public | A command 9.x generated no route of. Find who sent it first. When only the platform did (the service's sagas, timers and in-process `CommandClient`, and other services on the internal port), mark it internal: the public port serves no route of it (a request is the `404` of an unknown path); the Manifest lists it `"internal": true`, and the OpenAPI document and generated TypeScript clients leave it out. Note that `wow.callers.<service>.commands` narrows **only a service it names domain commands for**—any other service on the internal port, one listed with system commands (`wow.*`) alone included, may send any domain command, `@InternalCommand` ones included, so the network around the internal port is the security boundary. When a hand-written user route of the 9.x service sent it, it is a user's command and stays public on its generated route, a `CommandTransformer` or `Wow-Scope` doing what that route did (the 9.x view store's `SetViewPreferences`, `SetDatasetWording`, `ClearDatasetWording`, `ClaimView`). See [Routing](v9-to-v10-processes-and-access.md#routing). |
| `@AggregateOwner(OwnerPolicy.*)`, `@Spaced` | Removed; `@AggregateRoot(ownership = Ownership.OWNER \| TENANT)` | Owner and space come from the principal. `OwnerPolicy.ALWAYS` (and no policy) is `Ownership.OWNER`, the default: an owner-level caller reads and writes only its own. `OwnerPolicy.AGGREGATE_ID`, an aggregate whose id is its owner's id (a user's cart), is `@AggregateRoot(idSource = AggregateIdSource.OWNER)` (`me.ahoo.wow.api.aggregate.AggregateIdSource`) with the default `Ownership.OWNER`. A resource 9.x kept under one reserved owner for the whole tenant (such as `(shared)`) is `Ownership.TENANT`: no owner recorded, every caller of the tenant reads it, writes guarded by the host's `CommandAuthorizer`. See [Ownership and owner moves](v9-to-v10-processes-and-access.md#ownership-and-owner-moves). |
| `@VoidCommand`, `@Order`, `@EntityObject`, `@ValueObject`, `@Generated` | Removed | No counterpart; drop them. |
| `@QueryReference`, `@QueryAlias`, `@Sensitive` (with `Mask`), `@QueryTemporal`, `@QueryDuration`, `@QueryDecimal`, `@QueryMoney` | Same names and package, `me.ahoo.wow.api.query.annotation`, in `wow-query-api` | Keep them; `wow-query-api` comes with `wow-kernel` and with `wow-api`, so declare it only in a module that has neither. Note that `@QueryReference` renamed 9.x `(aggregateName, contextName)` → `(aggregate, context = "")`. The Gradle plugin writes them into the state's schema as `x-wow-*` keywords, which the query admission, masking and descriptors read. They target fields and getters; their KDoc writes `@field:QueryAlias(...)` on Kotlin properties. |
| `@Mask`, `@KeepMask(prefix, suffix)`, an annotation of your own marked `@Masking` (`me.ahoo.wow.api.query.mask`, deprecated in 9.x and still read) | `@Sensitive(SensitivityLevel.DISPLAY)`, `@Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = prefix, keepSuffix = suffix))`, `mask = Mask(strategy = <your MaskStrategy>::class)` | Replace every one and never just delete it: without it the field is served unmasked. A library whose classes carry one is rebuilt too, since the JVM drops an annotation whose class is missing without a word. A custom mask strategy's interface also changed from 9.x's `compile(annotation): CompiledMask` to `MaskStrategy.mask(SensitiveValue): String`. V10 refuses a filter or sort on a `DISPLAY` field, which 9.x allowed by default; `wow.query.sensitivity.display-comparable: true` allows it again and lets a caller close in on the raw value, so ask before setting it. |
| none | `@QueryIndex(name, on, with)` | New in V10: declares a query index on a state property, or on the state class with `on`; the backend creates it as the `ddl` of its store (`wow.ddl`: `auto`, `validate`, `none`) says. Add one where a 9.x deployment had a hand-made index on the snapshot collection, and report it. |
| `@Tag`, `@Schema` (swagger) | `@Summary`, `@Description` (`me.ahoo.wow.api.annotation`) | `@Tag` and `@Schema(name)` are not read; V10 does read constant `@Schema(title, description)` as fallback for `@Summary` / `@Description`, so replace Swagger annotations with `@Summary` / `@Description` to drop the Swagger dependency from domain modules. Schemas themselves come from Jackson introspection at build time. |

## Java domains

Kotlin is the language of Wow 10; a domain written in Java is not supported. Rewrite it in Kotlin as part of the migration, by the tables above: its commands, events, state, processors, and its tests on `AggregateVerifier`. Say so in the plan before any source rewrite. Java code outside the domain that sends commands or queries is rewritten too, over `CommandClient` and `QueryApi`.

A Kotlin domain may hold a library's Java type in its commands, events or state; the type needs public getters, or record components, to be serialized ([JSON](v9-to-v10-host-and-tests.md#json)).

## Known gaps

9.x constructs the example port could not carry over. Report each one the application uses, with the decision taken; never emulate one with a compatibility shim.

| 9.x | Status on the V10 target |
|---|---|
| `@AggregateRoute(resourceName)`, custom `@CommandRoute` actions, methods, path and header variables | No equivalent; routes are fixed. Clients and gateway rules change. |
| `@VoidCommand` | No equivalent; dropped. |
| `@AggregateOwner(OwnerPolicy.*)`, `@Spaced` | `Ownership.OWNER` or `TENANT` per aggregate, `idSource = AggregateIdSource.OWNER` for `AGGREGATE_ID`; scope from the principal plus explicit checks. |
| An event implementing `ResourceTagsApplied` | A domain event of the aggregate that sets its access attributes, mapped with `"tags": true` ([Tags and access policies](v9-to-v10-processes-and-access.md#tags-and-access-policies)). |
| An event implementing `OwnerTransferred`, `AggregateDeleted`, `AggregateRecovered` or `SpaceTransferred`; a decide function for a lifecycle command | A command of the aggregate that produces the domain event and the lifecycle event in one commit; a decide function never takes a lifecycle command, which the kernel decides ([Ownership and owner moves](v9-to-v10-processes-and-access.md#ownership-and-owner-moves)). |
| A starter's own routes (derived ids, replay, "unchanged" answers, path-scoped reserved owners) | Transformers, snapshot queries, `NoOp`, request-id deduplication and a `CallerResolver` ([Routes and handlers of a 9.x starter](v9-to-v10-host-and-tests.md#routes-and-handlers-of-a-9x-starter)). |
| `bindingErrors` of a domain exception | A rejection's `extensions` (`reject(code, message, extensions = …)`). |
| `CommandValidator.validate()` | No V10 counterpart in the domain API; Jakarta constraints on the command, checked at admission, or a decide rejection. The example's China-only address rule was dropped. |
| `@Order`, swagger `@Tag` / `@Schema(name)` | Dropped (`@Schema(title, description)` still reads as fallback; prefer `@Summary` / `@Description`). |
| `@EntityObject`, `@ValueObject`, `Identifier` | Removed. |
| `ErrorInfo` on events | Plain data. |
| Private `onSourcing`; events without one; `lateinit` state | Must be rewritten (see [State classes](v9-to-v10-commands-and-events.md#state-classes)). |
| Test DSL artifact | `wow-test` (`:test-dsl`), the V10 test DSL (`aggregateSpec`, `sagaSpec`); the eShop's domain tests use it. |
| A Maven build | Not supported: move the build to Gradle or stay on 9.x. |
| A domain written in Java, its tests (`AggregateVerifier`) included | Not supported: rewritten in Kotlin ([Java domains](#java-domains)). |
| Request-header aliases (`CoSec-Request-Id`, `CoSec-Space-Id`) | Read only on a CoSec host, as CoSec's request id and space ([Request headers](v9-to-v10-host-and-tests.md#request-headers)). |
| `wow-apiclient` | Replaced by `wow-client`: `QueryApi` over HTTP to any peer whose `*-api` is on the class path, `CommandClient` over HTTP to the peers `wow.peers` lists and to the command topic of any other ([Clients of other services](v9-to-v10-clients-and-queries.md#clients-of-other-services)). |
| Jackson modules discovered on the class path, any-visibility fields | Not applied by `WowJson` ([JSON](v9-to-v10-host-and-tests.md#json)). |
| State-event resend and per-version re-dispatch | None until 10.x (#8879); parked entries are retried instead. A backfill of one handler is an `@OnSchedule` job run on demand, since a saga or a reactor passes over imported history, or a new projection for a read model ([Sagas, projections, reactors](v9-to-v10-processes-and-access.md#sagas-projections-reactors)). |
| A `MessageFunction` registered at runtime | No counterpart; an annotated processor ([Custom message functions](v9-to-v10-host-and-tests.md#custom-message-functions)). |
| An external scheduler's job that awaits each command it sends | Stays outside Wow with the `CommandClient` ([Scheduled jobs](v9-to-v10-processes-and-access.md#scheduled-jobs-simba-scheduled)). |

Gaps the port reported that later V10 work closed, so do not report them as missing: qualifying an injected service (`@DependencyName` on the parameter), declaring `produces` for functions returning `Decision` (`@OnCommand(produces)`), declaring rejection codes in the Manifest (`@ErrorCode`), mounted commands (`@MountedCommand` with a `CommandTransformer`; the 9.x `CommandBuilderRewriter` maps to the transformer too), ids in decide (`DecideScope.ids`), `wow-models` (ported, with `Tree`), tags derived from state (`@Access` access attributes, which replaced `@Tags`), deleted events (`retiredEvents`), `@Blocking` on command functions, saga, projection and reactor bindings (generated), `PrepareKey` data (imported by `wow-migrate-data`), the query field annotations (`wow-query-api`), the query, events, dataset and trace routes, the application id as a request fact, the failure ledger with its operator routes and the import of unresolved 9.x executions, peer contracts in api jars, and forks and test trees in the test DSL. Verify each against the pinned target.

## Completion

Report, besides the general completion items: the pinned 9.x source and V10 target, every changed file, every `TODO(wow-migrate)` and question left for the user, every `migration-map.json` entry, every reserved key with its namespace and tenancy and whether the user confirmed it, every retired event, every dropped construct with its replacement or none, every route and header change clients must follow, the compile and domain-test results under the V10 compiler, and the data migration state, which this rewrite alone never proves.
