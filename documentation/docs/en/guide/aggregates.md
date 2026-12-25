---
title: Write an Aggregate
description: Write an aggregate's commands, its command functions and its state; take domain services, create aggregates, add results, reserve keys and schedule commands from a decision.
outline: deep
---

# Write an Aggregate

An aggregate is the unit that decides: it takes one command at a time, looks at its own state, and decides the events. This page writes one, with the eShop's order as the example. [Deciding and Evolving](../concepts/programming-model) explains the model behind it.

## Where the code goes

An aggregate spans two modules of its context:

| Module | Holds | Read by |
| --- | --- | --- |
| `*-api` | The commands and events, plain data classes | The service, and every peer that sends its commands or reads its events |
| `*-domain` | The root class and its state class | The service only |

The compiler reads the domain module at build time and generates the aggregate's model, its binding and its part of the Manifest. Nothing is scanned at run time.

## Write the commands

A command is a data class of the api module. It holds what the caller asks, never who the caller is: the tenant, owner and space come from the caller, and the expected version from `If-Match`. The aggregate's id comes from the route or from the saga that sends the command, unless the body already names it ([Name the aggregate in the body](#name-the-aggregate-in-the-body)).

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
    @field:NotEmpty @field:Valid val items: List<OrderItem>,
)
```

`@Summary` gives the command a one-line summary: the `title` of its schema in the Manifest and the OpenAPI document. A command that takes no data is a `data object`, such as `ShipOrder`.

A command class has no type parameters. Its body is read by its class alone, at the endpoint and on every hop, so `Wrap<String>` and `Wrap<Money>` would be one command whose body arrives untyped. The build refuses a command function that takes such a class, bare or as `Command<Wrap<String>>`, and a `@MountedCommand` class with type parameters, and asks for a command class per payload type. A generic base class or interface that the command classes extend with its type arguments bound, and a property of a generic type (`List<OrderItem>`), are fine.

### Check its shape

A rule about the command alone, such as a positive quantity, a name that is not blank or an order that has items, is a Jakarta Bean Validation constraint on the command class, with Kotlin's `@field:` target:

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

The gateway checks the constraints of every command it takes before the aggregate decides: a command from a route, from an in-process `CommandClient`, from a saga, from a timer or from another context. A violation is answered `wow.command.invalid` (400), and the problem lists each one with its property path (`items[0].quantity`), its constraint (`positive`, the annotation's name on the wire) and its message. A timer's command it refuses is that timer's rejected command: logged with its violations, never decided, and not retried. A command that already committed and is sent again under its request id once a constraint refuses it, a date that has passed since, is not refused (except for commands relayed to a peer context and sharded schedule jobs): its commit answers it, a duplicate. A nested value is checked when its property is `@field:Valid`, as `SubmitOrder`'s items are. The api module depends on `jakarta.validation:jakarta.validation-api`, and the service needs a Bean Validation provider ([Host on Spring Boot](./spring-boot#what-the-class-path-decides)).

The constraints are part of the command's contract. They are the validation keywords of its schema in the Manifest and the OpenAPI document (`quantity` is `{"type": "integer", "format": "int32", "exclusiveMinimum": 0}`), so a generated client or Swagger UI sees them before it sends. Tightening one, such as raising a minimum, is a breaking change ([The Manifest and Compatibility](./manifest#the-compatibility-check)).

A rule that needs the aggregate's state, the caller, or a cross-field invariant stays in the command function, as a rejection with an error code ([Rejections and Error Codes](./rejections)), like the order's total-quantity guard below.

Whether a command may create its aggregate is part of its class:

| The command class | Is accepted when |
| --- | --- |
| `@CreateAggregate` | The aggregate does not exist yet; otherwise `wow.aggregate.exists` |
| `@AllowCreate` | Whether or not the aggregate exists |
| Neither | The aggregate exists; otherwise `wow.aggregate.not-found` |

Each command is served at `POST /<context>/<aggregate>/{id}/<command>`, the command's name in kebab case, as the Manifest lists its routes: `POST /eshop-ordering/order/{id}/submit-order`. A creating command is also served without `{id}`, and the server gives the aggregate its id. Admission first looks for the aggregate the same request id already created and reuses its id, so a creation sent twice creates one aggregate. An aggregate whose id is its owner's, one per owner, serves every command without `{id}` too, as the caller's own, and generates no id ([One aggregate per owner](./ownership#one-aggregate-per-owner)).

### Document its fields

`@Summary` and `@Description` document a field as they document a class. On a property, `@Summary` is the `title` of the property's schema in the Manifest and `@Description` its `description`; on the class they are the type's. Neither stands in for the other, and one that is left out is absent:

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

The command's schema then holds `"productId": {"type": "string", "title": "Product", "description": "The id of the product whose quantity changes; it is in the basket."}`. The generated TypeScript client writes the two as the property's doc comment, the OpenAPI document carries them in the command's component, and the state view a peer generates from the contract writes a state's as KDoc. A state property's words also reach the query model's descriptor, as the field's `title` and `description`.

The annotations stand on a Kotlin property, declared in the constructor or in the body, or computed, and on its field (`@field:Summary`). When a property omits a summary or description, it inherits the nearest one declared on the matching property or getter in its implemented interfaces and superclasses (concrete class ahead of direct supertypes and superinterfaces, word by word). A property of a named type keeps its own words beside the reference to that type, whose words stay with the type. Wording is no part of the contract: a changed summary or description is no change for the [compatibility check](./manifest#the-compatibility-check) and moves no state's fingerprint.

A service that documented its classes with swagger keeps those words. Where a class or a property carries no `@Summary`, the `title` of an `io.swagger.v3.oas.annotations.media.Schema` on it is read as its summary, and where it carries no `@Description`, the `@Schema`'s `description` as its description. That holds for a property and a type's schema, and for the description of a command, an event and an aggregate in the Manifest, where it stands right behind the `@Description`, ahead of the KDoc. Wow's own annotation wins on the same class or property, and a blank value is no value.

Nothing else of `@Schema` is read: its `name`, `hidden`, `requiredMode`, `nullable`, `type`, `format`, bounds, `defaultValue`, examples and `deprecated` change no schema, whose names, requiredness and shape stay what Jackson writes and the Kotlin type says; no other swagger annotation is read either. On a Kotlin property the annotation is seen as `@get:Schema`, as `@field:Schema`, as a bare `@Schema` on a constructor property (Kotlin puts it on the constructor's parameter, as `@param:Schema`) or on a body property (on its field); a computed property takes `@get:Schema`. `@set:Schema` and `@setparam:Schema` are not seen; `@get:Schema` on an implemented interface or superclass property is inherited when the concrete property does not supply its own. In a library's Java type it is seen on a field, on a getter and on a record's component. Wow needs no swagger artifact for this: a build without one is unchanged.

### Name the aggregate in the body

Some commands already hold their aggregate's id in their business data: a restock names the product whose stock it adds to. `@AggregateId` on that property makes the body name the aggregate, so a sender gives no id beside it:

<!-- sample: fragment -->

```kotlin
@AllowCreate
@Summary("Restock a product")
data class RestockProduct(
    @AggregateId val productId: String,
    @field:Positive val quantity: Int,
)
```

Such a command is served at `POST /<context>/<aggregate>/<command>` alone, without `{id}`, and it acts on the aggregate its body names. A saga sends it with `body.toCommandRequest()` and a client without an id. A command for another context goes to that context's command topic keyed by its aggregate, so the commands of one aggregate keep their order. Admission reads the body before it authorizes the command, so a policy still sees the aggregate, `<aggregate>/<id>`. The aggregate's lifecycle commands keep their routes with `{id}`.

| The property | Holds |
| --- | --- |
| A `String` with a field or a constructor parameter | The id, as the body holds it |
| A computed `String`, `val stockId: String get() = "$warehouseId-$sku"` | The id, computed from the other fields: a sender that sends only those leaves it out, and the service computes it |
| A `String?` of a command that may create its aggregate | The id, or null to leave it to the server, as for any creation that names none; a retry keeps the first one |

Admission checks the id: a blank one is `wow.command.malformed` (400), as is one the [id rule](../reference/http#aggregate-ids) refuses, and so is a request that names another aggregate beside the body, such as a Kotlin client's `wait(body, to = ref)`. A request that names the same one is accepted.

The property is declared by the command class or by an interface it implements. It is public or internal, and it is not `@JsonIgnore`d, since Wow reads the id from the command's body as a node writes it and, a computed one, from the command as Wow's JSON writes it. A stored id is in every sender's body, and so is a write-only one (`@JsonProperty(access = WRITE_ONLY)`), which every node reads from the body, no read answers, and a schedule refuses, as it refuses any write-only value ([The Manifest](./manifest#the-compatibility-check)). A computed one is left out of a body a node writes, which holds what the command's class reads ([JSON Values](../reference/json-values)): the command's ref carries it, and the service computes it from the command. On a Kotlin property the mark goes on the property itself: `@get:AggregateId` does not compile, since the annotation does not apply to a getter, and generating the Manifest fails, naming the command, when neither writes the id, the body a node writes nor Wow's JSON: Jackson decides it, and the build asks both writers with the class loaded, so a `@JsonIgnore` on any of the property's accessors, its setter's included, one inside an annotation that bundles Jackson's, and its name in `@JsonIgnoreProperties` count, and a mark the command sets back with `@JsonIgnore(false)` does not. A computed `val` takes the mark too: a sender that sends only the properties the id is computed from leaves the id out, and the command computes it from them. One property of a command names its aggregate. The compiler refuses it on an `@Unaddressed` or mounted command, whose transformer finds the aggregate, and on an aggregate whose id is its owner's. A `CommandTransformer` that takes such a command stops the service at start.

Wow 10 takes a command's aggregate from its body only by `@AggregateId`, never by a property's name. So the compiler reports a command that has a `String` property named `id` and no `@AggregateId`, where it could name its aggregate, wherever the command is compiled, the context's api module included. The `id` may be stored or computed, the command's own, a superclass's or an interface's, such as a 9.x `Identifier.id`. Because 9.x read that `id` from the command object, the report also covers one Wow's JSON does not write (`@JsonIgnore`) or that is private, and says where the `id` comes from and what keeps the mark off it.

For a command that creates its aggregate (`@CreateAggregate` or `@AllowCreate`) the report is a compile error. Sent without an id, as a saga's `body.toCommandRequest()` sends it, a creation takes a generated id: a new aggregate, whatever its `id` holds. Any other command sent without an id is refused where it is sent, `wow.command.malformed` ("`<command>` needs an aggregate id."): by the gateway, or, for a saga's or a timer's command, by the target's admission, and a saga's `@OnRejected` handler receives the rejection. So for it the report is a warning that says so earlier. If that `id` names the aggregate, mark it `@AggregateId`, as a 9.x command whose body named its aggregate needs; make it a public property Wow's JSON writes first if it is not one. If 9.x bound it from the path, it only repeated the route: remove it and read `command.ref.id` ([What a command body holds](../migrate/source#what-a-command-body-holds)). An `id` that names something else stays, and `@Suppress("UnmarkedAggregateId")` says so: on the command class, or on its command function when the class is compiled in another module, such as the context's api module, whose `@Suppress` does not reach the domain's compilation. On a function the mark is a compile error. A library's Java record used as a command carries it on its component.

### Keep a command internal

Some commands record what the service's own processes found, never what a client asks: the payment gateway's answer, a timer's verdict, a step only a saga takes. `@InternalCommand` on the command class keeps it off the public port:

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

Only the platform sends an internal command: the service's sagas and timers, its in-process `CommandClient`, and another service's call on the internal port, which [`wow.callers.<service>.commands`](../reference/configuration#wow-callers-service) permits as it permits any command ([Call Other Services](./calling-services)). That list narrows only a service it names domain commands for: any other, even one with system commands (`wow.*`) alone listed, may send every domain command, the internal ones included, so what keeps another caller from an internal command is the network around the internal port ([Close the internal port](../operate/security#close-the-internal-port)). The Manifest lists it with `"internal": true` and the routes any command of its kind has, and the internal port serves them on the same paths. The public port does not: a request to `POST /eshop-payment/payment/{id}/confirm-payment` there is answered `404`, the problem of any unknown path, which does not say the command exists. Its OpenAPI document and the clients `wow-generator` generates leave the command out, with the types only it uses. The command authorizer still decides every call the internal port takes.

The `404` keeps a probe from telling an internal command from an unknown path. The Manifest lists the command, marked `"internal": true`, as it lists every command: the internal port serves it to the cluster's services, the sagas' `derives` and the wait chains name the command, and the public port serves it at `GET /wow/manifest` only to a deployment that publishes its contract, with [`wow.http.manifest.enabled: true`](../reference/configuration#wow-http-manifest) (off by default).

The eShop's `ConfirmPayment` and `FailPayment` are internal: the gateway saga records the gateway's answer with them, and a buyer who could send `ConfirmPayment` would pay with no charge. Making a public command internal removes its public routes, a breaking change the compatibility check reports; making an internal command public adds them ([The Manifest and Compatibility](./manifest#the-compatibility-check)). The system commands, the lifecycle commands among them, are never internal.

## Write the root

The root is a class annotated `@AggregateRoot`, built from its state. Its command functions decide: each takes a command and returns what it decided.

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

The compiler finds every non-private function annotated `@OnCommand`, or named `onCommand`. The first parameter is the command; the return value is the decision:

| Returns | Means |
| --- | --- |
| `Decision.events(e1, e2, …)` | These events, appended together as one event stream |
| `Decision.NoOp` | The command is accepted and changes nothing; nothing is written |
| `Decision.reject(code, message)` | The command is refused; nothing is written, and the caller gets the code ([Rejections and Error Codes](./rejections)) |
| An event, or a list of events | These events |
| `Unit`, `null` or an empty list | Nothing changes |

The first parameter names one command class: the kernel finds a command function by the class of the command it reads, which is never a sealed type, an interface or an abstract class, and an open (non-final) concrete class would leave its subclasses unhandled. So a command function that takes a sealed type, an interface, an abstract class or an open (non-final) class, such as `fun onCommand(command: CartCommand)` over a sealed `CartCommand`, fails the build, naming the commands of a sealed type or saying to make the class final. Write a function for each command class; functions that share their code call a private function of the root. A sourcing function may still take a sealed event type, since an event is no route, while its concrete event classes are final too; each command is a route, with its own name and creation. A model written as code holds the rule when it is built: a `decide` or `evolve` of an interface, an abstract class (sealed or not), an open (non-final) class, `Any` or `Command<X>`, an `upgrade` of a class with no `evolve`, and an after hook whose `include` or `exclude` names a class the model decides no command of, fail with an `IllegalArgumentException` naming the class.

A handler belongs to its model, and the compiler binds none elsewhere. A function annotated `@OnCommand`, `@AfterCommand` or `@OnSourcing` that is no member of an aggregate root or of its state fails the build, naming it and the class it belongs in: one at the top level of a file, a local or an extension function, or one of another class, an object or a processor. So does a function annotated `@OnEvent`, `@OnSchedule`, `@OnRejected` or `@OnCommitted` that is no member of a processor; on an aggregate root, the build says it is one and that the function belongs in a `@Projection`, `@Reactor` or `@Saga` class. A function is one handler of its aggregate: one that is two of a command function, an after hook and a sourcing function, by its annotations (its own or those of the function it overrides) or by its name, fails the build, naming the function and both; declare two functions. A non-private function named `onCommand` or `afterCommand` on the state a root is built from, or named `onSourcing` on that root, fails the build too, naming it and the class it belongs in: command functions and after hooks are read on the root alone, sourcing functions on the state alone. A function the right class has as well, as a root that extends its state inherits the state's sourcing functions, is bound there. A function of an abstract or sealed class or of an interface is left to the classes that extend it, which another module may declare, and so is an aggregate's handler in an open class. A processor's handler in an enum is left to nothing: no class extends an enum, so one that declares such a handler fails the build. A processor's handler in an open class is not: a class that is neither final nor abstract and declares one is read as a processor, and without `@Projection`, `@Reactor` or `@Saga` it fails the build. Make it abstract if it is a base of processors, or annotate it if it is a processor itself. A base annotated with a kind is a processor of its own: each event its handlers take is handled by it as well as by each processor that extends it.

A function that returns `Decision` does not tell the compiler which events it can produce, so it lists them in `@OnCommand(produces = [...])`. The Manifest publishes that list. A function whose return type already names its events, such as an event class or a sealed type of them, does not repeat them.

A function that returns `Decision` (or `Any`, or a type parameter) and lists no `produces` compiles, with a warning: its events are not in the Manifest, so the kernel cannot refuse an event it was not meant to produce, and the clients and peers do not know what it commits. List them in `produces`. A function that only rejects or changes nothing has no event to list; `@Suppress("UnlistedEvents")` on it says so and silences the warning. A command function inherited from a library is not warned of in the module that subclasses it: its author lists what it produces.

A return type that is an interface or abstract class, and not sealed, is a compile error. Such a function returns one of several implementations, and the type does not say which ones. List them instead: make the type a sealed interface whose subclasses are the events, return the event classes themselves, or return a `Decision` with `produces`. The same holds for an element type (`List<OrderEvent>`) and for a subclass of a sealed type.

The aggregate is named after the root class in snake case (`Order` is `order`, `ViewPreferences` is `view_preferences`), or by `@Name`. Either way the name is a letter followed by letters, digits, `_` and `-` (`[A-Za-z][A-Za-z0-9_-]*`), the one rule of every name of the model: an aggregate's, a command's, an event's, a processor's and a handler's. A name is a segment of a topic, of a route and of a `Wow-Wait` hop, and the generated contracts take an identifier from it, so the compiler refuses any other at the declaration, whether `@Name` wrote it or the class's own name gave it; a class whose name gives none takes one with `@Name`. Every context reserves `schedule` and `snapshot` (ignoring ASCII case) for its built-in job and snapshot-rebuild aggregates, so the compiler and Manifest merger refuse those names as aggregate names in every context; rename such a root class with `@Name`. An aggregate's name is also a part of the names of its storage, `wow_snapshot__<context>__<aggregate>` and the like, lower-cased with `-` read as `_`. So it holds no two of `_` and `-` in a row, which would read as the `__` that joins the parts, and two aggregates of a context may not fold to one part (`Order-Item` and `order_item`). The compiler refuses both at the declaration, and so does reading a Manifest.

## Read the admitted command

A command function that needs what admission learned about the request takes `Command<X>` instead of `X`:

| Member | Holds |
| --- | --- |
| `body` | The command `X` |
| `ref` | The aggregate: its context, name, tenant and id |
| `scope` | The caller's owner and space, as the aggregate's ownership keeps them: a tenant's aggregate (`Ownership.TENANT`) sees no owner, and one whose id is its owner's takes its id for the owner of a derived command or of one with none |
| `headers` | The request facts the host keeps (`wow.http.request-facts`), such as the calling application |
| `causation`, `operator` | The chain the command belongs to, and whose name it is recorded in |

A feedback form that records the application it was sent from reads the request fact:

<!-- sample: fragment -->

```kotlin
fun onCommand(command: Command<SubmitFeedback>): FeedbackSubmitted =
    FeedbackSubmitted(command.body.text, app = command.headers["app_id"])
