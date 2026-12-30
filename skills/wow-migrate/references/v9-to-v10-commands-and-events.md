# Wow 9.x to V10: Commands, Events, and State

Companion to [v9-to-v10.md](v9-to-v10.md) (preconditions, `migration-map.json`, build, and annotation mapping).

## Command bodies hold business data

A command body holds business data. The tenant, owner and space are `Command<X>.ref.tenantId` and `Command<X>.scope`, taken from the authenticated principal, and the expected version is `If-Match`: delete those fields and rewrite every read of them. The aggregate is `Command<X>.ref` (`AggregateRef(type, tenantId, id)`), taken from the route or the command message, unless the body names it. Decide per 9.x `@AggregateId`:

- **Bound from the path** (`@CommandRoute.PathVariable` with `@AggregateId`, or a field that only repeated the route): delete it and read `command.ref.id`. The command keeps the route with `{id}`; a creating command whose id the client chooses uses that route, and without it the server generates the id.
- **Taken from the body's business data** (a field such as `productId`, or an `Identifier.id` getter such as `"$warehouseId-$code"`): keep `@AggregateId` on that property, the same annotation in the same package (`me.ahoo.wow.api.annotation`). The compiler generates its read, the command's route becomes `POST /<context>/<aggregate>/<command>` alone, a saga sends `CommandRequest.of(body)` without an id, and the Manifest lists the property as `idProperty`. A computed getter stays one: the service computes the id from the fields, and a client that sends only the fields leaves it out. A creating command may declare `String?` (null: the server assigns the id). Do not write a `CommandTransformer` for such a command: one that takes it stops the service at start. Report the route change as a REST contract difference: a client that posted such a command to a route with the id gets 404 and must post to the route without it, the id in the body.
- **No annotation, but the body's `id` named the aggregate** (9.x routed the command by an `Identifier.id`, stored or an interface's default getter): V10 infers nothing from a property's name, so mark it `@AggregateId`; the compiler's `UnmarkedAggregateId` check fails compilation on creating commands (`@CreateAggregate` or `@AllowCreate`) with an unmarked `id` and warns on non-creating ones (`@Suppress("UnmarkedAggregateId")` on the command class—or on the `@OnCommand` handler when the command comes from a compiled `*-api` jar—if `id` names something else). When the id is an interface's default getter the command cannot mark there, an interface of a peer's jar or one commands of other aggregates implement too, override it in the command: `@AggregateId override val id: String get() = super<TheInterface>.id`. Left unmarked, a creating command a saga sends with `CommandRequest.of(body)`, or a client sends without an id, gets a generated id: another aggregate than 9.x's, and a duplicate creation is accepted instead of refused `wow.aggregate.exists`.

The property must be a `String` (`String?` only on a command that may create its aggregate), public or internal, and written by Wow's JSON (not `@JsonIgnore`d); one per command. On a Kotlin property the mark goes on the property itself (`@AggregateId`), never on the getter: the common 9.x form `@get:AggregateId` fails to compile (`not applicable to target 'getter'`), and `@JsonIgnore` (including `@get:JsonIgnore`) on the property or its getter fails the build because Wow's JSON must write the id. The compiler refuses it on an `@Unaddressed` or mounted command and on an aggregate whose id is its owner's (`idSource = OWNER`). A blank id, or a request that names another aggregate beside the body, is `wow.command.malformed` (400).

Before (an id bound from the path):

```kotlin
@CommandRoute(action = "package", appendIdPath = CommandRoute.AppendPath.ALWAYS, method = CommandRoute.Method.PATCH)
data class ReceiptOrder(
    @CommandRoute.PathVariable
    @AggregateId
    val id: String,
)

@CommandRoute(action = "package", appendOwnerPath = CommandRoute.AppendPath.NEVER, method = CommandRoute.Method.POST)
data class ShipOrder(
    @CommandRoute.PathVariable
    val id: String
)
```

