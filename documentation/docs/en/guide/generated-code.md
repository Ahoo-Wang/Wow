---
title: What the Compiler Generates
description: The model factories, processor handlers, query field constants, binding index and Manifest fragment the compiler writes for a domain module, and the contract code it writes for its api module.
outline: deep
---

# What the Compiler Generates

The Wow compiler is a KSP processor. It reads a domain module's annotated classes at build time and writes Kotlin sources and resources beside them, in `build/generated/ksp/main/`. Nothing is found by scanning or reflection when the service runs: the host loads what the compiler wrote. A model the compiler cannot bind fails the build with a message that names the function and the rule. This page lists what it writes and where each part is used.

For the eShop's ordering domain module, the compiler writes, among others:

```text
build/generated/ksp/main/
├── kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/
│   ├── EshopOrderingDomainModelProvider.kt    the binding index
│   ├── OrderModel.kt                          fun orderModel(context, paymentPolicy, configure)
│   ├── OrderProcessSagaSubscriptions.kt       fun orderProcessSagaHandlers(services… | dependencies)
│   └── OrderStateProperties.kt                the state's query fields
└── resources/META-INF/
    ├── services/me.ahoo.wow.kernel.ModelProvider
    └── wow/manifest/eshop-ordering-domain.json    the Manifest fragment
```

## Model factories

Each aggregate root gets a function named after it, `<root>Model` with a lower-case first letter: `Order` gives `orderModel`. Its parameters are the context, which defaults to the module's, then one per domain service the command functions take, then an optional `configure` block on the model builder. A test builds the model with it directly: `orderModel(paymentPolicy = PaymentPolicy(30.minutes))`. The host passes the services from the application's beans. Beside it, `<Root>Model` (`OrderModel`) holds the aggregate's `CONTEXT`, `NAME` and `TYPE`, for the domain module, which does not see its own contract.

## Processor handlers

Each `@Saga`, `@Projection` or `@Reactor` class gets `<processor>Handlers(services…)`, which takes its constructor's services as named parameters, and `<processor>Handlers(dependencies)`, which finds them in the host's `Dependencies`: `OrderProcessSaga` gives `orderProcessSagaHandlers`. Each builds the processor once and returns one binding per handler, named `<processor>.<function>`, with the saga's `@OnRejected` and `@OnCommitted` handlers attached. The processor is built with the constructor its source determines: its Kotlin primary constructor, else its only public constructor, else its only non-private one; the build refuses a processor whose source determines none of these, such as one with two public constructors and no primary one. Every parameter of that constructor is a service the host gives, one with a default value included: the default serves only code that constructs the processor itself, such as a test. A processor test passes its fakes as the services (`orderSummaryProjectionHandlers(summaries = …)`, [Test Domain Code](./testing)); a missing dependency names the processor or model it was building.

## Query fields