```

A function need not check that the caller may reach the aggregate: the kernel does it from the scope, or from the aggregate's access policy ([What the kernel checks](./ownership#what-the-kernel-checks)). An aggregate that exists once per owner, such as a basket, takes its owner's id ([One aggregate per owner](./ownership#one-aggregate-per-owner)).

## Take domain services

The parameters after the command are domain services, or the `DecideScope`. A service becomes a parameter of the generated model, and the host binds it once, when it builds the model: it takes the application's only bean of that type, or its primary one. `@DependencyName("…")` on the parameter takes the bean of that name instead, so two parameters of one type can take two beans.

The order takes its payment policy as a service, and schedules its own cancellation with the `DecideScope` once its stock is confirmed:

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

A service may do I/O. A function that blocks its thread, such as one that calls JDBC, is annotated `@Blocking` and runs on a virtual thread. A function may also be `suspend`, or return a Reactor `Mono`, which needs `wow-reactor` on the class path.

A decide function and its after hooks that do I/O (`suspend`, `@Blocking`, or returning a Reactor type) run at most `wow.executor.decide-timeout` (2 minutes) together, each attempt on its own: a command decided again after a version conflict starts its own. Past it they are ended, and the command is answered `wow.command.decide-timeout` (504) with nothing appended, so the aggregate's next commands run. A `@Blocking` one has its thread interrupted, as a node's stop interrupts it too: a call blocked where an interrupt reaches (a socket's read, a JDBC statement) throws. In the middle of a JDBC transaction the interrupt closes the connection's socket: the statement fails, the transaction is not committed, and the pool discards the connection. It also closes a `FileChannel` the call was using, so an embedded database that keeps its files open that way (H2, say) is closed for every user. A call that does not answer an interrupt or a cancellation (a monitor, `Lock.lock`, code that never suspends) holds the aggregate until it returns. A statement a store stops at its own time limit, a query that runs out of its time (`wow.query.timeout`, in process or from a peer), and a call the function bounds with `withTimeout` that does not answer in time, are answered the same way; a wait that runs out in a command the function sends (`wow.wait.timeout`) is not, since that command may have committed, and fails the command as any failure does (`wow.command.failed`). The answer says that nothing was committed, not that nothing happened: a call the decision made to another system may have been done, so make such a call the same call each time, as a retry after a version conflict needs too ([Rejections and Error Codes](./rejections)). An aggregate type whose decisions legitimately run longer sets its own `wow.aggregates.[<context>.<aggregate>].decide-timeout`, or `0` for none. A decide function with no I/O (a plain function) is not bounded.

### Query the read side

A command function that needs more than its aggregate's state, such as whether an account it refers to exists, takes the node's read API as a service: a `QueryApi`, or a `NodeQueryApi` for trusted reads. Both are in `wow-api` (`me.ahoo.wow.api.read`), so the domain module needs nothing more, and the host gives the model the node's own. When the caller already knows the fact, put it in the command instead (a `CommandTransformer`, or the saga that sends it): a read runs again on every retry after a version conflict, and what it read may change before the events are appended.

Read as the caller the command records, `scope.command.recordedCaller`: the aggregate's tenant, the command's owner and space, and its operator. The read sees what that caller sees, in the tenant and scope the command acts in, also when an operator acts there from another tenant. A command no end user sent, a timer's, a job's or a service's own, records no subject, since its operator's id is one the framework reserves ([Security](../operate/security)): it reads as the anonymous caller in the command's tenant and scope, on a peer too. A read that no policy should restrict takes `trusted()` for the service's own models (below), and the service's own identity, `Caller.ofService`, for a peer's:

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: QueryApi, scope: DecideScope): BookLent {
    queries.of(scope.command.recordedCaller).snapshots<AccountState>().state(command.accountId)
        ?: reject("library.book.no-account", "No account ${command.accountId}.")
    return BookLent(command.accountId)
}
```

