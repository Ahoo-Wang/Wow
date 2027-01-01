---
title: What the Compiler Generates
description: Model factories, processor handlers, query field constants, binding index, Manifest fragment, and API contract code generated at build time by the Wow KSP compiler.
outline: deep
---

# What the Compiler Generates

::: tip Zero runtime reflection, zero hand-written glue
Instead of scanning the classpath and wiring proxies with reflection at startup, Wow runs a **KSP compiler** at build time. It turns your plain Kotlin domain classes into type-safe model factories, processor bindings, compile-time query constants, peer contracts, and `<State>View` classes — catching misconfigured handlers, invalid query paths, and contract collisions **before your service ever starts**.
:::

All generated files live under `build/generated/ksp/main/`. For the eShop's ordering domain module, KSP produces:

```text
build/generated/ksp/main/
├── kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/
│   ├── EshopOrderingDomainModelProvider.kt    the binding index
│   ├── OrderModel.kt                          fun orderModel(context, paymentPolicy, configure)
│   ├── OrderProcessSagaSubscriptions.kt       fun orderProcessSagaHandlers(services… | dependencies)
│   └── OrderStateProperties.kt                the state's query fields
└── resources/META-INF/
    ├── services/me.ahoo.wow.kernel.ModelProvider
    └── wow/manifest/eshop-ordering/eshop-ordering-domain.json    the Manifest fragment
```

## Model factories

Each `@AggregateRoot` gets a factory function `<root>Model(context, services…, configure)` (e.g. `Order` → `orderModel`) plus a `<Root>Model` object holding `CONTEXT`, `NAME`, and `TYPE`.

- Domain tests call `orderModel(paymentPolicy = PaymentPolicy(30.minutes))` directly — zero Spring setup.
- The Spring Boot host invokes the same factory using your application's beans.

## Processor handlers

Each `@Saga`, `@Projection`, or `@Reactor` gets two functions: `<processor>Handlers(services…)` (named parameters matching constructor arguments, for tests) and `<processor>Handlers(dependencies)` (for the host).

- The compiler uses the class's Kotlin primary constructor (or its sole public / non-private constructor; ambiguous constructors fail the build).
- Every constructor parameter is wired as a host dependency (default values are only for direct calls such as tests).

## Query fields

With `wow-query-api` on the domain module's classpath, each state class gets `<State>Properties` — one `QueryField` constant per queryable path (e.g. `ProductStateProperties.STATE__PRICE` for `state.price`), paired with system constants in `SnapshotProperties` ([Query Snapshots](./queries#write-a-query-in-kotlin)).

