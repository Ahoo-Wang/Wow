# Wow 9.x to V10: Host Configuration, Extensions, and Tests

Companion to [v9-to-v10.md](v9-to-v10.md) (preconditions, `migration-map.json`, build, and annotation mapping). For HTTP routes, headers, and TypeScript clients see [http-and-clients.md](http-and-clients.md); for Kotlin REST clients and queries see [v9-to-v10-clients-and-queries.md](v9-to-v10-clients-and-queries.md).

## Routes and handlers of a 9.x starter

A 9.x starter's own `RouterFunction` routes become, where they can, service routes: a `@ServiceRoute` function of a bean (`suspend`, its path variables, `@RouteQuery`, a `RouteCall`, refusals as a `RouteRefusal` of the codes it lists in `errors`), which the Manifest lists, the edge mounts and the OpenAPI document and generated clients carry, as the V10 view store's `ViewStoreRoutes` does. Keep a hand-written `RouterFunction` only for what a service route cannot express. Rewrite each by what it did, and list every change for the clients (report it as a REST contract difference, never emulate the 9.x path):

| 9.x starter route | V10 |
|---|---|
| A write to an aggregate whose id the handler derived (from the owner, the application, a key) and dispatched with `CommandHandler` | When the id is in the command's own fields, `@AggregateId` on that property ([Command bodies](v9-to-v10-commands-and-events.md#command-bodies-hold-business-data)). Otherwise a `CommandTransformer` of the command that derives the id; the route without an id (`POST /{context}/{aggregate}/{command}`) is served for it. Annotate a command that does not create its aggregate `@Unaddressed`, so the Manifest, its baseline and the generated clients list that route too. Derive the id from what the caller cannot choose, and send a request that names an id to the derived one all the same. |
| A lookup of that aggregate (`GET …/preferences`) | A snapshot query (`POST /{context}/{aggregate}/snapshot/query`) filtered by what the id was derived from; nothing found means never written (version 0). |
| A route that answered "already so" without a command, so the version did not move | `Decision.NoOp` in the aggregate: the command is answered at the unchanged version. |
| A replay route that found a write by its request id (`…/requests/{requestId}`) | Not needed: a retry with the same `Wow-Request-Id` is answered as a duplicate with the version it committed (`GET …/{id}/state?version=` reads it), and a creation without an id keeps the id of its first attempt. |
| `Command-Aggregate-Version: 0` for "never written" | `If-Match: "0"`; a stale version is 412 `wow.aggregate.version-mismatch`. |
| A query policy reading request headers (an application) | The header is a claim of the caller, which the `CallerResolver` fills from it. To narrow the rows by it, an access attribute (`@Access`) on the state and an `AccessPolicy` bean whose `read` compares it with the claim, as the V10 view store does with `appId`. To refuse a caller without it, a `ReadAuthorizer` bean, as the view store's `ViewStoreApps` does. |
| A custom delete or recover command (a command implementing 9.x `DeleteAggregate` or `RecoverAggregate`, an event implementing `AggregateDeleted` or `AggregateRecovered`) | By what it adds to the built-in one. **A check of who may delete**: a `CommandAuthorizer` rule on `wow.lifecycle.DeleteAggregate`, on the same route, `DELETE /{context}/{aggregate}/{id}`. **A domain rule** (a cart with items is not deleted) **or fields of its own** (a reason): a command of the aggregate that produces its domain event and the lifecycle event in one commit, `CloseCart(reason)` deciding `Decision.events(CartClosed(reason), AggregateDeleted())` with `@OnCommand(produces = [CartClosed::class, AggregateDeleted::class])`, or a rejection; the kernel marks the aggregate deleted and drops its schedules, as `DeleteAggregate` does. Its route is the command's own (`POST /{context}/{aggregate}/{id}/close-cart`): tell the clients. Remove `DeleteAggregate` from `@AggregateRoot(lifecycle)` when only the domain command may delete; the composed event still deletes. A model written with the kernel's DSL instead may keep the built-in route with a `decide<DeleteAggregate>` of its own, which decides `AggregateDeleted` beside its own events, `NoOp` or a rejection; an annotated model's decide function never takes a lifecycle command, which the compiler refuses. **A domain event beside the unchanged built-in delete**: `@AfterCommand(include = [DeleteAggregate::class])`. A recover command is decided on a deleted aggregate only with `@OnCommand(onDeleted = true)` and produces `AggregateRestored` (9.x `AggregateRecovered`) beside its own events; without the mark a deleted aggregate refuses it (`wow.aggregate.deleted`). The data: map the 9.x event to the domain event with a `lifecycle` entry in `migration-map.json` ([Preconditions and gates](v9-to-v10.md#preconditions-and-gates)), so the import writes both. |
| A read-only route over what configuration declares (the view store's configured system views) | A `@ServiceRoute` (`GET`), as the V10 view store serves its system views (`ViewStoreRoutes`): in the Manifest, the OpenAPI document and the generated clients, authenticated as every route of the context. |
| Routes closed by a `WebFilter` (event streams, recover; the tags route has no V10 counterpart) | Narrow `@AggregateRoot(lifecycle)` to the lifecycle commands kept; deny the rest in the `CommandAuthorizer`. |

A domain service a 9.x handler injected (`Flux`-returning port, say) becomes a `suspend` port bound as a Spring bean of its type; one that reads the node's own queries takes `NodeQueryApi` lazily (`ObjectProvider<NodeQueryApi>`), since the queries are built with the node that binds the service; a decide function's `NodeQueryApi` or `QueryApi` parameter is deferred by the host already.

## Host configuration

V10 host keys live under `wow.*`: `wow.service`, `wow.node.*`, `wow.internal.port` (default 9090), `wow.backend` (chosen from the class path), `wow.log.*`, `wow.cluster.*`, `wow.wait.*`, `wow.tenant.default`, `wow.http.*`, `wow.aggregates.*`. Only a few 9.x keys keep their name: `wow.kafka.bootstrap-servers`, `wow.kafka.properties`, and `wow.query.sensitivity.display-comparable` (whose default is now `false`). Map each 9.x key to a V10 key or record it as removed; never leave a 9.x key in place expecting it to bind.

Audit keys across every property source (packaged YAML, profiles, `spring.config.import`, environment variables, JVM args, tests, remote config, ConfigMaps, Helm values; key names only, never secrets). V10 refuses startup on an unknown `wow.*` key but ignores environment variables outside V10 top-level groups (`WOW_EVENTSOURCING_…`). Every 9.x release is on Spring Boot 4.1, V10 on 4.2: Boot keys carry over except `server.forward-headers-strategy` -> `server.request.header.forwarded.strategy` (V10 defaults to `none`; set `web-server` behind a trusted proxy, plus `use-prefix: true` for `X-Forwarded-Prefix`), `spring.webflux.multipart.max-parts` (50) / `max-disk-usage-per-part` (1MB) now bounded, and V10 reads `spring.mongodb.uri` only (`wow.mongo.database` replaces `spring.mongodb.database`). In code, `org.springframework.boot.EnvironmentPostProcessor` moved out of `.env`.

V10 runs on CoSec 8, whose documents, keys and pipeline are new; nothing of CoSec 6/7 carries over:

- **Dependencies.** `me.ahoo.cosec:cosec-spring-boot` and `me.ahoo.cosec:cosec-webflux` beside `me.ahoo.wow:wow-cosec`, replacing `cosec-spring-boot-starter` and `cosec-jwt` (the starter brings JWT and login). A service that decides for itself and reads documents from Redis adds `cosec-cocache` with Redis and CoCache.
- **Removed keys.** CoSec's inject mode is gone, and CoSec 8 refuses an unknown or removed `cosec.*` key at startup (`cosec.inject.enabled`, `cosec.authorization.enabled`, `cosec.limiter.*`, `cosec.authentication.enabled`, ...), so clean every YAML file and environment variable that sets one.
- **Gateway mode.** `wow.cosec.mode: gateway` now sets `cosec.enabled=true`, `cosec.pipeline.mode=gateway` and `cosec.jwt.enabled=false`: the service reads the caller from the `CoSec-Identity` the CoSec gateway verified and forwards, holds no secret, documents or Redis of CoSec's, and believes any such header, so only the gateway may reach it (a network policy). The gateway reads CoSec 8's documents (schema 2) from a Redis with `maxmemory-policy noeviction`; publish them (`cosec-migrate publish --to-redis`) before traffic, or every request is 503. A gateway route to the service by `http://` or `https://` needs the metadata `cosec-identity: true`, or the service reads no caller (`lb://` forwards by default). The gateway forwards no credentials by default, and does not start with an Actuator endpoint other than `health` exposed on its application port.
- **App and space.** `Caller.app` (the request fact `app_id`) is the app of CoSec's scope, as above, with no switch. The caller's space is CoSec's validated scope space (`CoSec-Space-Id`, a space the principal has a role in); `Wow-Space` is not read on a CoSec host. `Caller.roles` lists the principal's roles in that space (never in `Caller.attributes`).
- **Action names.** CoSec's command authorizer and the route map the host gives CoSec name a command `<context>:<command>` (its Manifest name: `shop:AddItem`, `shop:wow.lifecycle.DeleteAggregate`) on `<aggregate>/<id>` (`<aggregate>` alone for a route without an id), the snapshot rebuild `snapshot/<aggregate>`, a job's commands `schedule/<job>`, and a service route `<context>:<route>` on `route/<route>`; query routes stay `http:<METHOD>` on their path. Rewrite each 9.x CoSec policy by these names. `wow.cosec.authorizer.enabled` works only where CoSec decides for itself (not behind a gateway), and a request-less command (a saga's, a timer's, a compensation's, a scheduled job's, a service's call on the internal port) gets no objection from the CoSec authorizers: it carries the root command's scope and operator, which admission authorized.

## Ids (CosId)

9.x took CosId 3.x through its own provider (`IdGeneratorProvider`, the `cosid` generator, the share). V10's `wow-cosid` runs on CosId 5, whose model is new: no compatibility code, not the API, not the configuration, not the store formats. Report each item below and what replaces it.

| 9.x | V10 (`wow-cosid` on CosId 5) |
|---|---|
| The `cosid` generator (Radix62 `CosIdGenerator`) as the global ids (command, request and wait ids), else the share | None: the node's own ids are always UUIDv7, since request ids from several services meet in one context's idempotency key and a CosId id is unique only within its namespace. A 9.x service whose command or request ids came from CosId keeps those ids as they are; new ones are UUIDv7, and nothing stored compares them |
| The aggregate types without a generator of their own | `wow.cosid.aggregate-generator`, `default` unless set: configure `cosid.generators.default` as a `cosid80` with `codec: [ { radix: { radix: 62 } } ]` for the same 15-character sortable shape. A name CosId does not have fails the start |
| An aggregate type's own `ClockSync(Radix62CosIdGenerator(machineId))` when no generator is named after it | In order: the generator `wow.aggregates.[<context>.<aggregate>].id-generator` names (it must exist); else the generator named `<context>.<aggregate>` (`cosid.generators."[<context>.<aggregate>]"`, the qualified name, not 9.x's simple aggregate name); else `wow.cosid.aggregate-generator` |
| CosId machine distributors, the guarder, the machine-state file in the user's home | `cosid.machine.leased` (a store) or `cosid.machine.static.slot`; every instance of an application shares `cosid.namespace`, `bits` and `tolerance` |
| The `cosid.*` 3.x/4.x keys | CosId 5's model (`cosid.stores`, `cosid.machine`, `cosid.generators`); an unknown `cosid.*` key fails the start. `cosid-migration config` converts a 4.x configuration |
| `IdGeneratorProvider`, `DefaultIdGeneratorProvider.INSTANCE` in the service's own code | The `CosIdRuntime` bean or the `IdGenerator` beans (`@Qualifier("<name>")`); there is no global singleton |
| 9.x `GlobalIdGenerator.generateAsString()` / `generateGlobalId()` outside decide and sagas (an api helper or a value object's factory that fills a blank id, a controller, a job) | No static generator: such a helper takes the id as a parameter, which decide passes from `scope.ids.next()` and a saga from `context.ids.next()`; host code (a controller, a job outside Wow) injects the host's `GlobalIdGenerator` bean (`me.ahoo.wow.spi.id`, a `@WowSpi` opt-in), UUIDv7 unless the application gives its own. `wow-cosid` gives aggregate ids only (`AggregateIdGenerator`), never these |
| Segment generators (`cosid.segment.provider.<name>`: a Redis or JDBC segment distributor, ids grouped by day under a `yyMMdd` key, with a prefix, such as `IN-yyMMdd…`) | CosId 5's segment and periodic segment generators, with prefix and date-prefix codecs, configured under `cosid.generators` in CosId 5's model: convert the keys as CosId 5's migration guide says and check the result against its documentation. The generator is found by the aggregate's qualified name (`cosid.generators."[<context>.<aggregate>]"`), not 9.x's provider name. The segment state (the last value each group issued) moves with `cosid-migration` before V10 starts, or new ids repeat issued ones; issue ids in a rehearsal and compare their shape with 9.x's |

Persisted ids: a 9.x service whose aggregates hold CosId ids moves its CosId data with CosId's offline `cosid-migration` tool (plan, apply, verify) **before** the V10 service starts, so that new ids never meet the ones CosId issued before. CosId never runs 4.x and 5 in one namespace at once. A service that took 9.x's UUIDv7 default has nothing to move.

## Request headers

Without CoSec, V10 takes a command's request id and space from `Wow-Request-Id` and `Wow-Space` alone ([REST clients](v9-to-v10-clients-and-queries.md#rest-clients)); the 9.x request-header aliases (`IdentityHeaderAliases`, read when `Command-Request-Id` or `Wow-Space-Id` was absent) are not carried over. On a CoSec host, `CoSec-Request-Id` is the request id of a command without `Wow-Request-Id`, and the space is the one CoSec accepted from `CoSec-Space-Id`; `Wow-Space` is not read there. Report every alias a client sends to a service without CoSec.

## State caches (9.x `wow-cocache`)

9.x `wow-cocache` gave each reader the parts to build its own cache of another context's state: a CoCache cache it declared, a refresher it registered on the state events, and a source it loaded misses from. V10's `wow-cocache` keeps one shared cache per aggregate type, written by the context that owns the aggregate and read by every service with nothing declared: the docs page Guide › Share State through CoCache. The cache of each reader is replaced, not ported; report each one and what replaces it.

| 9.x `wow-cocache` | V10 |
|---|---|
| `SetStateCacheRefresher` / `EvictStateCacheRefresher` registered on an aggregate's state events, in the reader | The owner lists the aggregate: `wow.cocache.publish: [<context>.<aggregate>]`; its sink subscription writes each fresh commit's state at its version, only over an older one (and evicts commits five seconds or more from when they were written). Delete the refreshers |
| An evicted key on a deleted aggregate (`evict`) | A tombstone at the deletion's version, which no older state undoes |
| `StateToCacheDataConverter` (state → cached data) | The generated `<State>View` of the owner's api is the cached value; there is no converter. A reader that needs fewer fields reads them off the view |
| `QueryApiCacheSource`, `QueryGatewayCacheSource`, `StateCacheSource` (load on a miss) | Nothing to write: a miss reads the owner through the node's typed queries (`snapshots<V>()`), in process or over HTTP as this service, a batch as one `IN` query per tenant |
| `LoadCacheSourceConfiguration.timeout` | CoCache's load policy: `cocache.caches.[wow.<context>.<aggregate>].load-timeout` (a duration with its unit, `5s`) |
| `ttl` / `ttlAmplitude` (`TtlConfiguration`) | `wow.cocache.ttl` on the owner, for what it writes (one hour when not set). What a reader fills lives for ten seconds at most; a longer `cocache.caches.[wow.<context>.<aggregate>].ttl` is cut down |
| A `@CoCache` interface or `CacheSpec` per reader, often in a `<context>-cache` module | Inject `StateViewCache<OrderStateView>` (from `wow-cocache-api`, no dependency); delete the declaration and the module |
| A cache keyed by the aggregate id (`String`) | `StateKey(tenantId, id)`: a key holds the tenant |
| Cache names and Redis keys of the 9.x caches | New names, `wow.<context>.<aggregate>`: the V10 caches start empty and fill from the owner's writes and the readers' misses; nothing in Redis is migrated |
| `refreshWindow` on a state cache | None: the caches declare `refresh-window: off`, since the owner writes every fresh commit's state, so CoCache's `cocache.defaults.cache.refresh-window` does not reach them. `cocache.caches.[wow.<context>.<aggregate>].refresh-window` turns it on for one cache, with a window below ten seconds, whose refresh reads the owner again |
| A reader's index or join cache over another context's state (a name → id index, a code → item join, `JoinCache` of 9.x CoCache) | None in `wow-cocache`: `StateViewCache<V>` is keyed by `StateKey(tenantId, id)` alone. Read the index through the owner's query (`snapshots<V>()` filtered by the name), or keep a CoCache `JoinView` or `SetStore` of the reader's own, maintained by a subscription of the owner's stream |

A reader that used the cached state to decide a command now asks the owner instead: the cache is a trusted read, and a check that must be consistent belongs to the aggregate it is about ([Peer contexts](v9-to-v10-clients-and-queries.md#peer-contexts)).

## JSON

9.x `JsonSerializer` (`me.ahoo.wow.serialization`) became `WowJson.mapper` (`me.ahoo.wow.spi.json.WowJson`, in `wow-spi`, which the kernel brings): `toJsonString()`, `toObject()` and `toJsonNode()` become `WowJson.mapper.writeValueAsString`, `readValue`, `readTree`, `treeToValue`. It is configured differently, and stored and sent data depends on it:

- It registers the Kotlin module and Wow's own, and never discovers modules on the class path: a 9.x Jackson module registered by SPI (joda-money, a custom `Module`) is not applied. Give such a type its own `@JsonSerialize`/`@JsonDeserialize` or `@JsonValue`/`@JsonCreator`, or a plain field type, and cover it with a round-trip test; how the Manifest schema describes such a type was not verified here.
- 9.x read and wrote fields of any visibility; V10 uses Jackson's default visibility, so a property without a public getter (in a library's Java type, a field with neither getter nor annotation) is left out of events, state and snapshots. Check each event and state class.
- Stored events and snapshots ignore unknown properties (while V10 command request bodies reject unknown properties with 400 `wow.command.malformed` and reject scalar coercions such as `"7"` for a number or `1.5` for an `Int`), and decimals read into untyped values stay `BigDecimal`.
- A `val` with no setter reads back into its field, as 9.x read it (`ALLOW_FINAL_FIELDS_AS_MUTATORS`, on in 9.x's JSON too, off in Jackson 3): a collection or map filled as it goes (a state's `val items = sortedSetOf<…>()`, a `MutableList` or `MutableMap` `val` of a state, an event or a command) and a value of the class body alike. Keep such properties. A computed property, a getter with no field behind it, is written and not read.
- Jackson 3's Kotlin module refuses a `null` element in a collection of a non-null type (`List<String>`, `Set<String>`, a map's values), a shape some 9.x events stored, and Wow keeps that strictness for new data: a 9.x event of that shape does not decode in V10, and its aggregate's state does not rebuild. Keep the class's type non-null; give the event type an `@Upgrade` from the revision the map gives the 9.x events that cleans the old shape (drop the `null` elements), the class's `@Revision` above it. `migrate-data check --decode` lists every such event before the import, and the fields no V10 class reads, and fails on either until each field is read by a property, removed in `@Upgrade`, named in `@JsonIgnoreProperties` on its class, or mapped through a V10 domain event composed with `lifecycle` (`data.md`).

## Datasets

9.x `me.ahoo.wow.query.schema.QueryDataset` is `me.ahoo.wow.query.dataset.QueryDataset` in V10 `wow-query`: named by a `DatasetName` (`DatasetName.parse("<context>.<dataset>")` or `DatasetName.of(context, dataset)`) instead of a `MaterializedNamedAggregate`, declared with `QueryDataset.of(name) { … }` or a dataset file (`QueryDatasetFiles`: `<config directory>/wow/dataset/`, then `META-INF/wow/dataset/` on the class path). Its scope names the tenant column or declares the dataset tenantless (`"tenantless": true`, a table with no tenant column). Datasets are served under `/wow/dataset` ([Routing](v9-to-v10-processes-and-access.md#routing)); a 9.x dataset backend other than ClickHouse needs a `QueryBindings<QueryDataset>` bean.

## Custom message functions

A 9.x `MessageFunction` written by hand or registered at runtime (a function registrar entry, an `EventProcessor` built without annotations) has no V10 counterpart: subscriptions come from annotated processors, which the compiler turns into `ProcessorBinding`s and the Manifest's `subscriptions`. Rewrite each as a `@Projection`, `@Reactor` or `@Saga` class ([Sagas, projections, reactors](v9-to-v10-processes-and-access.md#sagas-projections-reactors)); a handler set only known at runtime is a question for the user.

## Tests

Rewrite `AggregateSpec<A, S>({ on { ... } })` to the functional DSL on the generated model: `given` events, `whenCommand` with an optional `target` (`TargetScope`), request-fact `headers` (9.x `whenCommand(command, header, ownerId)`) and `operator`, then `expectEvents`, `expectRejected(code)`, `expectState`, `expectScope`. Keep every 9.x scenario; add one for each new rejection code, for the kernel's scope guard where an ownership policy was removed, and for each upgrade function. 9.x `givenState(state, version)` stays `givenState`; `expectError` by exception type is `expectError<T>()`, and an error code is `expectRejected(code)`. 9.x `SagaSpec` becomes `sagaSpec(<saga>Handlers(services…))) { whenEvent(stateEvent(…)) { expectCommand… } }`.

- **Jakarta Bean Validation is not run by `aggregateSpec`.** 9.x `wow-test` validated command bodies; V10 validates Jakarta constraints at admission (the gateway/host), not in the kernel. Port 9.x command-validation scenarios to assert with a Jakarta `Validator` directly (or through `wowServer`).
- **`@WowTestDsl` scoping and field shadowing.** The DSL receivers carry `@WowTestDsl` (`@DslMarker`): inside a nested block such as `whenEvent { fork { … } }`, an enclosing receiver's members (like `commands`) are not directly reachable—bind what the fork needs to a `val` before it or qualify the receiver (`this@whenEvent`). Kotlin also resolves unqualified names against the nearest receiver before outer test-class properties: inside `expectEvent<E> { … }`, a test-class property with the same name as a field of `E` resolves to the event's own field, silently comparing the value with itself—give expected values names distinct from event fields.

9.x's chained verifier, `aggregateVerifier<A, S>()` (from Kotlin as from Java), maps stage by stage onto one `aggregateSpec`:

| 9.x chained stage | V10 |
|---|---|
| `aggregateVerifier<A, S>(id)` | `aggregateSpec(<root>Model(…), id = id) { … }` |
| `.inject { register(service, "name") }` | The services the generated factory takes. Its first parameter is the context name, with a default, so pass the services by name: `orderModel(inventoryService = inventory)` |
| `.inject { register(clock) }` (a `Clock` the command function takes) | `aggregateSpec(<root>Model(…), start = instant) { … }`: `DecideScope.now` reads the spec's clock, which starts at `start`; `advanceTime(duration)` moves it |
| `.given(events…)`, `.givenState(state, version)` | `given(events…)`, `givenState(state, version)`; an empty `.given()` is nothing |
| `.whenCommand(command).expect…().verify()` | `whenCommand(command) { expect… }` |
| `.then()`, `.then(false)` | The next `whenCommand`: a spec chains, and a rejected command changes nothing, so going on after an expected refusal needs no flag |
| `.fork { … }` | `fork("name") { … }` inside the checks |
| `expectErrorType(IllegalStateException::class.java)` for a `check` the decide function now turns into a rejection | `expectRejected(code)` |
| `expectStateAggregate { aggregateId.id … }` | The spec's `id`; `expectVersion`, `expectScope` and `expectDeleted` for the rest |

**Behaviour change: consecutive `whenCommand` calls chain.** In 9.x, sibling `whenCommand(…) { … }` calls inside one `givenEvent(…) { … }`, `givenState(…) { … }` or `on { … }` block each started from that given: they were independent scenarios. In V10 the spec is one sequence, so each `whenCommand` runs on the aggregate the previous one left. A 9.x spec rewritten call for call compiles and then fails, or worse passes against the wrong state. Rewrite every group of sibling `whenCommand` calls on one given into `fork(…)` branches after the given, one fork per 9.x sibling, named after it; keep a `whenCommand` unforked only when it is the given's single command, or when the 9.x code nested it in the previous command's `fork`, which already chained. Separate 9.x `on { … }` blocks are separate specs: one `aggregateSpec` (or one top-level `fork`) each.

```kotlin
// 9.x: both commands start from CartItemAdded
on {
    givenEvent(CartItemAdded("apple")) {
        whenCommand(RemoveCartItem(setOf("apple"))) { expectEventType(CartItemRemoved::class) }
        whenCommand(AddCartItem("apple")) { expectEventType(CartQuantityChanged::class) }
    }
}

// V10: the siblings are forks of the given
aggregateSpec(model) {
    given(CartItemAdded("apple"))
    fork("remove") { whenCommand(RemoveCartItem(setOf("apple"))) { expectEventTypes(CartItemRemoved::class) } }
    fork("add again") { whenCommand(AddCartItem("apple")) { expectEventTypes(CartQuantityChanged::class) } }
}
```

Forks and test trees:

| 9.x | V10 |
|---|---|
| `ref("name")` on a verified stage | `ref("name")` in the spec: marks the current point |
| `fork("name") { … }` after `expect…` (9.x `VerifiedStage.fork`) | `fork("name") { … }` inside the `whenCommand(…) { … }` checks, or `fork(name, from = "ref") { … }` in the spec |
| A fork replayed the steps before it | A fork starts on a copy of everything the spec holds (log, given state, timers, reservations, ids, clock): nothing before it runs again, so a mocked domain service is not called again for the prefix and its call counts and state stay as the prefix left them. Rewrite assertions that counted the replayed calls |
| `AggregateSpec` as a JUnit test factory, one test per step and fork | `@TestFactory fun x() = aggregateSpecTests(model) { … }` returns `Stream<DynamicNode>`: each step a test, each fork a container, a failing fork leaves the others running. `aggregateSpec(model) { … }` stays one test. `sagaSpecTests`, `projectionSpecTests` and `reactorSpecTests` do the same for processors, which fork too (9.x's `SagaSpec` could not) |

```kotlin
class CartSpec {
    private val model = cartModel(ExampleContext.NAME)

    @Test
    fun `a customer should not add to another customer's cart`() = aggregateSpec(model, id = CUSTOMER) {
        whenCommand(AddCartItem("apple"), caller = Caller.of(scope = Scope("mallory"), subject = "mallory")) {
            expectRejected(FrameworkCodes.AGGREGATE_NOT_FOUND)
        }
    }
}
```