With `wow-query-api` on the module's class path, each state gets `<State>Properties`: one `QueryField` constant per path a snapshot query can name, such as `ProductStateProperties.STATE__PRICE` for `state.price`, beside the system fields of `SnapshotProperties` ([Query Snapshots](./queries#write-a-query-in-kotlin)). The compiler reads the classes before they exist, so a path continues only into a class it can tell Jackson writes as a plain bean, and everywhere else ends at the property, which keeps its own constant: a missing constant costs a query its typed name, and the path's text still works, where a constant naming a path Jackson does not write would stop the build. A plain bean is a class or a plain interface of the application, not an enum, an object, an abstract, sealed or value class, a sealed interface, or a type that lists two or more subtypes (`@JsonSubTypes` on it), which the state's schema describes as the alternatives of those classes ([The Manifest and Compatibility](./manifest#a-type-written-by-a-custom-serializer)). None of its supertypes is one Jackson writes otherwise, decided by the type and not by its package: a collection, a map, text (a `CharSequence`), a number, a date, or a Jackson tree (a `JsonNode` such as an `ObjectNode`, or a class extending one, which Jackson writes as the JSON it holds). And no annotation on it, on a supertype or on a member, bundled in another (`@JacksonAnnotationsInside`) or not, is one the compiler does not read, such as a `@JsonValue`, a `@JsonFormat` or a `@JsonSerialize` on the class, or a type id that wraps its properties. A plain interface or an open class that lists one subtype is described as that class alone, so its property gets the constants of the type's own properties. A property holding elements in any collection shape, a list, a set, a `SortedSet`, a `Deque`, an array or a declared `Iterable`, gets its elements' fields too, named inside its `elementMatch { }`, unless an annotation writes the collection otherwise. A property whose own annotations change how its value is written (a `@JsonFormat`, a `@JsonSerialize`, a type id, a `@JsonIdentityReference`) gets its constant and none below it; one they hide or rename in a way the compiler cannot tell (`@JsonUnwrapped`, a name on its setter, a Java bean's `setCity` included, or on a constructor parameter Jackson may or may not link to it: another constructor's, a factory's, a subclass's, or a superclass's marked `@param:` where a subclass is written, `@get:JvmName`, `@get:JvmSynthetic`, `@get:java.beans.Transient`), one Jackson reads and does not write (`@JsonProperty(access = WRITE_ONLY)`, on the setter too, which generating the Manifest refuses on a state, since its snapshot would not hold it: [The Manifest](./manifest)), or of a type marked `@JsonIgnoreType`, gets none, as a property whose field is transient (`@Transient`, Java's `transient`) does not either. A `Sequence` of a class is a compile error naming the property: Jackson reads its elements back as maps, so hold them in a `List` or a `Set`.

When the compiler takes for a plain bean a class that Jackson writes otherwise (by a module's serializer, say), name it a query leaf in the module's build, by its binary name, or a property of it as `schemaOverrides` keys one. Its paths then end there, and nothing Wow's JSON writes or reads changes: `wow { queryLeaves.add("com.example.Audience") }`, or `queryLeaves.add("com.example.Order#extra")`. A class or a property whose schema the module declares in `wow { schemaOverrides }` is a query leaf too.

Two shapes have no constant that any setting brings back, since the compiler cannot tell the paths Jackson writes for them. A property marked `@JsonUnwrapped` has none, nor do the properties of its class, which Jackson writes among its owner's under names of their own; and a state class that lists two or more subtypes (`@JsonSubTypes`) has no constant at all, its schema being the alternatives of those classes. A query names such a path by its text: `"state.city" eq "Paris"` for the `city` of an unwrapped address, or a constant of your own, `QueryField.of<String>("state.note")`.

The constants follow Jackson's marks as the compiler reads them: a `@JsonIgnore` on the property, its getter or its setter (a setter's only where no accessor carries a mark Jackson takes its name from, such as `@JsonProperty`, `@JsonGetter`, `@JsonFormat` or `@JsonSerialize`, as Jackson then drops the setter alone), or inside an annotation that bundles it (`@JacksonAnnotationsInside`), the nearest along the declarations a property overrides (so `@JsonIgnore(false)` sets an inherited one back), and the `@JsonIgnoreProperties` and `@JsonNaming` of the class, else of its nearest supertype in the order Jackson finds them, its interfaces, depth first, before its superclass. Generating the Manifest, with the classes loaded, holds them to the state's schema, which is what Jackson writes: a constant whose path the schema lacks fails the build, since every query naming it is refused. The failure names the state, the constant, the path and why Wow's JSON writes no such path, with the change that fits that cause and what it does to the JSON: a query leaf for a class it writes as no object of its properties, and one at the property (`<class>#<property>`) for a property written by a serializer of its own; the name it writes for a renamed property; for a property it does not write, to have Wow's JSON write it where Jackson reads it, since a state's snapshot holds no other value, and `@JsonIgnore` where Jackson does not read it, where the compiler reads the mark, in the class that declares the property; and, for a name that none of a class's members goes by, a query leaf for the class. A remedy names a class by its binary name, as `queryLeaves` keys it, a nested class's `$` written `\$`, as a Kotlin or Groovy build script's string reads it. The property an any-getter takes the place of gets no constant where the compiler reads `@JsonAnyGetter` as Jackson does: on the property's getter or field, on a Java bean getter, or on a function named as the property, directly, on a declaration it overrides, or inside a bundle; a rarer shape (a field and a method any-getter in one class, a property redeclared over a superclass's marked field, a renamed field that is its own accessor, a member overriding two supertypes' declarations whose mark is on the one the compiler does not follow, a direct disabled mark beside a bundle) either fails the build, naming the any-getter as the cause, or builds without the constant of a property Jackson writes, so put `@JsonAnyGetter` directly on the property's getter (`@get:JsonAnyGetter`), or on a function named as no property. A path the schema holds and no constant names, left out by what the compiler cannot read (a mix-in, a mapper's naming strategy), still builds, and a query names it by its text: `"state.code" eq "c-1"`, or `QueryField.of<String>("state.code")`.

