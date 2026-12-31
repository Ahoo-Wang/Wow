# Wow 9.x to V10: Processors, Schedules, Keys, Routing, and Access

Companion to [v9-to-v10.md](v9-to-v10.md) (preconditions, `migration-map.json`, build, and annotation mapping).

## Sagas, projections, reactors

The compiler generates the subscription bindings of annotated processors (a `ProcessorBinding` per handler, exposed through the generated `ModelProvider`, which the runtime turns into subscriptions), so rewrite sagas, projections and reactors directly; leave no `TODO(wow-migrate)` waiting for bindings.

- The class carries exactly one of `@Projection`, `@Reactor`, `@Saga`; its handlers are `@OnEvent` functions (only the annotation declares one), none private.
- A handler takes `StateEvent<S>` (the commit's events plus the state after it), or, for one kind of event, `StateTypedEvent<S, E>` or the event `E` itself (called once per `E` of the stream, in order, `state` the state after the whole commit), and optionally its kind's context (`SubscriptionContext`, `SubscriptionContext`, `SagaContext`), nothing else. Services go to the processor's constructor.
- The source aggregate follows from `S`, or from `E`. A 9.x `@OnEvent fun onX(event: DomainEventStream/X)` maps to a handler of `StateTypedEvent<S, X>`, not to `StateEvent` with `filterIsInstance`; another context's `E` is its api's class, whose aggregate its contract names (DX-1c).
- A handler of another context's aggregates (a typed handler of its api's events, or `@OnEvent(aggregates = [<Context>Contract.<Aggregate>.QUALIFIED_NAME])`, the 9.x cross-context event processor) reads that context's published stream from Kafka: `S` is the state view the upstream api generates from its contract (`OrderStateView`: the state's fields, required ones non-null, a domain type copied, free-shape content an `ObjectNode`; delete a hand-written 9.x view class of the peer's state), `event.events` are the upstream api's classes at the contract's revision, else `PublishedEvent` (name, revision, JSON text), and a handler of each event (`StateTypedEvent<OrderStateView, E>`) takes the api class, and a stream the upstream publishes without its state has no view and needs a nullable `S`, or the service does not start.
- A projection or reactor returns nothing; a saga returns the commands it derives as `CommandRequest`s (one, or an `Iterable`, a `Sequence` or a `Flow` of them), `CommandRequest.to(ref, body)`; the runtime gives them deterministic ids and request ids derived from the execution (`subscription:ref@version`), target and command type. A `requestId` set on a derived `CommandRequest` acts only as a business key to distinguish requests within that one execution—never as the command's literal request id—so 9.x deduplication by a literal request id across separate commits no longer applies. `CommandRequest.of(body, id)` (or `CommandRequest.of(body)` for a creation without an id) leaves the aggregate type to the contracts and the tenant to the handled commit. Reactor returns go through `wow-reactor`.
- A command derived by a receipt handler (`@OnRejected` / `@OnCommitted`) that is itself rejected parks the aggregate rather than invoking `@OnRejected`: a compensation is not compensated. Derive each step whose rejection needs compensation from an `@OnEvent` handler instead.
- Each handler is by default its own subscription named `processor.function`; the processor name is `@Name` or the class name. Derive the subscription names from the 9.x processor names and report them.
- Each subscription has its own checkpoint, so nothing orders two handlers that do not share one, for one aggregate either. 9.x ran every stateless saga function of a service in one dispatcher, `<context>.StatelessSagaDispatcher`: one aggregate's event streams one at a time, in order, each event to every function that took it before the next, and each function's commands sent in that order. After a backlog a V10 handler may send the command of a later event before another handler sends the command of an earlier one (the compiler warns `UnorderedSagaHandlers` when handlers of one saga send to the same target). So list the 9.x saga functions (of one saga, or of several: 9.x ordered them all) that read one aggregate and send to one target aggregate type, or whose steps depend on each other, report them, and port each group into one ordered subscription. Handlers of one saga keep their functions: give each the same `@OnEvent(subscription = "<name>")`. One checkpoint then takes an aggregate's commits in version order, a commit's events in order and each event's handlers in declaration order, and their commands arrive at one target aggregate in that order. Each takes one kind of event (`StateTypedEvent<S, E>` or `E`; `StateEvent<S>` does not compile there), and all have the same source aggregates, state type, `start` and `@Retry`. The name joins handlers of one `@Saga` class only, so move a group that spans several sagas into one saga first, or port it as one handler: a `StateEvent<S>` handler that dispatches on each event's type, or a `StateTypedEvent<S, E>` handler whose `E` is the events' sealed or interface supertype, called once per such event in order. The other functions port one to one.
- Use `context.invocationKey` as the idempotency key of external calls (`executionId` is per stream, `invocationKey` per call of a handler of each event); side effects must tolerate at-least-once delivery and cross-aggregate reordering.
- 9.x `@Retry`'s settings become the subscription's parked retries (`wow.subscriptions.[<context>.<name>].parked.*`, its `executionTimeout` as `claim-ttl`); failures park the aggregate in the failure ledger. V10's `@Retry(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)` sets the in-process budget before it parks.

