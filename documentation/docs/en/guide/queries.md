---
title: Query Snapshots
description: Find aggregates by their state with the Kotlin DSL and generated field constants or over HTTP; lists, pages, cursors, counts, aggregations, SSE streams, indexes, and masking.
outline: deep
---

# Query Snapshots

::: tip Skip 90% of custom projections and repositories
In traditional CQRS, every list page, filter form, and count widget forces you to build and maintain a dedicated projection table, JPA repository, and REST endpoint. In Wow, **every aggregate's snapshot is automatically a queryable read model** — supporting filters, sorting, paging, keyset cursors, counts, aggregations, resumable SSE streaming, tenant/access isolation, and field masking out of the box (**Use**). Write a [Projection](./projections) only when you need cross-aggregate joins or a radically different store shape.
:::

This page searches, filters, sorts, streams, and aggregates **current states across aggregates** in Kotlin and over HTTP, declares `@QueryIndex` indexes, and configures semantic annotations and `@Sensitive` masking. (For point reads of one aggregate by ID see [Read State](./reading-state); for committed event history see [Query Event Streams](./event-queries); for full operator grammar and masking invariants see [Query Language](../reference/query-language) and [Masking and Visibility](../reference/masking-and-visibility).)

## Write a query in Kotlin

With `wow-query-api` on the domain module's classpath, the compiler generates `<State>Properties` beside every state class — compile-time-safe `QueryField` constants so renaming a state field breaks queries at compile time instead of silently returning empty results:

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#dsl -->

```kotlin
val query = listQuery {
    filter {
        ProductStateProperties.STATE__CATEGORY_ID eq category
        ProductStateProperties.STATE__STATUS eq ProductStatus.PUBLISHED
        ProductStateProperties.STATE__PRICE gte BigDecimal("5.00")
    }
    sort { ProductStateProperties.STATE__PRICE.asc() }
}
// In process, typed: the node's own queries (NodeQueryApi), as trusted code.
val products = catalog.context.getBean(NodeQueryApi::class.java).trusted().snapshots<ProductState>()
val rows = runBlocking { products.list(query).toList() }
rows.map { it.ref.id }.assert().containsExactly(five, seven)
rows.map { it.state.price }.assert().containsExactly(BigDecimal("5.00"), BigDecimal("7.00"))
```