## The binding index

Each module gets one class implementing `ModelProvider`, registered for `ServiceLoader`, named after the module: `eshop-ordering-domain` gives `EshopOrderingDomainModelProvider`. It names the module's context and fragment, builds its models and its processors from `Dependencies`, and the host loads every one on its class path. It also records the binding it was generated for: a module built by a compiler of another Wow version is refused at startup, with a message that says to rebuild it, instead of failing on its first command. A test can load it to check what the module builds ([Test Domain Code](./testing#what-the-compiler-generated)).

## The Manifest fragment

The compiler writes the module's part of the service's contract to `META-INF/wow/manifest/<module>.json`, named by the module's project path with its segments as directories (`:eshop:ordering-domain` writes `eshop/ordering-domain.json`, `:eshop-ordering-domain` `eshop-ordering-domain.json`, the root project `.root.json`), so two projects never share one: the context, its aggregates with their commands, events, lifecycle commands, query models and schedules, its subscriptions with what each derives, schedules and calls, its published streams and its error codes. Its type schemas are references until the Gradle plugin completes them with the JSON Schemas Jackson's rules give, the query keywords included. [The Manifest and Compatibility](./manifest) covers what happens to it next.

## The contract code of the api module

The api module declares its domain module, `wowContract(project(":ordering-domain"))` under the plugin `me.ahoo.wow.api`, and the plugins select from the fragment what a peer needs, the commands, events, state schemas and errors of each context, as `META-INF/wow/contract.json`, the api module's contract. The contract also names the service that hosts the contexts, as the domain module's build declares it:

<!-- sample: fragment -->

```kotlin
wow {
    contractPackage = "me.ahoo.wow.example.eshop.ordering.api.order"
    service = "eshop-ordering-service"
}
```

A peer that depends on the api module finds the service by that name, and the service refuses to start under any other service name (`wow.service`, falling back to `spring.application.name` only when `wow.service` is not set): a service whose application name has to differ sets `wow.service`. The service's own Manifest takes its name from the contracts of the contexts it hosts, so the server module that hosts them does not repeat it; contracts that name different services fail its build, and with none it is named after the server's project path. The eShop's domain modules declare it the same way, as the ordering's `wow { service = "eshop-ordering-service" }` does.

An api module also compiles `<Context>Contract` from it, such as `EshopOrderingContract`, in the package the domain module's `contractPackage` names. Other services import it from there, so the package is the build's to declare, never derived from where the classes happen to be: it stays where it is whatever aggregates the context gains. A domain module with a context and no `contractPackage` fails `generateWowContract`, which prints the line to add, with the package the context's command and event classes share today. A segment that is a Kotlin keyword (`object`, `in`, `fun`, …) is quoted in the generated code. A `<State>View` is in the package its aggregate's command and event classes share, else in `contractPackage`.

A context's command and event classes are all in one api module, the one that declares its domain module in `wowContract`. A context whose classes are in another project of the domain module's class path, one that applies no `me.ahoo.wow.api` or does not declare the domain module, fails `generateWowContract`, which names the project and the lines to add to its build. A context whose classes are split between api modules fails the assembly of the contract, naming the classes that are not in the module: no peer would see a context whose contract no api module carries. So an api module that holds part of a context moves those classes to the one that carries it.