Before:

```kotlin
@StatelessSaga
class CartSaga {
    @Retry(maxRetries = 5, minBackoff = 60, executionTimeout = 10)
    @OnEvent
    fun onOrderCreated(event: DomainEvent<OrderCreated>): CommandBuilder? {
        val orderCreated = event.body
        if (!orderCreated.fromCart) {
            return null
        }
        return RemoveCartItem(productIds = orderCreated.items.map { it.productId }.toSet())
            .commandBuilder()
            .aggregateId(event.ownerId)
    }
}
```

After:

```kotlin
@Saga
class CartSaga {
    @OnEvent
    fun onOrderCreated(event: StateTypedEvent<OrderState, OrderCreated>): List<CommandRequest<RemoveCartItem>> {
        val created = event.event
        val customer = event.scope.ownerId
        if (!created.fromCart || customer == null) {
            return emptyList()
        }
        val cart = AggregateType(ExampleContext.NAME, ExampleContext.CART).ref(event.ref.tenantId, customer)
        return listOf(CommandRequest.to(cart, RemoveCartItem(created.items.map { it.productId }.toSet())))
    }
}
```

A 9.x saga or `onStateEvent` handler that only logs has no V10 counterpart worth keeping; delete it and say so.

A 9.x backfill that re-dispatched stored events to one handler (`DomainEventCompensator.compensate(stream, CompensationTarget(function = …))`, run once to initialize what a saga maintains) has no port as a handler of a new name. A saga or a reactor passes over imported history whatever its `start` (`@OnEvent(start = …)` or `wow.subscriptions.[…].start`): its checkpoint moves on, and nothing is logged or parked. A backfill that fills a read model is a projection, which reads the imported history from the beginning (the docs page Operate › Rebuild and Replay). Port one that sends commands as an `@OnSchedule` job of a `@Saga` that returns them, in the service that holds the history, for an operator to run (the guide page Scheduled Commands, *Run a job or timer on demand*):