The recorded caller has no roles, policies or claims, and is never a service identity. A decision reads the same whether its command was admitted from a request, derived by a saga, taken from a command topic or decided again after a version conflict, and only what the command records is the same in all of them. A read authorizer that reads roles or claims sees none, and one that requires a role refuses the read.

For a read that no policy should restrict, take a `NodeQueryApi` and read with `trusted()`.

::: warning Trusted reads cross tenants
`trusted()` reads every tenant. In a service with several tenants, the function filters by the command's tenant itself, as the sample does.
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

**The read side follows the log.** Snapshots are written after each commit, not with it, so a query in a command function, or in a saga, may not see a write made a moment before, such as an aggregate a saga changed just now. Design for it: where a missing or stale row would refuse the command, let the caller retry that refusal, or have the sender carry the fact the check needs in the command. The aggregate's own state, which the function receives, is always current.

A read that fails fails the command with `wow.command.failed` (500), as any unexpected exception does. That includes a read the read side refuses, and one the code gets wrong, such as a state class no aggregate has: the fault is the code's, not the caller's. In an aggregate spec, give the model factory `memoryQueries { snapshots(...) }` as its `QueryApi` ([Testing](./testing)).

## Ask the kernel for more

The `DecideScope` is what a decision can ask of the kernel besides its events:

