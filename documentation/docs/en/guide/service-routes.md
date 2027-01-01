---
title: Service Routes
description: Serve an HTTP route of your own code with @ServiceRoute, its parameters, body, answers and refusals, and read what the Manifest, the OpenAPI document and the generated TypeScript client say of it.
outline: deep
---

# Service Routes

Need a screen-tailored read endpoint or a stateless calculation that does not fit a single aggregate command? Annotate a Kotlin `suspend` function with `@ServiceRoute`—and get Manifest registration, caller authentication and scoping, OpenAPI 3.1 docs, deterministic retry propagation for downstream commands, and a generated TypeScript client method with zero controller boilerplate. This page walks through eShop catalog's `Storefront` routes: product listings, category pages, and basket quotes.

## Declare a route

A service route is a `suspend` member function annotated `@ServiceRoute` on a class instantiated by the host:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#listing -->

```kotlin
/** The product [id] as the storefront shows it; none (`204 No Content`) while it is not published. */
@ServiceRoute(method = RouteMethod.GET, path = "listings/{id}")
suspend fun listing(call: RouteCall, id: String): ProductListing? {
    val product = call.queries.snapshots<ProductState>().state(id)?.state ?: return null
    return product.takeIf { it.status == ProductStatus.PUBLISHED }?.listing(id)
}
```