- Read through `context.queries.trusted().unbounded()`: without `trusted()` a `SYSTEM` job sees the default tenant alone, and without `unbounded()` a list with no limit defaults to 100 rows (refused when more match, and capped at 1,000 when a limit is named) and a page is capped at 100. Add `.revealed()` (`context.queries.trusted().revealed().unbounded()`) when a command carries a `@Sensitive(DISPLAY)` field—otherwise `DISPLAY` fields read masked and the backfill commits masked strings; `CONFIDENTIAL` fields are never revealed, so take those values from elsewhere. Each such query still ends at `wow.query.unbounded-timeout` (30 s), so `stream` a large model: it is read in chunks, each with that time.
- Name each command's tenant, with `targetTenant` or a full ref (`CommandRequest.to(ref, body)`), or it goes to the default tenant.
- Make a repeat change nothing: every run sends the commands again under new ids, so none is deduplicated. The target returns `Decision.NoOp` for one it has already applied (or rejects it, though on the job's own cron an unhandled rejection parks the job).
- Run it with `POST /wow/ops/schedules/run-job` and `{"context": "<context>", "job": "<name>"}` (requires `wow.http.ops.enabled: true`, an operational authorizer allowing `wow.schedule.RunJob`, and a cross-tenant caller; omit `tenantId` to avoid dropping commands to other tenants). Check the `status` of every command in the answer: nothing retries a `failed` one, so run the job again.
- Its cron fires too: give it a rare one (`cron = "@yearly"`) and remove the job in a later release. Do not disable it before the run: `run-job` then answers `disabled` and runs nothing. (Streams of `<context>.schedule` stay in V10 and do not block rollback by `export`.)

Re-dispatching a version range to an existing subscription has no form until 10.x (#8879).

## Scheduled jobs (Simba, `@Scheduled`)

A 9.x service ran its periodic work outside Wow, in a Simba `AbstractScheduler` (a distributed mutex and a `ScheduleConfig.rate` or `.delay`) or a Spring `@Scheduled` method, which queried snapshots and sent commands through `CommandGateway`. In V10:

- A job that finds what is due and derives commands from it is an `@OnSchedule` handler of a `@Saga`: a cron rule (`cron`, `timeZone`, `misfire`), one instance (`SYSTEM`, the default), one per tenant that enabled it (`TENANT`) or one per log partition (`SHARDED`). It takes the `ScheduleTick` and, optionally, the `SagaContext` (`context.queries`; `trusted()` reads across tenants), and returns `CommandRequest`s that name their full refs. The built-in aggregate `<context>.schedule` keeps each instance, so no external mutex remains, and the host overrides the rule with `wow.schedules.<name>.*`. The host starts no `TENANT` instance: send `wow.schedule.EnableJob` in each existing tenant once V10 takes commands, and in each new one when it is created (`POST /<context>/schedule/<name>/wow.schedule.enable-job` with `{"job": "<name>"}`), or the job never runs there, without an error. The public port refuses that command (403) unless an operational authorizer allows it (`CommandAuthorizer.operational { … }`, or CoSec's, `wow.cosec.authorizer.enabled`). Test the job with `scheduleSpec` (the guide page Scheduled Commands); its `enable(…)` stands for that command, so a passing test does not show that a tenant runs the job.
- A rate becomes a cron period (every minute: `0 * * * * *`). A fixed delay after the previous run ends has no form: choose a period longer than a run.
- A job that waits for each command's outcome before the next (send, wait until processed, skip the rest of a group on a refusal) does not fit: a handler returns its commands without awaiting them, and `SagaContext.call` reaches peer contexts only. Keep such a job outside Wow (Simba, `@Scheduled`), sending through the host's `CommandClient` (`commandClient.of(caller).wait(command, id)`) and reading through `NodeQueryApi`, and report it.
- A delay of one aggregate (an order that cancels itself when unpaid) is no job: it is a schedule the decide function sets (`scope.schedule`).

## Reserved keys (9.x `PrepareKey`)

A 9.x `@PreparableKey` interface and its `prepare`/`usingPrepare`/`rollback`/`reprepare` calls become reservations taken in the decide function: `scope.reserve(namespace, key, tenancy)` returns false when another aggregate holds the key (return a rejection then); the reservation commits with the events, the built-in `wow.reservation` subscription confirms it from the log, and the kernel gives it up when the events were surely not written, so `usingPrepare`'s rollback has no counterpart. A rename (`reprepare`) reserves the new key and `scope.release(namespace, oldKey, tenancy)`s the old one in the same decision; a release applies only once the events are appended. Deleting an aggregate releases none of its keys: its delete command releases those it should give up.

**Tenancy is a decision per key.** A 9.x `PrepareKey` was global: one key across every tenant and every aggregate type. A V10 key is unique among the aggregates of one type and, by default (`reserve(namespace, key)`, `ReservationTenancy.TENANT`), within the aggregate's tenant, so another tenant may hold the same key, and an aggregate of another type may whatever the tenancy. Copying `reserve(namespace, key)` therefore turns a globally unique login name into one unique per tenant, silently. For each key, decide:

- `ReservationTenancy.SYSTEM`: the key must stay unique across tenants (a login name, an e-mail address used to sign in, an external id shared by all tenants);
- `ReservationTenancy.TENANT`: the key is the tenant's own business (an order number, a SKU, a code that only needs to be unique inside the tenant).

Neither spans aggregate types: a 9.x key that several types shared (an e-mail address of users and organizations), reserved in each of them, is held once per type, and both commit. Make it an aggregate of its own that holds the key and that the others claim through its commands (the guide page Unique Keys Across Aggregates). Its id is the key's hash when the key is personal, since an id is stored and logged as its text, and so is whatever its events say. An id is unique within its tenant, so a key that must stay unique across tenants also needs that type's tenant fixed (`wow.aggregates.[<context>.<aggregate>].tenant`). The data tool maps a `PrepareKey` to one aggregate and leaves a key owned by another type `UNRESOLVED`: exclude a shared one with its reason, and agree with the user how the new aggregate gets its keys before V10 takes users' commands.

When the code and the request do not say which, ask the user, and record the answer; never pick one silently. A single-tenant application behaves the same either way, but say which you chose. Write the same `tenancy` and namespace into the `reservations` entry of `migration-map.json`.

Before, 9.x:

```kotlin
@PreparableKey(name = "username")
interface UsernamePrepareKey : PrepareKey<String>

fun onCommand(command: CommandMessage<Register>, usernamePrepareKey: UsernamePrepareKey): Mono<Registered> =
    usernamePrepareKey.usingPrepare(command.body.username, command.aggregateId.id) { prepared ->
        require(prepared) { "username is already reserved" }
        Registered(command.body.username).toMono()
    }
```

After, V10 (a login name unique across tenants, as the user confirmed):

```kotlin
@OnCommand(produces = [Registered::class])
suspend fun onCommand(command: Register, scope: DecideScope): Decision =
    if (scope.reserve(UserNamespaces.NAME, command.username, ReservationTenancy.SYSTEM)) {
        Decision.events(Registered(command.username))
    } else {
        Decision.reject(UserRejections.NAME_TAKEN, "${command.username} is taken.")
    }
```

`migration-map.json`, under the user aggregate: `"reservations": [{"from": "username", "namespace": "user.name", "tenancy": "SYSTEM"}]` (the 9.x value is the user's id; give `"ownerId": "<path>"` when it is an object holding the id). The data tool reserves each key 9.x prepared forever for its owner, in the tenant the owner's 9.x streams record, and skips pending and expired keys; `compare` checks every confirmed key is reserved for the same owner. A 9.x lookup of an aggregate by its key (`PrepareKey.get`) becomes a `CommandTransformer` that finds the command's aggregate, or a query; check the pinned target for what it offers.

## Routing

`@AggregateRoute` and `@CommandRoute` are removed. Every command route is derived from the Manifest:

- command on an existing aggregate: `POST /{context}/{aggregate}/{id}/{command-kebab}`;
- creating command: also `POST /{context}/{aggregate}/{command-kebab}`, the server generating the id;
- state: `GET /{context}/{aggregate}/{id}/state`, with `?version=`;
- lifecycle: `DELETE /{context}/{aggregate}/{id}` and `POST /{context}/{aggregate}/{id}/wow.lifecycle.<kebab>`;
- an aggregate whose id is its owner's (`idSource = AggregateIdSource.OWNER`, 9.x `OwnerPolicy.AGGREGATE_ID`): beside every route by id, the caller's own by no id, `POST /{context}/{aggregate}/{command-kebab}` for every command and lifecycle command, `DELETE /{context}/{aggregate}`, and `GET /{context}/{aggregate}/state` and `GET /{context}/{aggregate}/state/trace`; none generates an id.
  A 9.x client that put the user id in both the owner segment and the id (`POST /owner/{ownerId}/cart/{ownerId}/add_cart_item`) sends `POST /example/cart/add-cart-item`.

There are no tenant or owner route variants, no `PUT`/`PATCH`, no custom action segments, and no path or header variables bound into bodies. The aggregate segment is the aggregate's name; renaming it with `@Name` renames the aggregate.

A 9.x command with `@CommandRoute(enabled = false)` had no generated HTTP route, for one of two reasons; find which from who sent it before porting it, and drop the 9.x annotation either way:

- **Only the platform sent it**: a saga, a timer, a 9.x controller or service in process, another service. Mark its class `@InternalCommand`; do not leave it public behind an authorization policy alone, which one missing rule would undo. The command keeps its Manifest routes, which the internal port serves to calling services; `wow.callers.<service>.commands` narrows **only a service it names domain commands for** (any other on the internal port may send any domain command, `@InternalCommand` included, so the network boundary around the internal port restricts who can reach it). The public port answers them `404`, as an unknown path. A 9.x controller or service that sent the command in process keeps sending it through the `CommandClient`.
- **A hand-written user route sent it**: a `RouterFunction` or controller of the 9.x service that took a user's request, derived the id or another owner, and dispatched the command. The command is a user's: it stays public, and its generated route replaces the hand-written one. A `CommandTransformer` does what the route worked out (an id derived from the caller and the body, for an `@AllowCreate` or `@Unaddressed` command), and the `Wow-Scope` header names another scope the caller may act in. Marking such a command internal would cut its users off. The 9.x view store's `SetViewPreferences`, `SetDatasetWording`, `ClearDatasetWording` and `ClaimView` are of this kind: its preferences, wording and claim routes sent them. In 10 the first three go on their generated routes, with transformers deriving their ids, and `ClaimView` goes with `Wow-Scope` naming the shared owner.

Making a public command internal later breaks the Manifest's compatibility check; report the commands marked so, and the `@CommandRoute(enabled = false)` commands kept public with the hand-written route that sent each.

Routes of the 9.x example, from its generated OpenAPI, next to its V10 port's (context `example`):

| 9.x (example) | V10 (port) |
|---|---|
| `POST /tenant/{tenantId}/owner/{ownerId}/sales-order` (`CreateOrder`, `action = ""`) | `POST /example/order/create-order`, or `POST /example/order/{id}/create-order` with a client-chosen id |
| `PUT /tenant/{tenantId}/owner/{ownerId}/sales-order/{id}/address` (`ChangeAddress`) | `POST /example/order/{id}/change-address` |
| `POST /tenant/{tenantId}/sales-order/{id}/pay` (`PayOrder`) | `POST /example/order/{id}/pay-order` |
| `POST /tenant/{tenantId}/sales-order/{id}/package` (`ShipOrder`) | `POST /example/order/{id}/ship-order` |
| `PATCH /tenant/{tenantId}/owner/{ownerId}/sales-order/{id}/package` (`ReceiptOrder`) | `POST /example/order/{id}/receipt-order` |
| `DELETE /tenant/{tenantId}/owner/{ownerId}/sales-order/{id}` | `DELETE /example/order/{id}` |
| `PUT /tenant/{tenantId}/owner/{ownerId}/sales-order/{id}/recover` | `POST /example/order/{id}/wow.lifecycle.restore-aggregate` |
| `PUT /tenant/{tenantId}/owner/{ownerId}/sales-order/{id}/tags` | The route of the aggregate's own tags command, `POST /example/order/{id}/tag-order` ([Tags and access policies](#tags-and-access-policies)) |
| `GET /tenant/{tenantId}/owner/{ownerId}/sales-order/{id}/state/{version}` | `GET /example/order/{id}/state?version={version}` |
| `MockVariableCommand` with path and header variables | No equivalent; dropped |

9.x also served query, resend, regenerate and compensation routes per aggregate. Their V10 counterparts, all from the Manifest and served by `wow-http` (verify each on the pinned target and report every one a client uses):

| 9.x route | V10 |
|---|---|
| `POST {aggregate}/snapshot/single`, `list`, `paged`, `cursor`, `count`, `aggregation` (and their `/state` variants) | `POST /{context}/{aggregate}/snapshot/query`, the operation in the body's `kind`: `single`, `list`, `paged`, `cursor`, `count` or `aggregate`, beside the query's own fields (`filter`, `sort`, `projection`, …); `GET` of the same path answers the model's capability descriptor (9.x `{aggregate}/snapshot/schema`, which needs no refresh: the schema comes from the Manifest). A list answers a stream with `Accept: text/event-stream`. There is no `/state` variant: the record is the snapshot, its state under `state` (see [Queries](v9-to-v10-clients-and-queries.md#queries)) |
| `POST {aggregate}/event/list`, `paged`, `cursor`, `count`, `aggregation`; `GET …/{id}/event/{headVersion}/{tailVersion}` | `POST /{context}/{aggregate}/events/query`: one record per committed event stream (`aggregateId`, `version`, `commitTime`, `commandType`, `requestId`, `operator`, `events: [{name, revision, body}]`), so `count` counts commits; filter `aggregateId` and a `version` range for one aggregate's streams; an event condition is an element match on `events`, and per-event analytics expand it in an `aggregate` query (`expand("events")`) |
| `GET …/{id}/state/tracing` | `GET /{context}/{aggregate}/{id}/state/trace`; a past state is `GET …/{id}/state?version=` or `?at=` |
| `PUT …/{id}/snapshot` (regenerate), `PUT …/snapshot/{afterId}/{limit}` (batch regenerate) | `POST /{context}/{aggregate}/wow.snapshot.rebuild-snapshot` with `{"ids": [...]}`, refused with 403 on the public port without a command authorizer: rebuilds those aggregates' snapshots from the log in the background (a bounded list of ids per request, `SnapshotRebuilds.MAX_IDS`; no "after id" sweep) |
| `POST …/state/{afterId}/{limit}` (state-event resend), `PUT …/{id}/{version}/compensate` (re-dispatch one version) | No targeted resend or replay: deferred to 10.x (#8879); report it. A version whose handling failed is a parked entry, retried under `/wow/ops/parked` |
| The 9.x compensation service's routes and dashboard | The node's parked entries under `/wow/ops/parked` (`wow.http.ops.enabled: true`), see [Compensation and failed executions](#compensation-and-failed-executions) |
| Datasets (`wow-query` dataset routes) | `POST /wow/dataset/{context}/{dataset}/query` and its `GET`; `GET /wow/dataset` lists those the caller sees |

Read the 9.x paths from the application's generated 9.x OpenAPI, not from annotations; every client, gateway rule and CoSec policy that names a 9.x path must change.

## Tenancy and scope

- `@StaticTenantId` and `BoundedContext.Aggregate(tenantId = ...)` become host configuration per aggregate type (and mirror the same mapping in `migrate-data.json`'s `"tenants": {"example.cart": "(0)"}` so `migrate-data check` verifies 9.x streams stay in that tenant):

  ```yaml
  wow:
    aggregates:
      "[example.cart]":
        tenant: "(0)"
  ```

- Tenant, owner and space come from the authenticated principal. A principal without a tenant gets `wow.tenant.default` (`(0)`). An administrator acting in another scope sends the `Wow-Scope` header (an RFC 8941 dictionary of `tenant`, `owner`, `space`); a caller without permission gets 403 `wow.auth.forbidden`, never a silent fallback.
- **Development callers**. In a development profile (a profile of `wow.dev-profiles`), with CoSec off (`cosec.enabled=false`) and no `CallerResolver` bean of the application's, the host reads the caller from `Wow-User` (the subject), `Wow-Owner` (the owner of its scope; without it, a tenant-level caller, never the user by default), `Wow-Roles` (comma-separated, the `roles` attribute), `Wow-Tenant` (`wow.tenant.default` without it) and `Wow-App` (the application, `Caller.app`); without `Wow-User` the request is the anonymous caller. Drop a 9.x local-run filter or resolver that faked identities from its own headers. Outside a development profile the host never reads these headers, and a node without a resolver refuses to start, whatever address it binds: a development profile alone makes a node a development one.
- **Who authorizes.** Outside a development profile a node also refuses to start until it is stated who authorizes commands, reads and, with a `@ServiceRoute`, its routes: an authorizer bean of the application's, CoSec deciding in the service (`cosec.pipeline.mode: enforce`) or at a CoSec gateway (`wow.cosec.mode: gateway`), or the type's `ALLOW_ALL` as a bean (open to everyone, or another gateway decides). An authorizer of Wow's operational commands alone (`CommandAuthorizer.operational…`) does not state commands. With `wow.query.enabled: false`, any `AccessPolicy` bean or any `ReadAuthorizer` bean other than `ReadAuthorizer.ALLOW_ALL` refuses startup in every mode (including development profiles and CoSec). Find out who authorized each kind in 9.x and keep that; declaring `ALLOW_ALL` opens the service to every caller, so it is the user's decision, never inferred.
- `@AggregateOwner(OwnerPolicy.ALWAYS)` and `@Spaced` disappear: the scope is always recorded from the principal. `OwnerPolicy.AGGREGATE_ID` becomes `@AggregateRoot(idSource = AggregateIdSource.OWNER)`, as shown above.
- Ids are unique per tenant only; 9.x's unique index on `(aggregateId, version)` kept each id to one tenant.

## Ownership and owner moves

Read this when the 9.x domain uses the owner segment of its paths as data: an audience (`owner/(shared)` for shared, a user for personal), a reserved owner, or an event that implements `OwnerTransferred` (the 9.x view store, ported in V10 work package 7.2a, is the reference: `platform/view-store`).

- **Who reaches the whole tenant**. A resolver of the application's own states it for staff, on a caller with no owner: `Caller.of(..., tenantLevel = true)`. A caller with no owner that it does not name so reaches only the aggregates that record no owner, so a 9.x resolver that left the owner out for staff has to say it. With CoSec it is `wow.cosec.tenant-level.roles`.
- **Who owns what**. Choose `Ownership` per aggregate as the annotation mapping says. A creation without an owner (an anonymous or tenant-level caller) records none; when the domain needs one, reject it with a code of its own rather than inventing an owner.
- **Reserved owners.** A V10 caller acts as another owner only by naming it in `Wow-Scope`, which admission accepts only from a caller with `crossScope`. To keep 9.x paths such as `owner/(shared)` open to everyone while other owners stay closed, the host's `CallerResolver` grants `crossScope` only when `Wow-Scope` names exactly a reserved scope, and returns the caller with that scope already as its own: a `CommandTransformer` sees only `CommandInput.caller`, not the scope `Wow-Scope` names. Who may write under a reserved owner is the `CommandAuthorizer`'s decision (`CommandAction.scope`), which replaces the 9.x gateway's path rules. This is a security decision: record it for the user, never infer it.
- **Moving an owner.** No 9.x marker interface moves the owner in V10: a command changes its aggregate's lifecycle by producing the lifecycle event beside its own event, in one commit. Rewrite a 9.x command whose event implemented `OwnerTransferred` as a command of the aggregate that produces its domain event and `OwnerTransferred(ownerId)`: `ClaimView(toOwnerId)` produces `ViewClaimed(toOwnerId)` and `OwnerTransferred.of(toOwnerId)`, listed in `@OnCommand(produces = [ViewClaimed::class, OwnerTransferred::class])`; the stream records the new owner, and the move is one version. An aggregate of its tenant (`Ownership.TENANT`) has no owner, and one whose id is its owner's (`idSource = AggregateIdSource.OWNER`) keeps it: the compiler refuses a command that produces `OwnerTransferred` on either. An annotated model's decide function never takes `wow.lifecycle.TransferOwner` or any other lifecycle command, which the kernel decides: the compiler refuses it (a model of the kernel's DSL may override one, deciding that command's own lifecycle event beside its own events). Who may move an owner is the `CommandAuthorizer`'s decision on the command. A move that must run apart from the domain change (another authorization, after a confirmation) is a `@Saga` that derives `TransferOwner` from the domain event instead (derived commands keep the commit's scope), as the V10 view store does; a caller that must see it waits for it: `Wow-Wait: handled(<Saga>.<function>)>snapshot`.
- **The user a command is for.** A 9.x route that took the target owner from the caller's own path (a claim sent to `owner/{me}`) reads it from `command.operator?.id` instead; never from the body, which anyone can fill.

## Tags and access policies

V10 has no tags (`@Tags`, `ApplyTags` and `TagsApplied` are gone). What an aggregate's tags said about who may read it becomes its access attributes, `@Access` members of the state, and an access policy of the service compares them with the caller's claims. Verify `@Access`, `accessPolicy` and the generated `<State>Access` object at the pinned target. The Wow 10 model (declaring attributes, the policy's predicates and caller claims, default deny and the startup checks, where a policy applies, what is trusted, testing a policy) is the guide's page https://wow.ahoo.me/guide/ownership and `wow-develop`'s `reads.md`; this section maps 9.x onto it.

- **Derived tags** (`StateAggregateTagsExtractor`): one `@Access` member per key, as in [State classes](v9-to-v10-commands-and-events.md#state-classes).
- **Applied tags** (`ApplyResourceTags`, a 9.x lifecycle command): data. A state field per key, marked `@Access`, set by a domain command and event of the aggregate's own (`TagOrder` → `OrderTagged`, or a name of the domain's, `ShareDocument` → `DocumentShared`), so the domain checks who may change it and the log records it. The event names each field as its attribute; its sourcing function sets every one of them, an absent one to none, since 9.x replaced the whole map. Map the 9.x event and command to them (`migration-map.json` above). The 9.x route `PUT …/{id}/tags` becomes that command's route, and its clients change.
- **A key both applied and derived**: 9.x kept what the extractor returned after each commit (the example's merged the tags it had, applied and earlier derived values, into the new ones), so it is an `@Access` function, mapped as `BOTH`; `compare` shows where the merged 9.x values differ from what V10 derives.
- **A key no policy needs**: leave it out of the map with a reason, and ask the user: leaving it out changes who may read the data.
- **9.x ABAC** (`abac.*` caller attributes matched against the tags, `wow.query.abac.*`): the aggregate's access policy, an `AccessPolicy<S>` bean (`accessPolicy { read { … }; write { … } }`). Each key a 9.x rule matched is a comparison of its attribute with the caller's claim of that name, all of them together: `allOf(OrderStateAccess.REGION isIn caller.claims("region"), OrderStateAccess.TEAMS containsAny caller.claims("teams"))`. A claim is the principal attribute of the same name, prefix included: an attribute 9.x matched as `abac.region` is the claim `abac.region` unless the identity provider names it `region`. A policy replaces the owner and space check for its aggregate, reads and commands alike: restate it where 9.x relied on it (`ownerAndSpace(caller)`, the default rule, combined with the policy's own comparisons), and give `write`, which 9.x ABAC never constrained.
- **Three 9.x defaults that allowed are denied in V10**, and each needs the user's decision, written into the policy: a caller without `abac.*` attributes read everything (now a comparison with a missing claim denies: `allowIf(caller.hasRole("<role>"))` for such callers); an aggregate missing a key was public to that key's rule (now no value matches nothing: `REGION.isNull()` in an `anyOf`, or `allowAll()`, says what is public); a stream written before 9.x recorded tags was unrestricted (now an imported stream shows to no caller under a policy until `snapshot` stamps it, `data.md`).
- **Tests**: `expectAccess(mapOf("region" to "east", "teams" to setOf("a", "b")))` in place of `expectTags`; the test DSL's `accessPolicySpec` checks a policy for a caller and a state. A saga that read `event.tags` reads `event.state`.

## Compensation and failed executions

The 9.x compensation service (`wow-compensation-*` and its dashboard) is retired, not ported: a V10 node keeps its own failure ledger. A subscription handler that fails retries in process (`@Retry`, `wow.subscription.retry.*`), then parks its aggregate; a parked entry is retried on the long horizon by `wow.subscription.parked.*` (per subscription `wow.subscriptions.[<context>.<processor.function>].parked.max-retries`, `initial-backoff`, `claim-ttl`, the 9.x retry spec's `maxRetries`, `minBackoff`, `executionTimeout`), and an operator acts on it:

- HTTP, with `wow.http.ops.enabled: true`: every route under `/wow/ops/parked` is a `POST` whose path holds no data — `POST /wow/ops/parked/list` (`{"subscription": …, "after": …, "limit": …}`, each optional, `subscription` as `<context>.<processor.function>`), `POST /wow/ops/parked/entry` for one entry, and `POST /wow/ops/parked/skip`, `/retry`, `/mark-recoverable` and `/apply-retry-spec` (9.x `MarkRecoverable` and `ApplyRetrySpec`). Each entry route names the entry in its JSON body: `{"subscription": …, "context": …, "aggregate": …, "tenantId": …, "id": …}`; `skip` requires `"parkingId"` (the entry's `parkingId`; a parking replaced since is 409 `wow.ledger.stale`), while `retry`, `mark-recoverable` and `apply-retry-spec` take `"parkingId"` optionally.
- Authorization: each action is authorized by the host's `CommandAuthorizer` (CoSec's, with `wow.cosec.authorizer.enabled`) as a system command on the parked aggregate, and reads as `wow.ledger.Read`; without an authorizer every action and read is refused.
- Notifications: `wow.ops.webhook.url`, `format` (`generic` or `wecom`), `events` (`parked`, `exhausted`) replace the 9.x compensation notifications.
- A console across services: the V10 ops service (`platform/ops`) reads each service's ledger, which a service publishes by itself once the ops service is deployed on the same Kafka (`wow.ops.publish.enabled`, `auto` by default).

The 9.x executions still unresolved are imported by `wow-migrate-data` through the map's `subscriptions` (see [Preconditions and gates](v9-to-v10.md#preconditions-and-gates)); a 9.x execution of a processor the map does not list is not imported, so list every processor that still has one, or record the decision to drop them with the user.