| Member | Does |
| --- | --- |
| `command` | The command being decided, as `Command<*>` |
| `now` | The time of the decision on the node's clock, in epoch milliseconds: the commit time its events are recorded at. Compute a deadline or an expiry from it, not from the system clock, so that a test sets it ([Testing](./testing#arrange-and-act)) |
| `ids` | The node's id generators, for an id the decision needs |
| `putResult(key, value)` | Adds a value to what the caller is answered once the events are appended. It is not stored: a repeated request is not answered it again |
| `reject(code, message)` | Rejects the command with a code, optionally with `extensions` for the problem ([Rejections](./rejections#reject-with-a-code)) |
| `reserve(namespace, key)` | Reserves a unique key, such as a user name, for this aggregate; `false` when another aggregate holds it. A `ReservationTenancy` argument widens its scope ([Unique Keys](./unique-keys#reserve-a-key)) |
| `release(namespace, key)` | Releases a key this aggregate holds, once the events are appended; with the `ReservationTenancy` it was reserved with |
| `onAppendFailure { … }` | Undoes an outside act when the events are surely not appended ([below](#undo-an-outside-act)) |
| `attemptKey()` | A key of this attempt alone, which no other attempt or retry takes, new at each call: the key of an outside act this attempt undoes, a Wow call's request id or a third party's idempotency key ([below](#undo-an-outside-act)) |
| `afterAppend { … }` | Runs once the events are appended; a failure is logged, not raised ([below](#undo-an-outside-act)) |
| `schedule(key, rule, command, target)` | Schedules a command, to this aggregate unless `target` names another. It is written with the events, or not at all |
| `cancelSchedule(key)` | Cancels the schedule this aggregate keeps under `key` |

A decision answers the caller with a value it worked out, a quote say, through `putResult`; the caller reads it from the result's `results`, here `{"cost": 4.50}`:

<!-- sample: fragment -->

```kotlin
fun onCommand(command: QuoteShipping, scope: DecideScope): ShippingQuoted {
    val cost = rates.costOf(state.weight, command.destination)
    scope.putResult("cost", cost)
    return ShippingQuoted(command.destination, cost)
}
```

What a command creates is better found by its aggregate id, which a repeated request is answered again. The eShop's checkout answers no order id: the ordering numbers the order it creates (`SO-261031-42`), and a checkout that waits for the order's commit, `committed(eshop-ordering)`, reads the number as that hop's aggregate id ([Sagas](./sagas#call-another-context-synchronously)).

A function that schedules a command declares the command's class in `@OnCommand(schedules = [...])`, as the order does with `CancelOrder::class`: the compiler cannot read the calls in a function's body, and the Manifest lists them by full type name.

## Undo an outside act

A decision may act outside the aggregate before its events are appended: authorize a card, hold a seat in another system, send a command to another context. `onAppendFailure` registers how to undo the act, and the kernel runs it when it knows the events were not appended. An act it undoes is keyed on the attempt, with `attemptKey()`:

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: PayOrder, scope: DecideScope): Decision {
    val authorization = payments.authorize(state.totalAmount, key = scope.attemptKey())
    scope.onAppendFailure { payments.void(authorization) }
    return Decision.events(OrderPaid(authorization.id))
}
```

An outside act is one of two kinds, each keyed its own way:

- **An act that is undone** takes `attemptKey()`, a key no other attempt or retry takes, as above; a Wow call takes it as its request id (`CommandRequest.requestId = scope.attemptKey()`). Once the compensation ran, the next attempt (after a version conflict) or a caller's retry of the request (after a rejection) makes the act again under a new key. Keyed on the command instead, by its `requestId` or by the id a Wow client derives, the next attempt would repeat the request just undone, and a system that answers a repeated key with its first answer would hand back what was undone, the voided authorization.
- **An act that stands** is never undone, and is keyed on the command. A Wow client does so by default: it derives the request id of each command it sends from the deciding command's aggregate type and tenant, its request id and the call's order, so the next attempt sends the same requests, which their targets answer as repeats. The aggregate's id is left out: admission gives a creation that names none a new id each time it handles it, and a caller's retry, a copy its command topic delivers again or a saga's derived creation handled again sends the same requests too ([Rejections](./rejections#remote-calls-in-a-decide-function)). Such a call must be the same call in every attempt. When the next attempt, decided on a newer state, sends another target, command type or body in the same place, the command fails (`wow.command.failed`), naming the call, rather than being answered with the first call's commit. Another node committing between two attempts, a race the caller cannot avoid, then fails the command instead of committing on another call's answer. A call that may change undoes it and takes `attemptKey()`, or carries a business request id of its own (`CommandRequest.requestId`).

The compensation runs when:

- the decision refuses the command, in any of [the three ways](./rejections), or appends nothing (`Decision.NoOp`);
- the decide function throws;
- the append meets a version conflict. Each attempt undoes its own act before the command is decided again on the newer state;
- the store refuses the append, or fails in a way that surely wrote nothing;
- the append finds the request already committed by another attempt.

It does not run when the append's outcome is unknown. The kernel first reads the version the append would have taken. Only when that still cannot tell does it answer `wow.command.unknown`, and then the events may be committed. A command appended together with the aggregate's commands queued before it, behind one whose outcome stays unknown, is answered unknown with it without that read, since the read just failed or found nothing. Nor can it run when the process dies. An act that must not outlive a lost command needs a clean-up of its own besides: an expiry in the outside system, or a reconciliation that reads the log. An act keyed on `attemptKey()` is made again by the retry of such a command, under a new key, while the first stays made until that clean-up.

- **Order.** Compensations run latest first, one after another, and each is awaited, even when the caller has gone away. There is no timeout: a compensation that hangs holds the aggregate's commands, so bound its call.
- **Failure.** A failing compensation does not stop the others. It is logged, or added to the failure it undoes, and the command's answer does not change.
- **Twice.** A command refused, or left unchanged, on a cached state that the log has moved past is decided again, its first attempt compensated first. An act keyed on `attemptKey()` is then done, undone and done again; an act that stands is sent again under the same key and answered as a repeat.
- **Reserved keys.** `reserve` registers its own compensation: the hold this attempt took is given up when the events are surely not appended, while a key the aggregate already held stays held. The keys an attempt reserves and releases travel with its appended events, and the built-in `wow.reservation` subscription confirms and releases them from the log, so an unknown outcome, or a process that dies after the append, loses none. The kernel releases them right after the append as well, so that a released key is free at once. Only a hold that no appended entry names is free to take once it expired, after 30 seconds, for the next reservation of the key: the process died before appending, or between appending and giving up a key its decision had reserved and released again.

In a domain test, `whenConflicted` drives a version conflict against the kernel, and `expectCompensated` and `expectContended` check the undo and contention ([Arrange and act](./testing#arrange-and-act), [Expect](./testing#expect)).

`afterAppend` is the other side: it runs once the events are appended, before the caller is answered, in the order the actions were registered. It does not run on a duplicate, nor on any outcome that appended nothing, nor on a rejection, even one that commits events: the compensations run there instead. A failure is logged, and the events stay committed. Subscriptions may see the commit before the action ends, and a process that dies in between skips it. So it suits work that may be lost, such as warming a cache. Work that must follow every commit belongs in a reactor or a saga, which reads the committed events.

## Write the state

The state class holds a sourcing function for each event, annotated `@OnSourcing` or named `onSourcing`. A sourcing function applies one event: it takes no service and does no I/O.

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

- Every event the aggregate can produce needs a sourcing function, even one that changes nothing.
- A sourcing function that changes the state in place returns nothing. One that returns the state type returns the new state instead, for an immutable state. The kernel drops the value of any other return, so the build refuses a return it would lose: a nullable state, a subclass of the state (the kernel stores a state and reads it back as the state's own class) and a supertype of the state such as an interface it implements. Declare the state type as the return. `Any` and `Any?` stay an in-place change's, as the type of a mutating expression body such as `= attributes.put(key, value)`; a new state returned as `Any` is dropped.
- Give every property a value before the first event. The kernel serializes the state as it is, for snapshots and for the published stream.
- A property in a `val` with no setter reads back into its field from a snapshot, or from a state a query returns: a collection or map the state fills as it goes (`val items = sortedSetOf<String>()`, a `MutableList` or a `MutableMap`) and a value set at construction alike. A computed property, a getter with no field behind it, is written and not read. So hold a collection the state fills in such a `val`, not behind a getter of its own over a private field (`val items: List<Item> get() = lines`): that one is not read back, and the kernel replays the aggregate's log instead of loading its snapshot.
- A state and its events hold no type of Wow's query protocol (`me.ahoo.wow.api.query`: a filter, a sort, a projection, a field). Those are wire types that evolve with Wow, and the build refuses a state or an event that holds one, naming its path: hold a type of your own, such as a list of field names, and build the query from it when it runs. A command or a query holds them freely.
- A state, its root and its events have no type parameters. The log, the snapshots and the Manifest name each one by its class alone, with one name and one schema, so a type argument is lost on the way back: a replayed `Envelope<Money>` would hold a map where the decision held a `Money`. The build refuses, once for each class, a sourcing function that takes such an event (directly, through a sealed type, or as `Envelope<*>`), a handler that takes one, and a state or a root with type parameters, and asks for a class per payload type. A generic base class that the state, the root or the events extend with its type arguments bound (wow-models' `Tree` and `TreeState`), a sealed parent with type parameters whose subclasses have none, and a property of a generic type are fine.
- A command function never changes the state, it only reads it. The test DSL compares the state before and after each decision and fails the test if it changed.
- A member marked `@Access` is one of the aggregate's access attributes, which its access policy compares with the caller's claims ([Declare access attributes](./ownership#declare-access-attributes)).

### Construct the initial state

The generated model builds an aggregate's state, before its first event, with a constructor of the state class of one of four shapes: a Kotlin class's primary one when that is of one, else, of the constructors the generated model can call that are, the one of the fewest arguments. The compiler refuses a state with no constructor of these shapes:

| The constructor | The state is built |
| --- | --- |
| `()` | With no argument. Recommended: the aggregate's id and tenant are in its ref and its event streams, not in its state |
| Parameters that all have default values | With no argument: each parameter keeps its default |
| `(id: String)`, with no default | With the aggregate's id |
| `(id: String, tenantId: String)`, with no default | With the aggregate's id and its tenant |

- The id and the tenant are passed by position, whatever the parameters are named.
- A parameter with a default does not receive the id: `(id: String = "")` is a constructor whose parameters all have defaults, so the state starts with `""`. Give `id` no default for the state to receive it. Take the id only when the domain cannot work without it.
- A constructor of two `String`s that gives only one of them a default, `(id: String, nickname: String = "")`, is of none of these shapes: by position, `nickname` would receive the tenant id. Give both a default. A constructor of two `String`s with no default receives the id and the tenant id, whatever its second parameter is named.
- A root that is its own state, with no state class beside it, is built the same way.

### Read the commit

A sourcing function may take, after its event, the commit the event belongs to: an `EventStream`, with the commit time, the operator, the version and the command's ids, as the log records them. The kernel gives the same commit when it decides and when it replays, from the log or from a snapshot and the streams after it, so a state rebuilt later is the same state. A state that keeps a time reads it from the commit, never from a clock:

<!-- sample: fragment -->

```kotlin
fun onSourcing(event: OrderPaid, commit: EventStream) {
    paidAt = commit.commitTime
    paidBy = commit.operator?.id
}
```

- An immutable state takes it the same way: `fun onSourcing(event: OrderPaid, commit: EventStream): OrderState`.
- Written as code, the model takes it as `evolve<OrderPaid> { event, commit -> … }`, or `evolveTo<OrderPaid> { state, event, commit -> … }`.
- The commit time is the decision's `scope.now`: a deadline the decision computes from it and the time the state reads agree.
- History imported from 9.x keeps each stream's create time and operator as its commit's ([Migrate](../migrate/source#events-and-state)).

### Read no clock

A state reads no clock and no random source, in a property or in a sourcing function. The kernel rebuilds a state from its log on each node, after each restart and from each snapshot, and writes it for snapshots and the published stream: a clock gives each of those a value of its own, so one log gives different states. Time comes from the event or from the commit (`commit.commitTime`, [above](#read-the-commit)); a random value or an id is chosen when deciding (`scope.ids`) and carried by the event. A property computed from the time, an `isExpired` say, belongs to the reader: the state keeps the deadline, and the reader compares it with its own clock.

A spec fails such a read. After each command that commits, once the JVM's clock has moved on, it rebuilds the state from its log and fails the test when the state's JSON is not the one the command left, naming the property ([Testing](./testing#expect)). A read of the clock to the millisecond or finer, or of a random source, fails every run, in a property or in a sourcing function. A read of the date or of a time cut to the minute, and a comparison with a deadline, differ only across their boundary, which a spec almost never crosses: the detekt rule below refuses those. A node checks none of this.

A domain module refuses these calls at build with detekt's `ForbiddenMethodCall` and `ForbiddenImport` rules, in its detekt configuration:

```yaml
style:
  ForbiddenMethodCall:
    active: true
    methods:
      - value: 'java.lang.System.currentTimeMillis'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.lang.System.nanoTime'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Instant.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalDate.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.OffsetDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.ZonedDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.YearMonth.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Year.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Clock.systemUTC'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Clock.systemDefaultZone'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'kotlin.time.Clock.System.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.util.Date.<init>()'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.util.UUID.randomUUID'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'kotlin.uuid.Uuid.Companion.random'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.lang.Math.random'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.util.Random.<init>()'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.util.concurrent.ThreadLocalRandom.current'
        reason: 'A state reads no random source: the event carries the value.'
  ForbiddenImport:
    active: true
    imports:
      - value: 'kotlin.random.Random'
        reason: 'A state reads no random source: the event carries the value.'
```

- `ForbiddenMethodCall` needs type resolution: it runs in `detektMain` (detekt 1.23), and the plain `detekt` task skips it.
- It covers the whole module, command functions included, which take the time from `scope.now` and ids from `scope.ids` alike. A call that is meant takes `@Suppress("ForbiddenMethodCall")`, or `includes` narrows the rule to the state classes' files.
- It sees the module's own calls: a clock read through a helper in another module, or a `Clock` passed in, passes.

## Run code after every command

A function annotated `@AfterCommand`, or named `afterCommand`, runs after the command functions it applies to: those in `include`, all of them when `include` is empty, less those in `exclude`. It sees the state the command function saw, and returns events, which are appended after the command's own in the same stream. It does not run when the command is rejected. It may reject the command itself, as a command function does (`scope.reject(...)`, or a thrown refusal): the command is then rejected, none of its events is written, and the attempt's `onAppendFailure` compensations run. When it fails, the whole command fails and nothing is written.

## Lifecycle commands

Every aggregate also handles four system commands of `me.ahoo.wow.api.lifecycle`: `DeleteAggregate`, `RestoreAggregate`, `TransferOwner` and `TransferSpace`. They change the aggregate's metadata, not its state, and a deleted aggregate refuses every command but `RestoreAggregate`, `CancelSchedule` and those whose function is marked `@OnCommand(onDeleted = true)`. A command that would change nothing is a no-op: restoring an aggregate that is not deleted, transferring it to the owner or space it has. The same holds for a lifecycle event your own function returns: an `AggregateRestored` on an aggregate that is not deleted, or an `AggregateDeleted` on one that is, is left out of the decision and never committed, and a decision left with no event is unchanged, giving up the keys it reserved as any unchanged decision does. `@AggregateRoot(lifecycle = [...])` narrows the list; an empty list enables none. The default list leaves `TransferOwner` out of an aggregate whose owner is fixed: one that belongs to its tenant (`ownership = Ownership.TENANT`) has no owner to transfer, and one whose id is its owner's (`idSource = AggregateIdSource.OWNER`) cannot change it. The compiler refuses `TransferOwner` listed in `lifecycle` there ([Ownership and Access](./ownership)).

## Test it

Test each command function with `aggregateSpec`: given these events, when this command, expect these events and this state. [Test Domain Code](./testing) shows how.

## Next

- [Rejections and Error Codes](./rejections): declare the codes a command is refused with.
- [Write a Saga](./sagas): derive commands from what an aggregate decided.
- [Import from Another System](./importing): create aggregates that already exist elsewhere, at the time they were created there.
