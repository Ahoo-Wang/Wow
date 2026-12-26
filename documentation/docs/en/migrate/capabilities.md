---
title: 9.x Capabilities in V10
description: Feature-by-feature disposition of every user-facing Wow 9.x capability in V10—kept, replaced, dropped, or planned for a later 10.x release.
outline: deep
---

# 9.x Capabilities in V10

Before planning a migration, audit every 9.x capability your service relies on against this matrix so there are no surprises during code rewrite or cut-over. For the end-to-end migration flow and current tool maturity, start with [Migrating from 9.x](./).

Each row shows how a 9.x capability lands in V10:

- **Kept** — available in V10 with the same role.
- **Replaced** — delivered through a cleaner V10 mechanism; the `wow-migrate` Skill rewrites code using it.
- **Dropped** — intentionally removed; the notes explain the V10 pattern to use instead.
- **10.x** — not in 10.0; planned for a later 10.x minor release.

## Commands

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Command gateway: send, wait, execute | Kept | Coroutine-based; results arrive as a flow of command results. |
| Reactor-shaped command gateway | Dropped | Call `CommandClient` from coroutines, or adapt its `stream` flow with `.asFlux()` (`kotlinx-coroutines-reactor`). Handlers may still return `Mono` or `Flux` via `wow-reactor`. |
| Wait stages `SENT`, `PROCESSED`, `SNAPSHOT`, `PROJECTED`, `EVENT_HANDLED`, `SAGA_HANDLED` | Replaced | Three stages—`accepted`, `committed`, and `handled(subscription)`—with `snapshot` as the default, all lowercase on the wire. See [Waiting for outcomes](../concepts/waits). |
| Wait chain tail headers (`Command-Wait-Tail-*`) | Replaced | A multi-hop `Wow-Wait` plan. |
| Waiting across contexts | Kept | Signals go straight to the originating node. |
| Server-sent events for results | Kept | One event per hop reached. |
| Request id idempotency | Kept | Unique per tenant and aggregate type (per partition on MongoDB); reusing an id with another known command type or another aggregate is refused (an unknown name on either side when the names differ during a rolling upgrade with `@Alias` answers `503 wow.command.unknown`). |
| Bloom filter idempotency checker | Replaced | Each cached aggregate keeps its most recent requests derived from the log; storage answers the rest. |
| Command rewriter (`CommandBuilderRewriter`) | Replaced | A command transformer at admission; it may not change command identity. To send commands, inject `CommandClient` as a constructor parameter. To refuse a command (for example, a missing lookup), call `reject(code, message)` with a code declared on the aggregate it is mounted under; any other thrown exception returns 500 ([Reject in a transformer](../guide/rejections#reject-in-a-transformer)). |
| Commands mounted on another aggregate (`@AggregateRoot(commands)`) | Replaced | `@MountedCommand`, and `@Unaddressed` for commands that do not name their aggregate. |
| Command validation (Jakarta Bean Validation) | Replaced | Checked at admission for every command (HTTP, in-process, sagas, timers, other contexts) and answered `wow.command.invalid` (400). Rules that need aggregate state become rejections. |
| `@VoidCommand` | Dropped | Send the command and do not wait past `accepted`. |
| Custom routes (`@CommandRoute`, `@AggregateRoute`) | Dropped | Routes are derived from the Manifest: `POST /{context}/{aggregate}/{id}/{command}` (without `{id}` for creation commands). |
| Command without an HTTP route (`@CommandRoute(enabled = false)`) | Replaced | Platform-only commands use `@InternalCommand` so the public port serves no route while the internal port accepts calls from peers ([Keep a command internal](../guide/aggregates#keep-a-command-internal)). Commands formerly invoked by hand-written user routes stay public on their generated routes, using a transformer or `Wow-Scope` ([Routes, tenancy and ownership](./source#routes-tenancy-and-ownership)). |
| `Command-*` request headers | Replaced | `Wow-Wait`, `Wow-Wait-Timeout`, `Wow-Request-Id`, `If-Match`, `Wow-Scope`, `Wow-Space`. |
| Request header aliases | Dropped | Rewrite headers in your API gateway. |
| Request facts copied from headers | Kept | A configured list of headers, plus authenticated application, remote address, and user agent. |
| Operator of a command | Kept | Recorded with every commit. |
| Global and per-aggregate id generation, CosId | Kept | Also available inside decide via `DecideScope`. |
| `GET /wow/id/global` | Dropped | Removed: no V10 component uses it, and exposing an endpoint that lets any authenticated caller mint global ids is unnecessary. Generate ids in the service via `DecideScope.ids` or `GlobalIdGenerator`. |
| Command batching | Replaced | The partition owner commits in batches. |
| Extra command results (`CommandResultAccessor`) | Replaced | Decide returns extra results through `DecideScope`; they are not stored, so duplicate requests do not receive them. |
| Unique keys across aggregates (`PrepareKey`, `@PreparableKey`) | Replaced | Reserved keys via `DecideScope`, stored beside the log; `migrate-data` imports confirmed 9.x keys. |
| Looking up a `PrepareKey`, its value, or its TTL | Dropped | Keep the key in aggregate state and query by that field. For a TTL, schedule a command whose decision releases the key. |
| Expected version | Kept | `If-Match`; a mismatch answers 412. |
| Command buses: in-memory, local-first, Kafka | Replaced | Partitioned routing over the cluster channel by default; topic routing per aggregate type for durable intake. |
| Redis command bus | Dropped | — |
| Single command endpoint (`/wow/command/send`) | Replaced | One route per command. |
| Command filters and instrumentation | Replaced | An observation port implemented by `wow-observability`. |
| Error code to HTTP status mapping | Kept | Declared with `@ErrorCode` or configured per code. |
| Domain exceptions converted to `ErrorInfo` | Replaced | Decide returns a rejection with a declared error code. |
| Other exceptions converted to `ErrorInfo` (`ErrorInfoConverterFactory`, via `ServiceLoader`) | Replaced | Ordered `ProblemMapper` beans map application-level failures to codes; command failures remain command results ([HTTP API](../reference/http#mapped-failures)). |

## Domain model

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Core annotations | Kept | A smaller, redesigned set in the same package. |
| Event revisions and upgraders (`EventUpgrader`) | Replaced | `@Revision`, `@Upgrade`, and `@Alias`. |
| Dropped events (`DroppedEvent`) | Replaced | Retired events listed on `@AggregateRoot`. |
| Fixed tenant (`@StaticTenantId`) | Replaced | Fixed tenant per aggregate type in host configuration. |
| Fixed aggregate id (`@StaticAggregateId`) | Dropped | — |
| Owner and space policies (`@AggregateOwner`, `@Spaced`) | Replaced | Ownership per aggregate type (`OWNER` or `TENANT`); scope comes from the caller. See [Identity, tenancy and access](../concepts/identity). |
| Aggregate id in the command body (`@AggregateId`) | Kept | The body names the aggregate and the route omits `{id}` so sagas and clients send it without a path id. Computed ids are evaluated by the service. |
| Tenant, owner, and version on command fields (`@TenantId`, `@OwnerId`, `@AggregateVersion`) | Dropped | Tenant and owner come from the caller; expected version comes from `If-Match`. |
| Tags derived from state (`StateAggregateTagsExtractor`) | Replaced | Access attributes: `@Access` members on state ([Declare access attributes](../guide/ownership#declare-access-attributes)). |
| Applying tags (`ApplyResourceTags`) | Replaced | A domain command and event on the aggregate that update `@Access` state fields; data migration maps 9.x tags to them ([Tags and attribute-based access](./source#tags-and-attribute-based-access)). |
| Lifecycle commands: delete, restore, transfer owner or space | Kept | — |
| `@EntityObject`, `@ValueObject`, `@Order`, `Identifier` | Dropped | — |
| `@OnError` | Dropped | Return a rejection from decide (with events when the refusal must be recorded); move compensation into a saga's `@OnRejected` handler. |
| Domain models written in Java | Dropped | Not supported: Kotlin is the language of Wow 10, so rewrite the domain in Kotlin during migration. A Kotlin domain may still reference library Java types in commands, events, or state. |
| Domain services injected into command functions | Kept | Bound once through the generated model factory. |
| Error events (`IgnoreSourcing`) | Replaced | A rejection carrying events (`reject(code, message, events)`), each with a sourcing function (empty if unchanged) and declared in `@OnCommand(produces = […])`; committed together with the rejection ([Rejections](../guide/rejections#reject-with-events)). |
| Aggregate with a separate state class | Kept | — |
| `@AfterCommand`, `@Blocking`, `@CreateAggregate`, `@AllowCreate` | Kept | — |
| Snapshot system fields `eventId`, `snapshotTime`, `eventTime` | Replaced | `firstEventTime`, `lastEventTime`, `operator`, `firstOperator`, and the other V10 snapshot fields. |

## Events and storage

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| MongoDB event store | Kept | First-class log backend alongside PostgreSQL. |
| Redis event and snapshot stores | Dropped | `migrate-data` reads only the 9.x MongoDB store: move Redis data to MongoDB in 9.x first. |
| Elasticsearch event store | Dropped | Elasticsearch receives copies of snapshots and event streams for search; it never holds the log. Move 9.x data to MongoDB before migrating. |
| MongoDB snapshot store | Kept | PostgreSQL as well. |
| Elasticsearch snapshot store | Kept | Elasticsearch as the aggregate's only snapshot store (`snapshot.store`) beside a MongoDB or PostgreSQL log ([As an aggregate's only snapshot store](../operate/elasticsearch#only-snapshot-store)). When commands must not depend on Elasticsearch, keep snapshots on the database with a search copy on Elasticsearch (`query.snapshot.store`); see [the only store, or a copy](../operate/choosing-storage#only-store-or-copy). |
| Snapshot strategy (every *n* versions) | Replaced | Snapshots are written for every version, batched per aggregate. |
| Turning snapshots off for an aggregate | Kept | New in V10. |
| Storage per aggregate (`storage-routing`) | Kept | Named stores selected per aggregate for log and snapshots. |
| Regenerating snapshots, one or in bulk | Kept | Via a system command, plus automatic rebuilds when the state revision rises. |
| Historical state: by version, by time, traced | Kept | `GET …/state?version=`, `?at=`, and `…/state/trace`. |
| Reading one aggregate's event stream | Kept | The `events` query model. |
| Recovering or skipping failed processing | Replaced | Per-aggregate parking and failure ledger, managed through the ops service. |
| Targeted replay of a version range; resending state events in bulk | 10.x | Until then, retry parked aggregates or rebuild a whole subscription. |
| Re-dispatching stored events to one handler (`DomainEventCompensator`) as a backfill | Replaced | An `@OnSchedule` saga job that returns the commands and is run on demand, or a new projection for a read model: a saga or reactor passes over imported history regardless of `start`. See [Processors](./source#processors). |
| Domain and state event buses | Replaced | The log is the bus; other contexts read published streams on Kafka. See [The log is the bus](../concepts/event-log). |
| Creating collections and indexes | Kept | Managed by the stores' DDL setting. |

## Processors and subscriptions

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Sagas, projections, event processors | Replaced | `@Saga`, `@Projection`, and `@Reactor`; each handler function is by default its own subscription with its own checkpoint. Because V10 does not order two separate subscriptions—even for one aggregate—steps that depend on each other belong in one handler or in handlers of one saga that share a subscription ([Order between handlers](../guide/sagas#order-between-handlers)). |
| `@OnStateEvent`, `@OnMessage` | Replaced | `@OnEvent`, taking `StateEvent` or a single typed event of it. |
| Handling another context's events | Kept | Through its published stream. |
| Decoding another context's events into shared classes | Kept | With the peer context's api jar on the classpath. |
| `@Retry`: attempts, backoff, timeout | Replaced | V10's `@Retry` (configurable per subscription), followed by long-horizon retries of parked aggregates. |
| Recoverable and unrecoverable exception classes | Kept | On `@Retry`, plus pluggable failure classifiers. |
| Where a subscription starts | Kept | New in V10: declared on the handler or set in configuration. |
| Periodic jobs in an external scheduler (Simba, `@Scheduled`) | Replaced | `@OnSchedule` saga jobs driven by cron rules with no external lock. Jobs that wait for each command's outcome before sending the next remain outside and call `CommandClient`. See [Scheduled Commands](../guide/scheduling). |
| Processor filters, interceptors, `@Order` | Dropped | — |
| Skipping Kafka messages that do not decode | Replaced | V10 parks the aggregate named by the record's key until an operator skips the entry, and passes over records whose key names none. |
| Reading other aggregates' state or querying in a handler | Replaced | Typed query API, directly available inside handlers. |

## Queries

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Single, list, paged, cursor, count, and aggregation queries | Kept | — |
| Filter expressions, relative time, metadata filters, aggregation windows | Kept | — |
| The `Condition` protocol | Dropped | Replaced by filter expressions; the Skill rewrites conditions. |
| Kotlin query DSL and generated `<State>Properties` | Kept | `sort` and `projection` use `"state".path { }` like `filter` instead of `nested(...)`; `beforeNow` and `afterNow` take `kotlin.time.Duration`. |
| Wow query types stored in events or state (`Condition`, `Sort`, `Projection`) | Dropped | Kernel JSON has no codec for the query protocol, and the build refuses any event or state holding one: store your own type and upgrade 9.x JSON into it. |
| Query schema overrides on the classpath (`META-INF/wow/query-schema`) | Dropped | Schema derives from state classes; move overrides to field annotations on state. Custom-serialized types declare their wire shape in `wow { schemaOverrides }` ([A type written by a custom serializer](../guide/manifest#a-type-written-by-a-custom-serializer)). |
| Implementing or subclassing query types (`IPagedList`) | Dropped | V10 query types are final classes created via factories or the DSL. |
| Query field annotations (`@Sensitive`, `@QueryAlias`, `@QueryReference`, …) | Kept | `@QueryReference` members are now `aggregate` and `context` (formerly `aggregateName` and `contextName`); `@QueryReference("member")` is unchanged. |
| Masking sensitive fields in queries and state reads | Kept | `@Mask`, `@KeepMask`, and custom `@Masking` annotations (deprecated in 9.x) are gone—replace each with `@Sensitive(SensitivityLevel.DISPLAY, mask = …)` rather than deleting it, or the field is served unmasked. Filtering or sorting on a `DISPLAY` field is refused unless `wow.query.sensitivity.display-comparable` is `true` (default `false` in V10, `true` in 9.x). |
| ABAC query policies, CoSec `abac.` attributes | Replaced | Access attributes and access policies ([Write an access policy](../guide/ownership#write-an-access-policy)); `wow.query.abac.*` is refused at startup. |
| Query policy SPI and scopes | Replaced | Scopes are kept. Rules refusing a caller become `ReadAuthorizer` beans; row-narrowing rules become access policies; `QueryPolicy` is Wow's own. |
| Snapshot queries on MongoDB and Elasticsearch | Kept | PostgreSQL as well. |
| Event stream queries and aggregation across aggregates | Kept | One query engine across snapshots, events, and datasets. |
| HTTP query routes (`snapshot/list` and others) | Replaced | `POST /{context}/{aggregate}/{model}/query`, with the query kind in the request body. |
| Streaming a list | Kept | Resumable server-sent events. |
| Query schema routes and refresh | Replaced | `GET` on the query route returns model capabilities; the schema comes from the Manifest. |
| Datasets: catalog, gateway, routes | Kept | — |
| Dataset registration (`dataset-registry`) | Replaced | The analytics catalog platform service. |
| ClickHouse dataset backend | Kept | — |
| Query budgets, bounded counts, cursors | Kept | Plus a per-store query bulkhead. |

## Messaging, BI and external stores

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Kafka transport | Replaced | A sink for published streams, subscriptions to peer streams, command topics, and receipts. |
| Kafka topic prefix and topic management | Kept | — |
| Separate producer and consumer settings | Replaced | One shared `wow.kafka.properties` for both; a setting read by both takes one value. |
| BI sync scripts (`/wow/bi/script`) | Replaced | The ClickHouse sink writes directly to the warehouse with flattened views for datasets. It creates single-node tables; on a cluster, create tables by hand from the published columns ([Run it on a cluster](../operate/clickhouse#run-it-on-a-cluster)). |
| ClickHouse command table (`<ctx>_<agg>_command`) | Dropped | The sink writes commits, not commands. Each commit retains its command id, type, and operator; see [Commands are not written](../operate/clickhouse#commands-are-not-written). |
| Nested expansion of state in BI tables | Replaced | The flat view holds top-level scalars; analytics catalog datasets read nested paths and expand arrays with `unnests`. |
| External consumers of 9.x topics | Dropped | Move each consumer to the V10 published stream at cut-over; there is no 9.x-format sink. |
| External producers on 9.x command topics | Replaced | V10 reads `wow.<context>.commands` and no 9.x command record. Move each producer at cut-over, preferably to the HTTP command route ([Move the external command producers](./cutover#move-the-external-command-producers)). |

## Tenancy and security

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| CoSec integration | Kept | — |
| Tenant and owner route prefixes | Dropped | Identity comes from the caller; callers permitted to act elsewhere send `Wow-Scope`. |
| Propagating the CoSec principal to messages | Replaced | Operator and propagated request facts travel with every command a saga derives. |
| Contexts across tenants | Kept | — |

## Contract, OpenAPI and HTTP

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| `wow-metadata.json` and `/wow/metadata` | Replaced | The Manifest and `GET /wow/manifest`. See [One contract](../concepts/contract). |
| JSON Schema generation | Replaced | Schemas generated at build time from Jackson's own view of the classes. |
| Registering custom Jackson modules | Dropped | Wow's JSON registers a fixed module set so wire format never depends on the host ([JSON Values](../reference/json-values)). For custom value types, use `@JsonSerialize` / `@JsonDeserialize` (or `@JsonValue`) with `wow { schemaOverrides }` ([A type written by a custom serializer](../guide/manifest#a-type-written-by-a-custom-serializer)), or model them as plain data classes or records (for example, amount + currency with `@QueryMoney` instead of Joda Money). |
| OpenAPI document | Kept | Derived from the Manifest; also available as a Gradle task. |
| springdoc integration | Kept | — |
| Error bodies (`ErrorInfo`) | Replaced | `application/problem+json` (RFC 9457) with error code. |

## Observability

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| OpenTelemetry tracing | Kept | Every metric and span is renamed: [Metrics and Spans](./metrics). |
| Metrics | Kept | — |
| Health indicators | Kept | New in V10: Actuator readiness and liveness groups. |

## Testing

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Aggregate tests | Kept | The V10 test DSL (`wow-test`). |
| `fork`, `givenState`, `expectError` by type | Kept | — |
| Saga, projection, and reactor tests | Kept | — |
| Java test API | Dropped | Write tests in Kotlin with the test DSL. |
| `TestValidator` | Dropped | — |
| TCK and Testcontainers fixtures | Kept | One spec per port plus `StoreTck` for a whole store; bus/dispatcher specs are gone, query specs live in `wow-query-tck`, and Redis fixtures are removed. See [From the 9.x TCK](../contribute/backends#from-9x). |
| `wow-mock` | Dropped | — |

## Platform services

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Compensation service | Replaced | The ops service and console over each service's failure ledger. `migrate-data` imports unresolved executions. |
| Long-horizon automatic retries | Kept | — |
| Resume, skip, mark recoverable, apply a retry spec | Kept | Resume is named `retry` in V10. |
| Changing an execution's function; forced prepare | Dropped | — |
| WeCom (WeChat Work) webhook | Kept | Alongside a generic webhook. |
| Console links and templates in notifications | Dropped | Webhook formats are fixed. Point `wow.ops.webhook.format: generic` at your own receiver to add custom links or formatting. |
| Stack traces in the console | Dropped | — |
| Daily trend analysis in the console | Replaced | The console charts parked entries over time by status; it does not show retry success rate or net backlog. |
| Editable boards in the console | Dropped | — |
| View store | Kept | — |
| Dataset registry and analytics service | Replaced | The analytics catalog. |

## Extension modules

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| `wow-models` | Kept | A tree's `Create` command no longer inherits `@NotBlank` on `name`: declare your own constraint or implement `NotBlankNameCapable`. The tree itself rejects blank names with `tree.name-blank`. See [Extensions](../guide/extensions#models-wow-models). |
| `wow-cocache` | Replaced | One shared cache per aggregate type, written by its owning context and read via `StateViewCache`; reader-side index and join caches have no counterpart. |
| `wow-apiclient` | Replaced | Typed command and query clients running in-process for local contexts and over HTTP for peers. See [Between contexts](../concepts/cross-context#typed-clients). |
| CosId | Kept | Via `wow-cosid` on CosId 5 for aggregate ids: segment generators move to CosId 5 configuration, and their state moves with CosId's migration tool. |
| Spring integration and starter features | Replaced | One `wow-spring-boot` host module wiring each backend by classpath. |

## Configuration and operations

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| `wow.*` configuration | Replaced | New keys; any unknown `wow.*` key stops startup and names the offending key. |
| Graceful shutdown | Kept | — |
| Failing fast without a durable store | Kept | — |
| Maven builds | Dropped | V10 requires Gradle for compile-time KSP binding. |
| TypeScript client generator | Kept | Reads the Manifest directly. |

## TypeScript

| 9.x capability | In V10 | Notes |
| --- | --- | --- |
| Command client and waiting over SSE | Kept | — |
| Snapshot, event, dataset, and description clients | Kept | — |
| `Condition` and localized operators | Dropped | — |
| Reading state by owner path | Dropped | Identity comes from the caller. |
| React query hooks (`wow-react`) | Kept | — |
| View engine and view store clients | Kept | — |

## Data migration

| 9.x source | In V10 | Notes |
| --- | --- | --- |
| MongoDB event store: import, follow, compare, snapshots | Kept | See [Migrate the Data](./data). |
| Redis event store | Dropped | Move to MongoDB in 9.x first. |
| Elasticsearch event store | Dropped | Move to MongoDB in 9.x first. |
| `PrepareKey` keys | Kept | Imported as confirmed reservations. |
| Unresolved compensation executions | Kept | Imported as parked aggregates. |