- **Combinators & paths:** conditions inside `filter { }` combine with `and`; nest `and { }`, `or { }`, `nor { }`, `not { }`, or `"state".path { }`. System fields (`AGGREGATE_ID`, `OWNER_ID`, `VERSION`, `LAST_EVENT_TIME`, `ACCESS`, `access(name)`) come from `SnapshotProperties`.
- **Relative time:** `beforeNow` and `afterNow` compare against server time plus a `kotlin.time.Duration` (e.g. `"state.createdAt".afterNow((-30).minutes)`).
- **Typed vs. projected rows:** `snapshots<ProductState>()` returns `Snapshot<ProductState>` (`ref`, `version`, `scope`, `access`, typed `state`). When projecting a subset of fields, use `dynamic<Map<String, Any?>>()` (or `ObjectNode`).
- **Caller scoping:** call `of(caller)` for user requests; reserve `trusted()` for system jobs ([Read State](./reading-state#in-kotlin)).

## The kinds of query

| Builder | Answers |
| --- | --- |
| `singleQuery { }` | First match, or `null` |
| `listQuery { }` | Up to `limit` matches |
| `pagedQuery { }` | Offset page (`pagination { index(1); size(20) }`) with optional `total(...)` |
| `cursorQuery { }` | Keyset page after a cursor + next cursor (requires `sort`) |
| `countQuery { }` | Match count + whether the count is `exact` |
| `aggregationQuery { }` | Groups & metrics: terms, histograms, date histograms, count, sum, avg, … |

To read large result sets without raising list limits, call `stream(query)`: it reads keyset chunks under the hood and yields a resumable position per row.

## Over HTTP

Every aggregate exposes snapshot queries at `POST /<context>/<aggregate>/snapshot/query` and its capability descriptor (fields, types, supported operators, limits, `ETag` — subject to `ReadAuthorizer`) at `GET` on the same path:

```bash
curl -X POST localhost:8081/eshop-catalog/product/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"paged","filter":{"op":"eq","field":"state.status","value":"PUBLISHED"},
       "sort":[{"field":"state.price","direction":"asc"}],"pagination":{"index":1,"size":20}}'
```

Send `Accept: text/event-stream` on a `list` query to stream rows via SSE (`row` events with resumable `id`, ending with `end`):

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#stream -->

```kotlin
val events = catalog.stream(PRODUCTS, """{"kind":"list","filter":${published(category)}}""", BUYER)
// One row per record, then the end of a resumable stream.
events.map { it.first }.assert().containsExactly("row", "row", "row", "end")
WowJson.mapper.readTree(events.last().second)["reason"].asString().assert().isEqualTo("complete")
val streamed = events.dropLast(1).map { (_, data) -> WowJson.mapper.readTree(data)["aggregateId"].asString() }
streamed.assert().containsExactlyInAnyOrderElementsOf(filed)
```

Streams close cleanly with `{"reason":"complete","resumable":false}` or after `wow.query.stream.max-hold` (30 s) with `{"reason":"hold-expired","resumable":true}`; resume by sending the last `id` as `Last-Event-ID`. A 2xx response with a non-`text/event-stream` content type (e.g. a proxy error page) fails immediately as non-retryable `502 wow.query.failed`. In the Kotlin client, a 2xx query or state body, or a `row` or `end` event, that holds malformed JSON fails immediately as non-retryable `502 wow.query.failed`.

## Who sees what

Query admission enforces authorization and isolation automatically on every query:

- **Default scope:** filters by the caller's tenant, plus `ownerId` (on `Ownership.OWNER` aggregates) and `spaceId` (on all aggregates) whenever the caller carries them. A caller with no owner that is not tenant-level reads only the rows that record no owner ([Who reads it](./ownership#who-reads-it)).
- **Access policy:** replaces the default owner/space filter with the aggregate's `AccessPolicy.read` predicate pushed directly into the store query ([Where a policy applies](./ownership#where-a-policy-applies)).
- **Read authorizers:** `ReadAuthorizer` beans run first to restrict whole models by role (`403 wow.auth.forbidden`).
- **Deleted aggregates:** excluded by default unless the query explicitly asks for `DeletionState.ALL` or `DELETED`.
- **Error codes:** invalid queries → `400 wow.query.invalid` (with `violations`); forbidden caller/`Wow-Scope` → `403 wow.auth.forbidden`; empty `single` → `404 wow.query.not-found`.

## Bounds

Every query runs under explicit budgets (`wow.query.budgets.http.*` and `wow.query.budgets.in-process.*`) so no query silently truncates or overloads a store:

- **Lists:** default 100 rows, max `max-list-size` (1,000). Over HTTP, omitting `limit` caps at 100 and marks `"limited": true`. In Kotlin, omitting `limit` when > 100 rows match fails with `wow.query.invalid` (`size-out-of-range`) — pass an explicit `limit` or use `stream`.
- **Pages & aggregations:** `max-page-size` defaults to 100 (also enforced on `trusted()` in-process queries); aggregations without a limit cap at 100 groups (`wow.query.too-many-groups` if exceeded — add sort + limit).
- **Unbounded system scans:** batch jobs or migrations that genuinely must scan everything use `NodeQueryApi.trusted().unbounded()` (governed by `wow.query.unbounded-timeout`) or `stream`.
- **Timeouts & bulkheads:** timeouts answer `504 wow.query.timeout` (narrow the query); saturated query bulkheads answer `429 wow.query.busy` with `Retry-After`.

## Declare indexes

Annotate frequently filtered or sorted state fields with `@field:QueryIndex` so the backend creates (or validates, per `wow.ddl`) the exact composite indexes at startup:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/ProductState.kt#indexes -->

```kotlin
@field:QueryIndex
var price: BigDecimal = BigDecimal.ZERO
    private set

@field:QueryIndex(with = ["state.status", "state.price"])
var brandId: String? = null
    private set

@field:QueryIndex(with = ["state.status", "state.price"])
var categoryId: String? = null
    private set

@field:QueryIndex(with = ["state.price"])
var status: ProductStatus = ProductStatus.DRAFT
    private set
```

Index keys may reference any snapshot system field (`tenantId`, `aggregateId`, `version`, `ownerId`, `spaceId`, `deleted`, `firstEventTime`, `lastEventTime`, `operator.*`, `firstOperator.*`), any `access.<name>` attribute, or any `state.` path; invalid keys fail the build.

### Sort direction {#index-sort-direction}

Stores scan single-direction indexes both forward and backward, so a leading key needs no direction:

- **Latest first overall:** `@QueryIndex(on = "lastEventTime")` on the state class, or `@field:QueryIndex` on a `Long` epoch-ms field. (Date-string `Instant` fields cannot be ranged/sorted on PostgreSQL or MongoDB — use `Long` epoch ms or Elasticsearch.)
- **Latest first within a fixed equality key:** `@field:QueryIndex(with = ["lastEventTime"])` on `status`.
- **Mixed sort directions over two non-equality keys:** append `desc` on trailing keys in `with`:

```kotlin
@QueryIndex(on = "lastEventTime")
data class OrderState(
    @field:QueryIndex(with = ["lastEventTime"])
    @field:QueryIndex(with = ["lastEventTime desc"])
    val status: OrderStatus,
)
```

## Describe what types cannot

Annotations in `me.ahoo.wow.api.query.annotation` enrich the Manifest and query engine with semantics a Kotlin type alone cannot express:

| Annotation | Declares |
| --- | --- |
| `@QueryTemporal` | Epoch integer unit or fixed-width sortable date string pattern (`yyyy-MM-dd HH:mm:ss`; non-lexicographic patterns compare by equality only) |
| `@QueryDecimal`, `@QueryMoney` | Fixed-point decimal or money amount with currency |
| `@QueryDuration` | Duration counted in a unit |
| `@QueryReference` | Reference to another aggregate's ID |
| `@QueryAlias` | Alternate input-only query paths (e.g. pre-rename path; full `state.…` or `events.…` path; renaming the field itself still breaks readers) |
| `@QueryText` | Full-text searchable prose ([Elasticsearch](../operate/elasticsearch#full-text-search)) |
| `@Sensitive` | Masked string (`DISPLAY` or `CONFIDENTIAL`): neither compares by default (`wow.query.sensitivity.display-comparable: true` opts `DISPLAY` in; `CONFIDENTIAL` never compares and purely confidential arrays/maps fold to `[]`/`{}`) |

Declare `@Sensitive` once on a state field or a string `value class` (`@Sensitive value class PhoneNumber(val value: String)`), and Wow enforces masking automatically across snapshot queries, state reads, event queries, traces, published streams, CoCache views, ClickHouse datasets, and AI tools.

### Read a `DISPLAY` value raw {#read-a-display-value-raw}

When internal service code legitimately needs a raw `DISPLAY` value (such as sending an SMS), opt in explicitly with `revealed()` — audited separately as `revealedFields`:

<!-- sample: fragment -->

```kotlin
val customer = queries.trusted().revealed().snapshots<CustomerState>().state(ref) ?: return
sms.send(customer.state.phone, text)
```

- Works on `NodeQueryApi.trusted().revealed()` and subscription handlers' `context.queries.revealed()` (combinable with `unbounded()`, across snapshots, history, traces, datasets, and internal-port peer calls via `Wow-Reveal`).
- Never reveals `CONFIDENTIAL` values or `of(caller)` queries. Never return `revealed()` results to an end user.

### A secret a service reads back {#a-secret-a-service-reads-back}

`CONFIDENTIAL` values are never returned raw by any query or stream (raw values exist only in the aggregate's in-memory state during `onCommand` and in a subscription's `StateEvent`). For secrets the service must read back (such as third-party API keys), keep a lookup key in the state and store the secret in configuration or a secrets manager (or store ciphertext in a non-`@Sensitive` field).

### Where masking stops {#where-masking-stops}

`@Sensitive` governs **reads and published streams** — it is not encryption at rest. The underlying event log, snapshot store, ClickHouse/Elasticsearch raw tables, custom `SinkProvider`s, command topics/timers, node logs (the messages of your own exceptions; [what they hold](./failures)), and application-authored outputs (`@ServiceRoute` custom objects, `putResult`, rejection/validation messages) still hold raw values and rely on their own storage/access boundaries.

Reads, published streams, and CoCache views also emit only what the node's schema declares (closed-object trimming) and strip `writeOnly` properties. For the complete boundary table, schema-walking rules, `writeOnly` constraints, recursive/`@JsonAnyGetter` restrictions, sensitive value-type rules, and rolling-upgrade behavior, see [Masking, Visibility, and Access Attribute Rules](../reference/masking-and-visibility).

### Annotations a property inherits

Properties automatically inherit `@Sensitive` and all `@Query*` annotations from overridden interface getters and superclass properties at any depth. `@Sensitive` can only be kept or tightened (`DISPLAY` → `CONFIDENTIAL`, never loosened). Conflicting inherited `@Query*` annotations fail the build until disambiguated on the overriding property.

## On which stores

Snapshot queries run directly on PostgreSQL and MongoDB, on Elasticsearch when a type's snapshots are indexed there, and in memory on the memory backend for local dev and tests (`wow.query.memory.enabled: false` turns memory queries off, answering `404`).

## Observing read freshness

Every query handle (`Queries`, `SubscriptionQueries`, `TrustedQueries`) exposes `observing(FreshnessListener)` to observe the `ReadFreshness` (`CURRENT`, `REBUILDING`, `BEHIND`, `UNKNOWN`) of each successful answer—both in-process and over HTTP (`Wow-Freshness`). Failed queries and committed `state()` reads never invoke the listener; chained `observing(...)` calls run in registration order. For header semantics and cross-origin CORS exposure (`Access-Control-Expose-Headers: Wow-Freshness`), see [HTTP Reference](../reference/http).

A `stream` reports before its first row, and again before the next row when it resumes from an answer whose freshness is worse than any reported so far (`current` < `unknown` < `rebuilding` < `behind`). An answer the stream completes in without a row is reported as it completes (on resume, only when it is worse than any reported so far); an answer that breaks off without a row is not reported.
