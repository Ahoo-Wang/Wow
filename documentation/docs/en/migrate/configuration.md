---
title: Configuration Keys
description: Complete 9.x-to-V10 map of `wow.*` configuration keys, startup fail-fast behavior for unknown keys, and which key groups were removed.
---

# Configuration Keys

V10 keeps its settings under `wow.*`, but most 9.x keys are renamed or removed as the underlying machinery changes. Map every key your 9.x service sets using the tables below (the `wow-migrate` Skill handles this alongside source rewrites), and refer to [Configuration Keys](../reference/configuration) for the generated V10 catalog or [Configure a Service](../operate/configuration) for task-oriented examples.

Three rules to keep in mind before editing `application.yml`:

- **Fail-fast on unknown `wow.*` keys.** Any unmapped 9.x `wow.*` key in YAML/properties stops the service at startup, naming the offending key and pointing here.
- **Check `WOW_*` environment variables manually.** An environment variable is rejected only when the first segment after `WOW_` matches a V10 top-level group; legacy groups such as `WOW_EVENTSOURCING_*` are silently ignored, so audit deployment manifests and Helm values yourself.
- **Keys unchanged in name and meaning.** `wow.kafka.bootstrap-servers`, `wow.kafka.properties`, and `wow.query.sensitivity.display-comparable` (whose default was `true` in 9.x and is `false` in V10; set it to `true` explicitly to keep 9.x behaviour) carry over as-is.

## The service and its node

| 9.x | V10 |
| --- | --- |
| `wow.context-name` | Contexts come from `@BoundedContext` in code; a service hosts contexts on its classpath (narrowed via `wow.contexts.include` and `exclude`). Service name is `wow.service` (defaults to `spring.application.name`). |
| `wow.shutdown-timeout`, `wow.shutdown-quiet-period` | `wow.cluster.drain-timeout`, plus Spring Boot graceful shutdown ([Kubernetes](../operate/kubernetes)). |
| `wow.dispatch.*` (`workers`, `max-in-flight`, `throughput`, `spin`) | `wow.executor.*`: node-wide `max-in-flight` and per-aggregate `lane-capacity`. |
| `wow.command.bus.*`, `wow.event.bus.*`, `wow.eventsourcing.state.bus.*`, `local-first` | Removed: there is no bus. Subscriptions read the log directly; commands execute on the partition owner (`wow.cluster.*`). |
| `wow.command.idempotency.*` (Bloom filter) | Removed: duplicate `Wow-Request-Id` retries are answered directly from the log's first commit. |
| `wow.event.ack-on-unrecorded-failure` | Removed: failures park the aggregate in the failure ledger (`wow.subscription.*`); nothing is acknowledged past a failure. |

## Stores