- **Method & path:** `method` is `GET`, `POST`, `PUT`, `PATCH`, or `DELETE`. `path` is relative to the context with no leading slash (lower-kebab words and `{variables}`), mounted at `<METHOD> /<context>/<path>` (here `GET /eshop-catalog/listings/{id}`). Unlike aggregate and schedule job command routes—which allow only `{id}` or no path variable—service routes may declare arbitrary `{variables}` bound to function parameters.
- **Name & errors:** `name` (lowerCamelCase, defaulting to the function name) identifies the route in the Manifest, compatibility checks, and generated client methods. `errors` lists the refusal codes the route may throw ([below](#refusals-and-error-codes)).
- **Module & compile-time checks:** Place routes in the domain module so KSP emits their Manifest schemas and bindings. The compiler rejects non-`suspend` functions, unbound path variables or parameters, multiple bodies, duplicate query-parameter names (`@RouteQuery(name)` disambiguates; query params may share a path variable's name), and unsupported payload types. Duplicate `(name, in)` parameters in hand-edited/older Manifest fragments fail Manifest merge, startup, and `wow-generator`.
- **Reserved path segments & specificity:** Because routes share `/<context>/…` with aggregate commands, queries, and schedule jobs, the first segment cannot match any aggregate name in the context or `schedule` (when the context has schedule jobs), and must be a literal (no `{`, `*`, `?`) in any context with aggregates or schedule jobs (e.g., use `by-kind/{kind}/{id}` instead of `{kind}/{id}` so `DELETE` cannot hit an aggregate). No segment may be `query`, `state`, or start with `wow.`. Manifest merge (`mergeWowManifest`) and startup reject violations. Templates differing only in variable names (`lookup/{id}` vs. `lookup/{key}`) fail merge; overlapping literal/variable routes (`lookup/latest` vs. `lookup/{id}`) merge and match most-specific first left-to-right (literal before variable, regardless of route name—so `items/top/{id}` wins over `items/{category}/latest` for `/<context>/items/top/latest`).

### Give the host its instance

The generated binding invokes the route on a host-provided bean:

<!-- sample: examples/eshop/catalog/catalog-server/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogRoutes.kt#storefront -->

```kotlin
/** The storefront's service routes: their generated binding calls them on this bean. */
@Bean
fun storefront(): Storefront = Storefront()
```

Every host serving that context (including secondary apps and test hosts with the domain module on the class path) must provide this bean—startup fails fast with `MissingDependencyException` if a Manifest route lacks its handler bean or vice versa. Hosts excluding the context (`wow.contexts.include`, `wow.contexts.exclude`) do not build its routes and need no bean.

## Parameters

Parameters bind automatically by role:

| Parameter | Binds to |
| --- | --- |
| Matching a path variable (`{categoryId}`) | That path segment (`String`, `Int`, `Long`, `Double`, `Boolean`, or enum; non-nullable) |
| Annotated `@RouteQuery` | Query parameter of the parameter's name or `@RouteQuery(name)` (same scalar/enum types; nullable = optional, non-nullable = required) |
| `RouteCall` | Call context: authenticated caller, active tenant/scope, request id, scoped `call.queries` / `call.commands`, and `call.freshness` to report [how fresh the answer is](#report-freshness) |
| Single remaining parameter (`POST`, `PUT`, `PATCH`) | Request body ([below](#bodies)) |

Kotlin default parameter values are disallowed at compile time (the binding always supplies every argument); make optional query parameters or JSON-`null` bodies nullable and apply defaults in code (`limit ?: 20`).

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#category -->

```kotlin
/** The published products of [categoryId], cheapest first: [limit] of them, 20 when it is not given. */
@ServiceRoute(
    method = RouteMethod.GET,
    path = "categories/{categoryId}/listings",
    errors = [Refusals.LIMIT_OUT_OF_RANGE],
)
suspend fun categoryListings(call: RouteCall, categoryId: String, @RouteQuery limit: Int?): List<ProductListing> {
    val size = limit ?: DEFAULT_LIMIT
    if (size !in 1..MAX_LIMIT) {
        throw RouteRefusal(Refusals.LIMIT_OUT_OF_RANGE, "A page holds 1 to $MAX_LIMIT products, not $size.")
    }
    val query = listQuery {
        filter {
            ProductStateProperties.STATE__CATEGORY_ID eq categoryId
            ProductStateProperties.STATE__STATUS eq ProductStatus.PUBLISHED
        }
        sort { ProductStateProperties.STATE__PRICE.asc() }
        limit(size)
    }
    return call.queries.snapshots<ProductState>().list(query).map { it.state.listing(it.ref.id) }.toList()
}
```

- **Scoped `call.queries` & `call.commands`:** Always read via `call.queries` and send via `call.commands`—never `CommandClient.of(call.caller)` or `QueryApi.of(call.caller)`—because `call.caller` holds the caller's own tenant/scope while `call.tenantId` and `call.scope` reflect any `Wow-Scope` cross-scope target. Under a cross-tenant `Wow-Scope`, querying a local model fixed to another tenant returns `400 wow.query.malformed` (peer models follow the peer's rules without a target; [#7665](https://github.com/Ahoo-Wang/Wow/issues/7665)). Commands via `call.commands` record `call.caller` as operator acting in `call.tenantId`/`call.scope` ([Who the caller is](../concepts/identity#who-the-caller-is)); explicit `targetScope` overrides only what it specifies, and `call.commands.of(another)` switches to that caller's own tenant/scope.
- **Idempotent command retries under `Wow-Request-Id`:** Commands sent via `call.commands` (or `call.commands.of(another)`) without an explicit `requestId` derive one deterministically from the route, caller, active tenant/scope, `call.requestId`, target aggregate + stable command wire name (first `@Alias`, else current wire name, or system name — so moving or renaming a command class with `@Name` or `@Alias` keeps the same id; for `NamedCommand`, supply an explicit `requestId` if the name string changes across retries), and per-target call order. Re-calling the route with the same `Wow-Request-Id` after a lost response (`retry: 'same-request'`) deduplicates already-committed commands automatically — provided the retry still names the same targets (below). Calls targeting different aggregates can run concurrently; same-type calls to the same aggregate—or id-less/transformer-addressed/creating commands of the same type—rely on call order and should be sent sequentially in a fixed order (otherwise replays hit the wrong commit or `409 wow.command.request-id-reused`). Retries match by command type regardless of body and require the caller to still have write permission. Anonymous callers (no subject) and `user`-mode peer calls get fresh ids because public ports refuse framework-namespace ids—use `service` mode or explicit `requestId`s when deduplication is needed (custom `CommandClient` beans inherit derived ids only when backed by Wow's client; [#8973](https://github.com/Ahoo-Wang/Wow/issues/8973)). The handler itself runs again on a retry, so any side effect outside `call.commands` must be idempotent under `call.requestId`. See [Retry and Idempotency](../reference/retry-and-idempotency).
- **A retry deduplicates only while it names the same targets:** Each request must name the same aggregate as on the first call (or again name none) with the same command type; otherwise the retry derives a new id and commits again on every store ([#10899](https://github.com/Ahoo-Wang/Wow/issues/10899)). Keep retries targeting the same aggregate either by resolving the target from a caller-supplied immutable id (not a mutable query), or by leaving target resolution to a `CommandTransformer` using an [`@Unaddressed`](../reference/annotations#unaddressed) command (in-process or to a peer [over HTTP in service mode](./calling-services); note that Kafka command topics do not run transformers) so admission answers from the original commit within [the transformer's rules](./rejections#reject-in-a-transformer).
- **Malformed inputs:** Unparseable path/query/body values or missing required query parameters return `400 wow.route.malformed` with `violations` naming the parameter (`body` for the body). Where one member of the body does not read, the body's message names its path, with `{key}` in place of every name that its types do not declare (`labels.{key}`), except the unknown property itself; for broken JSON syntax, which has no such member, the message is the fixed one without a path.

## Bodies

On `POST`, `PUT`, or `PATCH`, the one non-path/non-query/non-`RouteCall` parameter is the JSON request body:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#quote -->

```kotlin
/** The price of [request]'s lines, each at its product's price; refused when one is not on the storefront. */
@ServiceRoute(
    method = RouteMethod.POST,
    path = "quotes",
    errors = [Refusals.NOT_ON_SALE, Refusals.QUANTITY_NOT_POSITIVE],
)
suspend fun quote(call: RouteCall, request: QuoteRequest): Quote {
    val products = call.queries.snapshots<ProductState>()
    val lines = request.lines.map { line ->
        if (line.quantity < 1) {
            throw RouteRefusal(
                Refusals.QUANTITY_NOT_POSITIVE,
                "Product [${line.productId}] is quoted ${line.quantity}.",
            )
        }
        val product = products.state(line.productId)?.state?.takeIf { it.status == ProductStatus.PUBLISHED }
            ?: throw RouteRefusal(Refusals.NOT_ON_SALE, "Product [${line.productId}] is not on the storefront.")
        QuotedLine(line.productId, line.quantity, product.price, product.price * line.quantity.toBigDecimal())
    }
    return Quote(lines, lines.fold(BigDecimal.ZERO) { total, line -> total + line.amount })
}
```

- **Supported payload types:** A data/value class (kept in the `*-api` module alongside commands so the Manifest and peers share it) or a `List`/`Set`/`Collection` of one. Maps, scalars, bare `JsonNode`, streams (`Flow`/`Publisher`), and Jackson 2 trees (`com.fasterxml.jackson.databind`) fail compilation (Wow uses Jackson 3; use `tools.jackson.databind.node.ObjectNode` only for pass-through relay routes). Nullable bodies accept JSON `null`; non-null bodies return `400 wow.route.malformed`. See [Schema and Serialization](../reference/schema-and-serialization).
- **Wire checks before invocation:** Bodies follow command JSON parsing ([JSON Values](../reference/json-values)): missing/non-JSON `Content-Type` (`application/json` or `application/*+json`) returns `415`, duplicate or unknown properties return `400 wow.route.malformed`, and non-JSON `Accept` returns `406` (bodyless routes check `Accept` only).

## Answers

| Function return type | HTTP response | Manifest |
| --- | --- | --- |
| Class, or `List`/`Set`/`Collection` of one | `200` with JSON body | `response` schema |
| `Unit` | `204 No Content` | No `response` |
| Nullable type (`ProductListing?`) | `200` with JSON, or `204 No Content` when `null` | `response` schema + `responseOptional: true` |

For example, `listing` returns `204` for unpublished or hidden products, which the generated TypeScript client resolves to `undefined` ([below](#the-generated-typescript-client)).

**Important on masking:** Wow serializes a service route's return value as-is and does **not** automatically mask it by response schema (even if the return type carries `@Sensitive`, which still emits `x-wow-sensitive` in Manifest/OpenAPI). Values read via `call.queries` are already masked for the caller; if your handler constructs data or reads external stores, mask or omit sensitive fields yourself ([Masking and Visibility](../reference/masking-and-visibility)).

### Report how fresh the answer is {#report-freshness}

Pass `call.freshness` to the queries the answer is read from, and the edge tells the caller how fresh that data is:

```kotlin
val queries = call.queries.observing(call.freshness)
```

- **The worst value wins:** The edge keeps the worst freshness reported, by queries run one after another or in parallel (`current` < `unknown` < `rebuilding` < `behind`), and writes it in [`Wow-Freshness`](../reference/http#responses) on the `200` or `204`.
- **No report, no header:** A route that reports nothing answers without `Wow-Freshness`, which says nothing of how fresh its data is. `state()` reads committed state and reports none ([Queries](./queries)). No refusal or failure carries the header, whatever was reported before it.
- **Other reads:** For data read by other means, report a value yourself: `call.freshness.read(ReadFreshness.UNKNOWN)`.

## Refusals and error codes

Throw `RouteRefusal(code, message, extensions)` using full context-level `@ErrorCode` constants:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#refusals -->

```kotlin
/** The codes the storefront refuses a call with: full codes of the context, which its routes list. */
object Refusals {
    @ErrorCode(description = "A page of listings holds 1 to 50 products.", status = 400)
    const val LIMIT_OUT_OF_RANGE = "eshop-catalog.limit-out-of-range"

    @ErrorCode(description = "A quote's product is not published on the storefront.", status = 409)
    const val NOT_ON_SALE = "eshop-catalog.not-on-sale"

    @ErrorCode(description = "A quote's line asks for one or more of its product.", status = 400)
    const val QUANTITY_NOT_POSITIVE = "eshop-catalog.quantity-not-positive"
}
```

- **Full context codes:** Because routes do not belong to an aggregate, declare codes outside any aggregate as `<context>.<code>` ([Declare the codes](./rejections#declare-the-codes)).
- **Declare in `@ServiceRoute(errors)`:** Listed codes appear in the Manifest, OpenAPI, and clients; listing an undeclared code fails Manifest merge. Throwing an unlisted code still returns it (logged once).
- **HTTP problem & relayed errors:** Refusals return an RFC 9457 problem using `@ErrorCode(status)` (default `422`). Uncaught `WowProblemException`s from downstream peer calls pass through with their status, code, and result (`http.<status>` if a gateway answered in the peer's place).

## Who may call it

The edge authenticates the caller, resolves `Wow-Scope`, and evaluates registered `ServiceRouteAuthorizer` beans (first refusal wins). Outside a development profile, and unless CoSec decides the requests, a service with a `@ServiceRoute` registers one or does not start: `ServiceRouteAuthorizer.ALLOW_ALL` where its routes are open to everyone or another gateway decides them ([Say who authorizes](../operate/security#say-who-authorizes)). A node with none asks nobody, so any authenticated caller is allowed. Public-port requests carrying `Wow-Call` return `403 wow.auth.forbidden`. Under CoSec, routes are authorized as `<context>:<route>` ([Where CoSec decides](../operate/security#where-cosec-decides)).

## What the Manifest says

Each context lists its routes under `routes` ([Manifest reference](../reference/manifest#serviceroute)):

| Field | Holds |
| --- | --- |
| `name` | Route name |
| `route` | HTTP method and full path (`GET /eshop-catalog/listings/{id}`) |
| `parameters` | Path and query parameters (`name`, `in`, schema, `required`) |
| `request` | Body schema (omitted when none) |
| `response` | Answer schema (omitted for `Unit`) |
| `responseOptional` | `true` when `null` returns `204` |
| `errors` | Declared refusal codes |
| `description` | Function KDoc |
| `deprecated` | `true` if annotated `@Deprecated` |

Compatibility checks compare routes by name against the baseline ([Compatibility Rules](../reference/compatibility-rules)):

| Change | Classification |
| --- | --- |
| Route added, optional query param added, error code added/removed, response changed from optional to required, parameter widened (e.g., wider numeric type or new enum value) | Additive |
| Route removed, method/path changed, parameter narrowed or made required, required parameter added, query or path parameter renamed, path variables swapped | Breaking |
| Body or response added/removed; body narrowed; response widened | Breaking |
| Response made optional (clients expecting JSON may receive `204`) | Breaking |

## What the OpenAPI document says

`GET /wow/openapi` emits one operation per route ([OpenAPI and springdoc](./openapi)):

- `operationId` is `<context>.<name>` (`eshop-catalog.listing`), tagged by context, with name as summary and KDoc as description.
- Parameters include path/query params plus headers (`Wow-Scope`, `Wow-Request-Id`, and `Wow-Space` / `CoSec-Space-Id`), and a required `requestBody` when applicable.
- Responses include `200` (with schema), `204` (alongside `200` for `responseOptional`, or alone for `Unit`), framework statuses (`400` with `wow.route.malformed` / `wow.request.malformed`, `401`, `403`, `406`, plus `413`/`415` for body routes), and each status in `errors` scoped solely to that route's codes (`422` default). `x-wow-route.errors` also lists the route's codes.
- Every route's `200` and `204` list `Wow-Freshness` as an optional header, since the document cannot tell which routes [report it](#report-freshness); its refusals list none. On query answers and their descriptors (`GET /wow/dataset` excluded) the header is required.

## The generated TypeScript client

`wow-generator` emits `<Context>Routes` in `routes.ts`, exposed as `client.routes` ([Generate Clients](../typescript/generate))—for example, `EshopCatalogRoutes` with `listing(id): Promise<ProductListing | undefined>`, `categoryListings(categoryId, query?)`, and `quote(body)`:

<!-- sample: examples/eshop/web/src/shop/storefront.test.ts#listing -->

```ts
const mug = await catalog.routes.listing("mug");
const draft = await catalog.routes.listing("draft");
```

A `204` response (`draft`) resolves to `undefined`; refusals reject with a `WowProblemError`:

<!-- sample: examples/eshop/web/src/shop/storefront.test.ts#refusal -->

```ts
const refused = catalog.routes.categoryListings("mugs", { limit: 0 });
await expect(refused).rejects.toMatchObject({
  status: 400,
  code: "eshop-catalog.limit-out-of-range",
});
```

`BigDecimal` fields serialize as strings (`ProductListing.price: string`). Every generated method (and `ServiceRoutes.call`) accepts `ServiceRouteOptions` last (including `requestId` for `Wow-Request-Id`). When omitted, the client generates a UUIDv7 (`newRequestId`) and attaches it to errors (`requestIdOf(error)` / `WowProblemError.requestId`), so callers retrying `retry: 'same-request'` pass `{ requestId: requestIdOf(error) }`.

`ServiceRouteOptions.onFreshness` observes the answer's [`Wow-Freshness`](#report-freshness). It is called once per successful answer (`200` or `204`), after the whole answer is read and before the call resolves, with `'unknown'` when the header is absent or unrecognized, and never on a failure:

```ts
await catalog.routes.listing("mug", {
  onFreshness: freshness => {
    if (freshness !== "current") console.warn(`The listing is ${freshness}.`);
  },
});
```

## Test a route

Unit-test routes directly with `routeCall(caller, target, queries, commands, requestId)` from `wow-test`—backed by `memoryQueries` (`wow-test-query`) and `answeringCommandClient { call -> … }` ([Testing](./testing#service-routes)). `routeCall` enforces the same caller, `TargetScope` (`403 wow.auth.forbidden`), and request-id rules as the HTTP edge, and fails fast if a handler invokes an unconfigured dependency:

<!-- sample: examples/eshop/catalog/catalog-domain/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/StorefrontTest.kt#call -->

```kotlin
/** A shopper's call: the anonymous caller's reads, on a query side in memory; it sends no command. */
private val call = routeCall(
    queries = memoryQueries {
        snapshot(model, "mug", created("8.50"), ProductPublished)
        snapshot(model, "cup", created("5.00"), ProductPublished)
        snapshot(model, "bowl", created("7.00"), ProductPublished)
        snapshot(model, "plate", created("3.00", categoryId = "plates"), ProductPublished)
        snapshot(model, "draft", created("1.00"))
        snapshot(model, "old", created("2.00"), ProductPublished, ProductDelisted("Out of season"))
    },
)
```

`StorefrontTest` seeds in-memory snapshots from real domain events to assert every return value and refusal, while `CatalogEndToEndTest` verifies `204`, listings, and `400` problems over HTTP against the running server.