After:

```kotlin
@Summary("Receive the order")
data object ReceiptOrder

@Summary("Ship the order")
data object ShipOrder
```

Before and after (an id taken from the body):

<!-- sample: 9.x -->

```kotlin
data class AdjustStock(val warehouseId: String, val code: String, val delta: Int) : Identifier {
    override val id: String get() = "$warehouseId-$code"
}
```

<!-- sample: fragment -->

```kotlin
data class AdjustStock(val warehouseId: String, val code: String, val delta: Int) {
    @AggregateId
    val stockId: String get() = "$warehouseId-$code"
}
```

Events lose identity fields the same way: the 9.x `OrderCreated.orderId` is now the stream's `ref`, which forces a revision bump and an upgrade function.

## Command functions

| 9.x | V10 |
|---|---|
| `CommandMessage<X>` | `Command<X>` |
| `command.aggregateId.id` | `command.ref.id` |
| `command.header[k]` | `command.headers[k]` |
| `command.ownerId`, `command.spaceId` | `command.scope.ownerId`, `command.scope.spaceId` |
| `ServerCommandExchange<X>` with the body unused | `X` |
| `CommandResultAccessor.setCommandResult(k, v)` | `DecideScope.putResult(k, v)`; returned with this commit only, not persisted, absent from a duplicate's answer |
| `require`/`check`/thrown exception | `Decision.reject(code, message)` with the code declared by `@ErrorCode` |
| An error event (one implementing `ErrorInfo`) returned to record a refusal, usually marked `IgnoreSourcing` | `reject(code, message, events = listOf(TheEvent(...)))`: the events are ordinary events of the aggregate, committed with the rejection, and the caller gets the rejection with the version they reached. Give each one a sourcing function, empty (`fun onSourcing(event: TheEvent) = Unit`) for one that changes no state, as `IgnoreSourcing` meant; drop `ErrorInfo` from it. A 9.x event that implemented `ErrorInfo` (often named `*Failed`) may have been stored with its `bindingErrors`, which the V10 class then does not read, and `check --decode` fails on it: look at the stored 9.x events. Empty in all of them, or not needed, name it in `@JsonIgnoreProperties("bindingErrors")` on the event class; holding values, give the class a property that reads them, or have the user explicitly give them up. The refused decision's schedules are not committed and its reservations are released. A creation cannot carry them (its aggregate does not exist): reject it without events. Audit sinks of rejections have no V10 counterpart yet; a rejection is counted by `wow.command.rejections` and logged at INFO |
| `onError(...)` | Delete when it only logs; compensation becomes a `@Saga` |
| `CommandValidator.validate()` on the body, or a `require` on the command's own fields | Jakarta constraints on the command class (`@field:Positive`, `@field:NotBlank`; `@field:Valid` for a single nested object, `List<@Valid OrderItem>` with `-Xemit-jvm-type-annotations` enabled on that Kotlin module for collection elements), checked at admission for every command (`wow.command.invalid`, 400, with `violations`); a rule that needs the state, or one Jakarta cannot express, is a rejection in decide |
| Injected service; `@Name("x")` parameter | Parameter of the generated factory, bound once by the host; `@DependencyName("x")` qualifies it |
| `GlobalIdGenerator.generateAsString()`, `NamedAggregate.generateId()` inside decide | `scope.ids.next()`, `scope.ids.next(type)` on the `DecideScope`: the node's generators (UUIDv7, or CosId with `wow-cosid`), fixed ids in the test DSL. A decision decided again after a version conflict takes new ids, which is safe: the conflicting attempt appended nothing, and a retried request is answered from its first commit (`Wow-Request-Id`), not decided again. Derive an id from `command.ref` only when a client must know it before the answer. A saga takes ids from `SagaContext.ids`; the commands it derives keep their deterministic ids |
| `clock: Clock` or `clock: Clock?` (a fixed one in tests, else `Clock.systemDefaultZone()`) inside decide | `scope: DecideScope` and `scope.now`, the decision's time in epoch milliseconds: `LocalDateTime.ofInstant(Instant.ofEpochMilli(scope.now), zone)` for 9.x's `LocalDateTime.now(clock)`, in the zone the 9.x clock had. A helper the domain or api shares whose parameter defaults to `LocalDate.now()` or `LocalDateTime.now()` reads the system clock behind decide: pass it the decision's date or time. Tests set the time instead of injecting a clock (see Tests) |
| Return `Any`, event, list, `Mono` | `Decision` (`events`, `NoOp`, `reject`), an event, a list, a sealed type, or a publisher through `wow-reactor`. A 9.x return type that is an interface or abstract class, not sealed (a marker interface of the aggregate's events, returning one of its implementations), is a compile error in V10: make it a sealed interface when the events are in its module and package, else return `Decision` with `@OnCommand(produces = [...])` listing them |

9.x framework types in a V10 signature are compile errors, so these rewrites are mandatory. A function's first parameter is the body `X` or `Command<X>`; later parameters are services or a `DecideScope`. The generated model calls each handler from outside its class, so: a private function annotated `@OnCommand`, `@OnSourcing`, `@AfterCommand` or `@OnEvent` is a compile error, and so is a Kotlin `protected` handler, annotated or not; only a private function bound by its name alone (`onCommand`, `onSourcing`, `afterCommand`) is ignored. A 9.x private annotated handler, common in 9.x roots and sagas, becomes `internal`.

`Command<X>` is erased on the JVM: two functions `onCommand(command: Command<A>)` and `onCommand(command: Command<B>)` of one aggregate do not compile (platform declaration clash). Name each such function after its command (`onCreate`, `onSave`) and annotate it `@OnCommand`; overloads that take the bodies themselves (`onCommand(command: A)`) keep the one name.

Request facts a 9.x handler read from `CommandMessage.header`:

- **The application id** (9.x `app_id`, which CoSec's `CoSec-App-Id` request header set) is the standard request fact `app_id` (`RequestFacts.APP_ID`): read `command.headers[RequestFacts.APP_ID]`. The edge records it from the caller its `CallerResolver` authenticated (`Caller.app`), never from a request header, so it cannot be listed in `wow.http.request-facts`. With CoSec (`wow-cosec`) it is the app of the scope CoSec decided the request in: the host's `cosec.authorization.scope.app-id`, else the app the request's credential declares (a token's `aud`, an API key's `app`), else, behind a CoSec gateway (`wow.cosec.mode: gateway`), the app the gateway forwarded in `CoSec-Identity`. A command a saga, an `@OnRejected` or `@OnCommitted` handler or a timer derives inherits it (`RequestFacts.PROPAGATED`), as 9.x's `CoSecMessagePropagator` propagated it. An ABAC rule or query policy that read the 9.x header reads `Caller.app` instead.
- `remote_ip` and `user_agent` are standard facts too, on the public port only, and are not propagated.
- **Any other header** reaches `command.headers` only when the host lists it in `wow.http.request-facts`, under the name listed there; CoSec's `CoSec-Device-Id` too, which Wow does not add for you.

A 9.x `CommandMessage.aggregateId.tenantId` is `command.ref.tenantId`; the authenticated user is `command.operator?.id` (null for an anonymous caller).

Before, `Order.onCommand(CreateOrder)` in 9.x:

```kotlin
fun onCommand(
    command: CommandMessage<CreateOrder>,
    @Name("createOrderSpec") specification: CreateOrderSpec,
    commandResultAccessor: CommandResultAccessor
): Mono<OrderCreated> {
    val createOrder = command.body
    require(createOrder.items.isNotEmpty()) { "items can not be empty." }
    return Flux.fromIterable(createOrder.items)
        .flatMap(specification::require) // throws InventoryShortageException, PriceInconsistencyException
        .then(
            OrderCreated(
                orderId = command.aggregateId.id,
                items = createOrder.items.map {
                    OrderItem(GlobalIdGenerator.generateAsString(), it.productId, it.price, it.quantity)
                },
                address = createOrder.address,
                fromCart = createOrder.fromCart,
            ).toMono().doOnNext { orderCreated ->
                commandResultAccessor.setCommandResult(OrderState::totalAmount.name, orderCreated.items.sumOf { it.totalPrice })
            }
        )
}
```

After, V10:

```kotlin
@OnCommand(produces = [OrderCreated::class])
suspend fun onCommand(
    command: Command<CreateOrder>,
    inventoryService: InventoryService,
    pricingService: PricingService,
    scope: DecideScope,
): Decision {
    val placing = command.body
    if (placing.items.isEmpty()) {
        return Decision.reject(OrderRejections.NO_ITEMS, "An order needs at least one item.")
    }
    placing.items.forEach { item ->
        val price = pricingService.getProductPrice(item.productId)
        if (price.compareTo(item.price) != 0) {
            return Decision.reject(OrderRejections.PRICE_CHANGED, "The price of ${item.productId} is now $price.")
        }
        val inventory = inventoryService.getInventory(item.productId)
        if (item.quantity > inventory) {
            return Decision.reject(OrderRejections.INSUFFICIENT_INVENTORY, "Only $inventory in stock.")
        }
    }
    val created = OrderCreated(
        items = placing.items.map { item ->
            OrderItem(scope.ids.next(), item.productId, item.price, item.quantity)
        },
        address = placing.address,
        fromCart = placing.fromCart,
    )
    scope.putResult("totalAmount", created.totalAmount())
    return Decision.events(created)
}
```

The 9.x `CreateOrderSpec` indirection existed to inject one qualified bean; the port injects the two services directly and turns their `Mono` APIs into `suspend` functions. Keeping the indirection with `@DependencyName("createOrderSpec")` on the parameter is also valid. The host supplies the services by type and qualifier (in the eShop, Spring beans, such as the payment server's `PaymentGateway`).

This is the one-to-one port. The eShop keeps the stock out of the order: the ordering's `OrderProcessSaga` reserves each product in the `eshop-inventory` context, another service, with a cross-context command; a reservation the inventory rejects comes back to the saga's `@OnRejected` handler, which cancels the order (`examples/eshop/README.md`). Make that move only when the stock belongs to another context; a 9.x service call inside decide stays a service parameter otherwise.

Rejections are values with stable codes. Declare them beside the aggregate so the compiler lists them in the context's Manifest `errors`; codes must not start with `wow.` and must be unique in the module. The HTTP status defaults to 422. Prefer local names: in an `object` nested in the aggregate root, `const val WRONG_STATUS = "wrong-status"` is `example.order.wrong-status` everywhere outside the decide function (results, receipts, HTTP, the Manifest, the generated `ExampleContract.Order.Errors.WRONG_STATUS` peers compare with), and a test's `expectRejected` takes either form. Full codes, as below, stay valid; a 9.x code whose text clients match keeps its exact text either way.

A 9.x domain exception with its own error code (a `WowException` subclass, an error-code object) becomes one `@ErrorCode` per code, its 9.x HTTP status kept with `status` so clients that map statuses keep working; a `NotFoundResourceException` the domain threw (an aggregate of another application read as none, say) is a domain code with `status = 404`, not `wow.aggregate.not-found`. A rejection carries a code, a message and structured extensions: 9.x `bindingErrors` (a list of the ids that blocked the command) become `reject(code, message, extensions = mapOf("bindingErrors" to ids))`, which a client reads as a member of the problem or from `result.error.extensions`; report the change of shape to the clients that read them.

```kotlin
object OrderRejections {
    @ErrorCode(description = "A product has less stock than the quantity ordered.")
    const val INSUFFICIENT_INVENTORY = "example.order.insufficient-inventory"

    @ErrorCode(description = "The order's status does not allow the command.", status = 409)
    const val WRONG_STATUS = "example.order.wrong-status"
}
```

Before:

```kotlin
fun onCommand(changeAddress: ChangeAddress): AddressChanged {
    check(OrderStatus.CREATED == state.status) {
        "The current order[${state.id}] status[${state.status}] cannot modify the address"
    }
    return AddressChanged(changeAddress.shippingAddress)
}
```

After:

```kotlin
@OnCommand(produces = [AddressChanged::class])
fun onCommand(command: ChangeAddress): Decision =
    if (state.status == OrderStatus.CREATED) {
        Decision.events(AddressChanged(command.shippingAddress))
    } else {
        Decision.reject(OrderRejections.WRONG_STATUS, "The order is ${state.status}.")
    }
```

Keep a domain outcome an event when 9.x recorded it as one: `PayOrder` on a non-payable order still produces `OrderPayDuplicated` because the payment service must refund. Its V10 return type is the sealed `List<OrderPayment>`, so `produces` is inferred.

Ownership checks: `@AggregateOwner(OwnerPolicy.AGGREGATE_ID)` becomes `@AggregateRoot(idSource = AggregateIdSource.OWNER)`, and the command functions check no owner. Delete a 9.x check that compared the caller with the aggregate id, and its rejection code:

```kotlin
@AggregateRoot(idSource = AggregateIdSource.OWNER)
class Cart(private val state: CartState) {
    @OnCommand(produces = [CartItemAdded::class, CartQuantityChanged::class])
    fun onCommand(command: AddCartItem): Decision {
        // ...
    }
}
```

Such an aggregate exists once per owner in its tenant, and its id is the owner's:

- an owner-level caller addresses its own by no id, on the routes without `{id}` ([Routing](v9-to-v10-processes-and-access.md#routing)); naming another owner's id is 403 `wow.aggregate.forbidden` for a creation and 404 `wow.aggregate.not-found` for any other command;
- a caller with no owner (a tenant-level caller, a service, a saga) names the id, else 400 `wow.command.malformed` (`wow.query.malformed` on the state read; 401 `wow.auth.unauthenticated` for an unauthenticated caller);
- a derived or scheduled command without an id takes the owner of its scope;
- the kernel records the id as the owner, whoever creates the aggregate, and refuses another owner, on creation too;
- no route generates an id, and `TransferOwner` is left out of the default lifecycle; the compiler refuses it when listed in `lifecycle`, a command producing `OwnerTransferred`, and `ownership = TENANT`.

## Events

- **Names.** A V10 type is named `context.aggregate.Name`, `Name` being the class's simple name unless `@Name` overrides it. 9.x named types in snake_case from the class (`create_order`, `order_created`) unless `@Name` said otherwise. Do not add `@Name` only to keep the 9.x spelling; map 9.x name to V10 name in `migration-map.json` and leave renames after the migration to `@Alias`.
- **Revisions.** Replace `@Event(revision = "...")` with `@Revision(n)`. When the V10 shape differs from the stored 9.x shape (an identity field removed, a computed property dropped), the V10 class gets a higher revision and an upgrade chain from revision 1. The compiler checks the chain has no gap and no duplicate.
- **Upgrade functions.** `@Upgrade(event, from)` replaces `EventUpgrader`: a top-level function from `ObjectNode` to `ObjectNode` (Jackson 3, `tools.jackson.databind.node`), upgrading revision `from` to `from + 1`.
- **JSON shape.** Computed getters are serialized by Jackson; make them functions (`totalPrice()`) so they leave the event's JSON. `ErrorInfo` on an event becomes plain fields.

Before:

```kotlin
data class OrderCreated(
    val orderId: String,
    val items: List<OrderItem>,
    val address: ShippingAddress,
    val fromCart: Boolean
)

data class OrderItem(/* ... */) : Identifier, CreateOrderItem {
    val totalPrice: BigDecimal
        get() = price.multiply(quantity.toBigDecimal())
}
```

After:

```kotlin
@Revision(2)
@Summary("The order was placed")
data class OrderCreated(
    val items: List<OrderItem>,
    val address: ShippingAddress,
    val fromCart: Boolean,
) {
    fun totalAmount(): BigDecimal = items.fold(BigDecimal.ZERO) { total, item -> total + item.totalPrice() }
}

@Upgrade(event = OrderCreated::class, from = 1)
fun upgradeOrderCreatedFrom1(node: ObjectNode): ObjectNode {
    node.remove("orderId")
    node.get("items")?.forEach { item -> (item as? ObjectNode)?.remove("totalPrice") }
    return node
}
```

Cover each upgrade with a test that decodes a real 9.x payload through the generated model.

### Retired events (9.x `DroppedEvent`)

An event the domain no longer has is retired, not dropped from history: delete its class and its sourcing function, and list the name the log stores it under in `@AggregateRoot(retiredEvents)`. A record of a retired event is skipped when the aggregate loads (its stream still counts as a version) and passed over by subscriptions; a name neither current nor retired still fails to load. A name without a dot is within the aggregate (`OrderArchived` is `context.aggregate.OrderArchived`); a name with dots is the full stored name. The compiler rejects a retired name that is a current event's or command's name or former name (`@Alias`). The Manifest lists the retired names (`retired`), and the compatibility gate takes an event moved from `events` to `retired` for a retirement, not a breaking removal.

Before, 9.x:

```kotlin
class OrderArchivedUpgrader : EventUpgrader {
    override val eventNamedAggregate: EventNamedAggregate =
        "example-service.order".toNamedAggregate().toEventNamedAggregate("order_archived")

    override fun upgrade(domainEventRecord: DomainEventRecord): DomainEventRecord =
        domainEventRecord.toDroppedEventRecord()
}
```

After, V10:

```kotlin
@AggregateRoot(retiredEvents = ["OrderArchived"])
class Order(private val state: OrderState) { /* no OrderArchived class, no onSourcing for it */ }
```

In `migration-map.json`, map the 9.x event to that name with `"retire": true` (`{"from": "order_archived", "to": "OrderArchived", "retire": true}`): the data tool imports its records under the retired name and checks that the aggregate retired it. Do not map a deleted event with `"drop": true` when a command produced it alone: its streams would be left empty and the check refuses the map.

### Wow types in events and state

A 9.x event or state that stored a Wow query type (a saved filter as a `Condition`, a default `Sort`, a `Projection`) cannot keep it:

- The `Condition` protocol is gone.
- The kernel encodes events and states with `WowJson.mapper`, which registers no codec of the query protocol (that codec is the query engine's, the HTTP edge's and the clients'), so a `FilterExpression`, `Sort` or `Projection` field, a sealed or internally constructed type, has no JSON form there; the build (`generateWowManifestFragment`) refuses an event or a state that holds a type of `me.ahoo.wow.api.query` anywhere, naming its path.
- The query protocol's enumerations are lower-kebab (`asc`, not `ASC`), so a stored 9.x `Sort` does not read either.

Give the field a type of the application's own (a data class of the filter it saves, or a Jackson `ObjectNode` of filter JSON) and turn it into a `FilterExpression` where it is queried. Raise the event's `@Revision` and write an `@Upgrade` that rewrites the stored 9.x JSON (a `Condition` is `{field, operator, value, children, options}`, its `operator` upper case) into that shape, with a test that decodes a real 9.x payload. List every such field in the report.

## State classes

- Sourcing functions are public or internal: a private one annotated `@OnSourcing` is a compile error, and a private one bound only by its name (`onSourcing`) is ignored, so its event has no sourcing function. An event a command produces without a sourcing function is a compile error.
- Every event a command can produce needs a sourcing function, even an empty one (`fun onSourcing(event: OrderOverPaid) = Unit`).
- Every property needs a value once the creation event is applied: snapshots, state reads and the test DSL's purity check serialize the state from then on, and an unassigned `lateinit` cannot be read. A `lateinit` the creation event's `onSourcing` assigns is fine, since the fresh state before it is never written; make one no creation event assigns nullable, or give it a default.
- Mutable state stays the default style; only annotations and signatures change. Decide must not mutate state outside events; the test DSL fails such code.
- Drop the 9.x framework interfaces on state: `ReadOnlyStateAggregate` and swagger `@Schema` (replace Swagger `@Schema` descriptions with `@Summary` / `@Description`). `StatusCapable` and the other `wow-models` interfaces stay, from the V10 `wow-models`.
- A 9.x sourcing function that took `DomainEvent<E>` and read its envelope takes the event, and second the commit the event belongs to: `fun onSourcing(event: E, commit: EventStream)` (`me.ahoo.wow.api.read.EventStream`), returning the state for an immutable one. Map `event.body` to `event`, `event.createTime` to `commit.commitTime`, `event.header.operator` (the operator's id) to `commit.operator?.id`, and `event.version` to `commit.version`; the compiler refuses any other second parameter. `wow-migrate-data` imports each 9.x stream's create time as the V10 commit time and its `command_operator` header as the commit's operator, so the states rebuilt from 9.x history read the values 9.x recorded, which `compare` confirms. Do not move such a value into the event. An `@Upgrade` still sees only the payload. A 9.x command function that read the time (`System.currentTimeMillis()`, a `Clock`, the command's `createTime`) reads `scope.now` (`DecideScope.now`), normally the time its commit is recorded at (for manual `run-job`/`fire-timer` with a simulated `now`, `scope.now` reads the simulated instant while the stream still commits at the node's clock); the test DSL's time drives it (`aggregateSpec(start = …)`, `advanceTime`).
- `StateAggregateTagsExtractor` becomes access attributes of the state, one `@Access` member per tag key ([Tags and access policies](v9-to-v10-processes-and-access.md#tags-and-access-policies)): a property, or a function of the state without parameters, pure (no I/O, not `suspend`, no `@Blocking`), of a `String`, an `Int` or `Long`, a `Boolean` or an enum, nullable for none, or a `Set` of them for a key of several values. V10 derives each on every commit and load, so a state change replaces the attribute's value, where 9.x merged what it derived into the tags it kept.
- Drop the state's `id` unless the domain reads it: a no-argument constructor is the recommended form; the id is the snapshot's `aggregateId` and `command.ref.id` in decide. The compiler also accepts `(id)` and `(id, tenantId)`.
- Jackson trees in commands, events and state (`ObjectNode`, `JsonNode`, a free-form config) stay Jackson trees: every API module has Jackson's databind through `wow-api`, and a peer reads such a state field as an `ObjectNode` (a free value as a `JsonNode`) in the API's generated state view. A typed class is better where the shape is known; the Manifest schema of a free-form field is a plain object. A query can neither filter nor project into such a field (`state.config.kind` is `UNKNOWN_FIELD`), so a value clients filter or list by is kept as a field of its own beside it (`state.kind`), and their queries change.

Before:

```kotlin
class OrderState(val id: String) : StatusCapable<OrderStatus>, StateAggregateTagsExtractor<OrderState> {
    lateinit var items: List<OrderItem>
        private set
    lateinit var address: ShippingAddress
        private set
    // ...
    private fun onSourcing(orderPaid: OrderPaid) { /* ... */ }
}
```

After:

```kotlin
class OrderState {
    var items: List<OrderItem> = emptyList()
        private set
    var address: ShippingAddress? = null
        private set
    // ...
    fun onSourcing(event: OrderPaid) { /* ... */ }

    @Suppress("UnusedParameter")
    fun onSourcing(event: OrderOverPaid) = Unit
}
```