| Member | Holds |
| --- | --- |
| `NAME` | The context's name |
| `<Aggregate>.TYPE`, `<Aggregate>.ref(tenant, id)` | The aggregate's type, and a ref to one of its aggregates |
| `<Aggregate>.Errors.*` | Its error codes, by their full names |
| `<Aggregate>.STATE__*` | The query fields of its state, with `wow-query-api` |
| `Wait.*` | The hops of a wait chain in the context: `ACCEPTED`, `COMMITTED`, `SNAPSHOT`, `QUERYABLE`, and one per subscription its contract lists that handles a commit (not a saga's `@OnRejected` handler alone, whose rejection ended the wait), `<PROCESSOR>__<FUNCTION>` (`ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED`); the TypeScript generator's `<Context>Contract.Wait` gives the same hops |

A peer writes no path, name or code by hand: `EshopOrderingContract.Order.ref(tenant, id)` addresses an order, and `EshopOrderingContract.Order.Errors.WRONG_STATUS` compares a rejection ([Call Other Services](./calling-services), [Rejections and Error Codes](./rejections#what-the-caller-receives)). An aggregate's object is its name in Pascal case, and a name the context's object declares itself, `NAME`, `Errors` (the codes the context shares) or `Wait` (its hops), takes `Aggregate`: an aggregate `errors` is `ErrorsAggregate` and `wait` is `WaitAggregate`, as in the TypeScript contract. Two aggregates of a context whose names give one object, `order-item` and `order_item`, or two commands of an aggregate whose names give one constant of `<Aggregate>.Commands`, `PlaceOrder` and `place-order`, fail `generateWowContract`, which names both and what they share: name one of them otherwise with `@Name`. So do two error codes whose names give one constant of an `Errors`, `invalid-item` and `invalid_item`: give one of them another code. And so do two aggregates whose objects are apart only by case, `orderItem` and `orderitem` (`OrderItem`, `Orderitem`), an aggregate whose object is apart only by case from the contract's own `Wait` or `Errors`, and two state views whose files are (`CartStateView`, `CartstateView`): each is a class file, and a file system that folds case, macOS's and Windows's by default, keeps one of the two. Two generated files of exactly one path and different contents, such as the views of two contexts that share a contract package and each have an `OrderState`, fail it as well, naming the path and both states: the second would replace the first. The TypeScript generator refuses the same pairs of aggregates and of codes, and by case the aggregates and contexts whose directories are their names.

The contract and this code are the api module's feature `contract`, published within the module as the jar of classifier `contract`; the module's own jar holds its types alone, so every module compiles against the types without waiting for any domain, the api's own domain module among them. The feature's capability is `<group>:<project name>-contract`, which a module of the same build asks for, and also `<group>:<artifactId>-contract` when the module is published under another name, which a build asking by coordinates asks for. Who sees the contract:

- **A service** sees the contract of every api module it reaches, its own api's included, without a line.
- **A domain module's tests** see those of the build's api modules, their own api's included: most use its `<Context>Contract`. A peer published from another repository is asked for: `testImplementation(wow.contract(...))`.
- **Code that uses another context's generated code** asks for it: `implementation(wow.contract(project(":eshop-ordering-api")))`, `wow.contract("com.example:ordering-api:1.0.0")` or `wow.contract(libs.ordering.api)`. A module without a Wow plugin writes `implementation(project(":eshop-ordering-api")) { capabilities { requireFeature("contract") } }`; a Maven build adds the module's jar of classifier `contract`, of the same version.

## Coverage

Every class the compiler and the contract plugins generate carries `@WowGenerated` (`me.ahoo.wow.api.annotation`, in `wow-annotations`, which `wow-api` brings): the model, access and query-field objects, the binding index, the object of each service route, the `<Context>Contract` and each object nested in it, the `<State>View` and each class it copies, and the file facades of the generated functions (`<Root>ModelKt`, `<Processor>SubscriptionsKt`). Its retention is binary: it is in the class files and needs nothing at run time. A coverage tool excludes generated code by it, not by names that also catch your own classes:

- **JaCoCo** skips a class annotated with anything of class or runtime retention whose simple name contains `Generated`, with no configuration. It judges each class file by its own annotations. The classes the Kotlin compiler synthesizes inside the generated functions, for their suspending lambdas and the copies of inline functions, carry none, so exclude those of the two facades by name: `*ModelKt$*` and `*SubscriptionsKt$*`. No hand-written class has those names.
- **Kover** excludes it with `annotatedBy`:

```kotlin
kover {
    reports {
        filters {
            excludes {
                annotatedBy("me.ahoo.wow.api.annotation.WowGenerated")
            }
        }
    }
}
```

  Observed with Kover 0.9.8: the filter also leaves out the synthetic classes of an annotated facade, so no name pattern is needed.

If an existing build still excludes Wow-generated classes with brittle name globs (`*ModelProvider`, `*Model`, `*ModelKt*`, `*SubscriptionsKt*`, `*StateProperties`, `*Contract`), replace them with `annotatedBy("me.ahoo.wow.api.annotation.WowGenerated")` in Kover (and keep only `*ModelKt$*` and `*SubscriptionsKt$*` in JaCoCo). Annotation-based exclusion avoids hiding hand-written classes whose names match a suffix and automatically covers new generated types added in future Wow releases.

`@StateView` on a generated view is another thing: the read side finds the aggregate type by it, and a hand-written view carries it too. A generated view carries both.