- **Plain beans & collections:** KSP descends into plain application bean classes and collection elements (`elementMatch { }`). Using `Sequence` for a class property is a compile error (use `List` or `Set`).
- **Custom query leaves:** if a class or property is written by a custom Jackson serializer as a scalar/opaque value, stop traversal in `build.gradle.kts` with `wow { queryLeaves.add("com.example.Audience") }` or `"com.example.Order#extra"` (any `schemaOverrides` key is automatically a query leaf).
- **Polymorphic shapes:** multi-subtype `@JsonSubTypes` state classes have no generated constants — query those paths by string (`"state.city" eq "Paris"`) or `QueryField.of<String>("state.note")`. So do the fields of an `@JsonUnwrapped` member, which a state holds only under a [declared schema](../reference/schema-and-serialization#shapes-only-a-service-route-may-hold).
- **Schema cross-check:** `generateWowManifestFragment` verifies every generated constant against the compiled state schema and fails if any constant names a path Jackson does not write.

For the full list of KSP bean-traversal, `@JsonIgnore`/`@JsonNaming`/`@JsonAnyGetter` rules, see [Schema Introspection and Serialization Rules](../reference/schema-and-serialization#query-field-stateproperties-generation-and-queryleaves).

## The binding index

Each domain module gets one `ModelProvider` implementation registered via `ServiceLoader`, named after its bounded context and module (e.g. `OrdersDomainModelProvider` for context `orders` in `:domain`, or `EshopOrderingDomainModelProvider` when the module already starts with the context). The host loads every provider on the classpath to discover contexts, fragments, models, and processors — and checks the compiler binding version at startup so jars compiled by an incompatible Wow version fail fast with a rebuild message. You can inspect the provider in domain tests ([Test Domain Code](./testing#what-the-compiler-generated)).

## The Manifest fragment

KSP writes the module's Manifest fragment to `META-INF/wow/manifest/<context>/<module>.json` (putting the bounded context before the project path's segments as directories, e.g. context `orders` in `:domain` → `orders/domain.json`, `:eshop:ordering-domain` → `eshop-ordering/eshop/ordering-domain.json`, so modules of different contexts, or of different project paths within a context, do not collide across monorepo or polyrepo builds; two modules of one context and one project path are still refused at build and at startup). `generateWowManifestFragment` then completes it with compiled JSON Schemas, query metadata, and state fingerprints ([The Manifest and Compatibility](./manifest)).

## The contract code of the api module

When the `*-api` module applies `me.ahoo.wow.api` and declares `wowContract(project(":ordering-domain"))`, the build packages `META-INF/wow/contract.json`, `<Context>Contract`, and `<State>View` classes into the module's **`contract` feature** (published with classifier `contract`).

Declare `contractPackage` and `service` in the domain module's `build.gradle.kts`:

<!-- sample: fragment -->

```kotlin
wow {
    contractPackage = "me.ahoo.wow.example.eshop.ordering.api.order"
    service = "eshop-ordering-service"
}
```

- **`service`** names the hosting service for peer discovery (the host refuses to start under a different `wow.service` / `spring.application.name`).
- **One API module per context:** all command and event classes of a context live in the single `*-api` module declaring `wowContract(...)`.
- **`<Context>Contract`** eliminates hardcoded aggregate names, error codes, query field strings, and wait hops across services:

| Member | Holds |
| --- | --- |
| `NAME` | The context's name |
| `<Aggregate>.QUALIFIED_NAME`, `<Aggregate>.TYPE`, `<Aggregate>.ref(tenant, id)` | `"<context>.<aggregate>"` string (for `@OnEvent(aggregates = […])`), `AggregateType`, and typed ref builder |
| `<Aggregate>.Errors.*`, `Errors.*` | Full aggregate and context-level error codes (`EshopOrderingContract.Order.Errors.WRONG_STATUS`) |
| `<Aggregate>.STATE__*` | State query fields (with `wow-query-api`) |
| `Wait.*` | `ACCEPTED`, `COMMITTED`, `SNAPSHOT`, `QUERYABLE`, and `<PROCESSOR>__<FUNCTION>` hops (matching the TypeScript contract) |

- **Collision checks:** `generateWowContract` fails fast on colliding aggregate/command/error names or case-only file clashes (`CartStateView` vs `CartstateView`, protecting macOS/Windows filesystems); disambiguate with `@Name`.
- **Who sees the `contract` feature:**
  - **Services** and **same-build domain tests** receive it automatically.
  - **Peer modules using `<Context>Contract` or `<State>View`** declare `implementation(wow.contract(project(":eshop-ordering-api")))` (or `wow.contract("com.example:ordering-api:1.0.0")`; Maven builds add the `contract` classifier jar).

## Coverage

Every generated class carries `@WowGenerated` (`me.ahoo.wow.api.annotation`, binary retention) so code-coverage reports measure your domain logic alone:

- **JaCoCo:** automatically skips classes annotated with `*Generated*`; add only `*ModelKt$*` and `*SubscriptionsKt$*` to exclude Kotlin-synthesized lambda/inline classes inside generated file facades.
- **Kover:** exclude by annotation alone (Kover 0.9.8+ also excludes synthesized classes of annotated facades):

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

Replace older brittle name globs (`*ModelProvider`, `*Model`, `*StateProperties`, `*Contract`) with `@WowGenerated` so hand-written classes are never hidden and future generated types are excluded automatically. (Generated state views also carry `@StateView` for runtime aggregate lookup.)