| 9.x | V10 |
| --- | --- |
| `wow.eventsourcing.store.storage`, `wow.eventsourcing.snapshot.storage` | `wow.backend` (PostgreSQL or MongoDB, auto-selected from your `DataSource` or `MongoClient`). Use `wow.log.store` and `wow.snapshot.store` to pick named stores from `wow.stores` (or per aggregate via `log.store`, `snapshot.store`, and `query.snapshot.store` for a search copy). A 9.x `snapshot.storage: elasticsearch` becomes an Elasticsearch `snapshot.store`, or snapshots on the log database with an Elasticsearch search copy ([the only store, or a copy](../operate/choosing-storage#only-store-or-copy)). |
| `wow.eventsourcing.storage-routing.*` | Named stores under `wow.aggregates.[<context>.<aggregate>]` (such as `log.store` and `snapshot.store`). |
| `wow.eventsourcing.snapshot.strategy`, `version-offset` | `wow.snapshot.*`: the built-in `wow.snapshot` subscription writes snapshots in batches (`wow.snapshot.write-batch`), tuned via `maintenance-interval` and `rebuild.*`. |
| `wow.mongo.event-stream-database`, `snapshot-database`, `prepare-database` | `wow.mongo.database`: one database for the log and every store. |
| `wow.mongo.auto-init-schema` | `wow.ddl` (`auto`, `validate`, `none`) covering tables, collections, indexes, query indexes, and Kafka topics. |
| `wow.mongo.*-batch.*`, `wow.elasticsearch.*-batch.*` | Removed: the log manages its own batching. |
| `wow.prepare.*` | Removed: reservations live beside the log and are acquired in decide. |
| `wow.redis.*` | Removed with the Redis backend. |
| `wow.elasticsearch.*` (event store) | Removed as an event store; in V10 Elasticsearch serves as a query/snapshot backend. |

## Kafka

| 9.x | V10 |
| --- | --- |
| `wow.kafka.bootstrap-servers` | `wow.kafka.bootstrap-servers`, now used only for published streams and cross-context commands. |
| `wow.kafka.properties`, `producer`, `consumer`, `close-timeout` | `wow.kafka.properties` ([Kafka](../operate/kafka)). `producer` and `consumer` sub-blocks have no counterpart—merge their entries into `wow.kafka.properties`; `close-timeout` is removed. |
| `wow.kafka.receiver.decode-failure-strategy` | Removed: an undecodable record parks the aggregate named by its key, or is passed over if the key names none (counted by `wow.subscription.undecodable.messages`). |
| Convention-based topic names | `wow.<context>.commands` and `wow.<context>.<aggregate>.state`, created according to `wow.kafka.ddl`. |

## HTTP and queries

| 9.x | V10 |
| --- | --- |
| `wow.webflux.*` (`global-error`, `batch`, `query.default-list-size`, `state.*`) | `wow.http.*` for routes; `wow.query.budgets.http.*` for query limits (`default-list-size`, `max-list-size`, `max-page-size`, `timeout`). |
| `wow.webflux.command.request.appender.*` | `wow.http.request-facts`: HTTP headers preserved as command request facts. |
| `wow.query.http.*` (`max-list-size`, `max-page-size`, `max-filter-nodes`, `allow-expensive-operators`, …) | `wow.query.budgets.http.*` with the same leaf names. |
| `wow.query.abac.*`, `wow.query.sensitivity.*` | Keep `wow.query.sensitivity.*`. `wow.query.abac.*` is removed and refused at startup—replaced by access attributes and access policies ([Ownership and Access](../guide/ownership#write-an-access-policy)). |
| `wow.query.require-authenticated-scope` | Removed and refused at startup: every query is already scoped to the authenticated caller's tenant. (In earlier versions this key read a scope query routes never set, rejecting built-in HTTP queries when enabled.) |
| `wow.query.require-explicit-entry` | Removed and refused at startup: every query now carries its entry point automatically (HTTP vs in-process). |
| `wow.query.schema.*` (`revalidate-interval`, `legacy-declarations`) | Removed: query schemas derive directly from the Manifest. |
| `wow.query.datasets`, `wow.query.clickhouse.*` | `wow.query.dataset.*` and `wow.clickhouse.*` ([Publish Datasets](../guide/datasets)). |
| `wow.openapi.enabled` | `wow.http.openapi.enabled`, plus `wow.http.openapi.springdoc.*` for springdoc. |

## Security, operations and analytics

| 9.x | V10 |
| --- | --- |
| `wow.cosec.*`, `wow.cosec.abac.*` | `wow.cosec.*` (`mode`, `tenant-level`, `cross-scope`, `authorizer` — [Secure a Deployment](../operate/security)). `tenant-level` and `cross-scope` match by `roles` only: earlier pre-release `policies` keys are refused at startup because CoSec 8 does not expose principal policies to applications. A custom `CallerResolver` must pass `tenantLevel = true` on `Caller.of` for callers that reach a whole tenant (an omitted owner no longer implies tenant-level). `wow.cosec.abac.*` and `wow.query.abac.*` are removed and refused at startup. |
| `wow.compensation.*` and compensation service keys | `wow.subscription.parked.*` per node and `wow.subscriptions.[<context>.<processor.function>].parked.*` per subscription; `wow.http.ops.enabled` for operator routes; `wow.ops.webhook.*` and `wow.ops.publish.*` for notifications and ops publishing ([Platform Services](./platform)). |
| `wow.bi.script.*` | Removed with BI sync: replaced by the ClickHouse sink under `wow.clickhouse.sink.*` ([ClickHouse](../operate/clickhouse)). |
| Fixed tenant per aggregate in code | `wow.aggregates.[<context>.<aggregate>].tenant`. |

**New in V10 (no 9.x counterpart):** `wow.log.partitions` (fixed once the log is created), `wow.internal.*` (internal cluster port, `9090` by default), `wow.node.*`, `wow.wait.*`, `wow.tenant.default`, `wow.health.*`, `wow.timers.*`, and `wow.node.standby`.

**Dataset subscription:** `wow.query.dataset.catalog.*` and `wow.query.dataset.precedence` belong to `wow-analytics-catalog-client`, not to the host. A service that follows the [Analytics Catalog](../data/datasets) adds `implementation("me.ahoo.wow:wow-analytics-catalog-client")`; without it these keys are unknown and refuse the start. The subscription's health is the Actuator component `wowDatasetCatalog` (10.0 release candidates reported it as `datasetCatalog` inside `wow`: move dashboards and alerts that read it).

**Dataset publication feed (from a 10.0 release candidate):** the catalog's `GET /analytics-catalog/publications` is now a service route (`@ServiceRoute`) in its Manifest and OpenAPI document. What changes for a subscriber:

- Where CoSec decides in the catalog itself (`cosec.pipeline.mode: enforce`), the action is `analytics-catalog:publications` on the resource `route/publications`, no longer `http:GET` on the path, and `CoSecServiceRouteAuthorizer` evaluates it too with `wow.cosec.authorizer.enabled: true`. Add a policy that allows it for the subscribers' identity before you upgrade the catalog; without one they get `403` and keep serving the last publications they loaded.
- Behind the CoSec gateway, policies keep naming `http:GET` on the path.
- One of the catalog's four roles in `(platform)` is needed either way, as before.
- A query parameter that is unknown, repeated, blank (including an empty item in `contexts` or `tags`) or unreadable answers `400 wow.route.malformed`; release candidates read blank text parameters as left out and answered `wow.request.malformed` for an unreadable one.
