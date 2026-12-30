---
title: Host on Spring Boot
description: "Run a service on the Spring Boot host: what it assembles from the class path, how it chooses a backend, which beans it takes from the application, and how it checks its configuration."
outline: deep
---

# Host on Spring Boot

Wiring an event-sourced service by hand normally means hundreds of lines of boilerplate for stores, HTTP controllers, subscription loops, health probes, and config validation. With `wow-spring-boot`, your application class stays empty: put your domain modules and chosen backends on the class path, and the host auto-wires every route, store, sink, and strict startup configuration check for you.

This page shows what the host assembles from the class path and where your application plugs in.

## The application

The eShop's catalog service is the smallest of its services: an empty application class.

<!-- sample: examples/eshop/catalog/catalog-server/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogServer.kt -->

```kotlin
package me.ahoo.wow.example.eshop.catalog.server

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * The eShop's catalog service on the Wow host: the host finds the product model through `eshop-catalog-domain`'s binding
 * index and serves its routes on the public port and the cluster on the internal one. It runs on the memory backend.
 */
@SpringBootApplication(proxyBeanMethods = false)
class CatalogServer

fun main(args: Array<String>) {
    runApplication<CatalogServer>(*args)
}
```

Its build depends on the catalog's domain module and on the host:

<!-- sample: examples/eshop/catalog/catalog-server/build.gradle.kts#dependencies -->

```kotlin
dependencies {
    implementation(project(":eshop-catalog-domain"))
    implementation("me.ahoo.wow:wow-spring-boot")
    // Swagger UI over the service's routes (/swagger-ui.html): the host merges Wow's document into springdoc's.
    implementation("org.springdoc:springdoc-openapi-starter-webflux-ui")
    // A Bean Validation provider: the host checks each command's constraints with it.
    implementation("org.springframework.boot:spring-boot-starter-validation")
    // Actuator's health endpoint, which the host gives the node's readiness and liveness: the
    // deployment's probes read /actuator/health/readiness and /actuator/health/liveness.
    implementation("org.springframework.boot:spring-boot-health")
    implementation("org.springframework.boot:spring-boot-actuator-autoconfigure")
    // Traces and metrics on the node's seams, through the OpenTelemetry Java agent when the
    // deployment attaches one (deploy/eshop-*: the OpenTelemetry Operator's annotation), a no-op otherwise.
    implementation("me.ahoo.wow:wow-observability")
    // The `postgres` profile: the host runs on PostgreSQL when the application gives it a DataSource, and serves the
    // snapshot queries there, with the indexes the product's state declares.
    implementation("me.ahoo.wow:wow-postgres")
    // The pool the host makes of `spring.datasource.*` in the postgres profile.
    runtimeOnly("com.zaxxer:HikariCP")
    // The `mongo` profile: the host runs on MongoDB when the Mongo URI is set.
    implementation("me.ahoo.wow:wow-mongo")
    // The `search` and `search-only` profiles, MongoDB with the products' snapshots copied to or kept only on
    // Elasticsearch, over the client Spring Boot's Elasticsearch support makes of `spring.elasticsearch.uris`.
    implementation("me.ahoo.wow:wow-elasticsearch")
    implementation("org.springframework.boot:spring-boot-elasticsearch")
    // The `cosec` profile, behind the CoSec gateway: CoSec's gateway mode reads the principal the gateway verified
    // from its CoSec-Identity header, and wow-cosec's resolver makes it the caller.
    implementation("me.ahoo.wow:wow-cosec")
    implementation(libs.cosec.spring.boot)
    implementation(libs.cosec.webflux)
    testImplementation("me.ahoo.wow:wow-test-spring-boot")
    // The springdoc bridge's acceptance: the document checked against the OpenAPI 3.1 schema.
    testImplementation(libs.json.schema.validator)
}
```

The host is the artifact `me.ahoo.wow:wow-spring-boot`, a WebFlux application. Its version, and every other Wow module's, comes from the BOM `me.ahoo.wow:wow-bom`.

## What the class path decides

The host wires each part when its module is on the class path, and the part's own setting when it needs one:

| Module | Adds |
| --- | --- |
| `wow-postgres` | The PostgreSQL backend, over the application's `DataSource` |
| `wow-mongo` | The MongoDB backend, over the application's `MongoClient` |
| `wow-kafka` | The Kafka transport, when `wow.kafka.bootstrap-servers` is set: published streams, commands and receipts between contexts ([Kafka](../operate/kafka)) |
| `wow-clickhouse` | The warehouse sink and the datasets' queries ([ClickHouse](../operate/clickhouse)) |
| `wow-elasticsearch` | The store type `elasticsearch`, for snapshots and their queries, and the sink that indexes event streams for search |
| `wow-observability` | Traces and metrics of the node's work |
| `wow-cosec` | CoSec authentication and authorization of the public routes ([Secure a Deployment](../operate/security)); experimental in 10.0, until a 10.x minor release drops the marker |
| `wow-cosid` | CosId's id generators |
| `wow-reactor` | Handlers that return Reactor's `Mono` and `Flux` |

Spring Boot Actuator on the class path gives the node's health to the readiness and liveness groups ([Deployment Model](../operate/topology#starting-and-stopping)).

## What the host assembles

- **Models.** Every domain module on the class path carries a binding index. The host loads each module's models, builds them with their domain services from the application's beans, and merges the modules' Manifest fragments into the service's Manifest. `wow.contexts.include` and `wow.contexts.exclude` select the contexts a node serves; by default it serves all of them.
- **Stores.** Each context's log, snapshots and timers, on the backend the host chooses (below).
- **Ports.** The public routes on the application's WebFlux server, and the internal port, `wow.internal.port`, on a server of its own: the cluster channel, wait signals, synchronous calls and reads between services ([Deployment Model](../operate/topology#two-ports)). In a development profile the internal port binds `127.0.0.1` unless `wow.internal.host` names another address.
- **Subscriptions.** Every processor handler the binding indexes list, and the sinks of the modules on the class path.
- **Lifecycle.** The node starts once its stores are up, its internal port is bound and it has joined its peers, and stops in the reverse order.

## Choose a backend

`wow.backend` chooses where the data lives when the configuration names no store instances:

| `wow.backend` | The node |
| --- | --- |
| `auto`, the default | Takes PostgreSQL when the application has a `DataSource`, MongoDB when it has a `MongoClient`: its own bean, or the one the host makes of `spring.datasource.url` or `spring.mongodb.uri`. With both, it refuses to start until `wow.backend` names one |
| `postgres`, `mongo`, or a community store provider's type | Takes that backend, and refuses to start when the application lacks what it needs |
| `memory` | Keeps everything in memory, on purpose: one node, whose data does not outlive it |

With `auto` and neither bean, the node refuses to start, unless a development profile is active (`wow.dev-profiles`); it then runs in memory and warns. An address states no development: a loopback `wow.internal.host` does not make a node one. A production node never falls back to memory by accident.

When a service splits aggregates across multiple stores, declare named store instances under `wow.stores.<name>` (each specifying its `type`—`postgres`, `mongo`, `elasticsearch`, or `memory`—and backing bean) and bind them:

- **Default and per-type primary stores:** `wow.log.store`, `wow.snapshot.store`, and per-type `wow.aggregates.[<context>.<aggregate>].log.store` / `.snapshot.store`.
- **Dedicated query copies:** Set `query.snapshot.store` to keep a queryable snapshot copy in another store (see [PostgreSQL](../operate/postgresql) for a layout), or set `query.events.store` to an Elasticsearch store so the host automatically starts an indexing sink ([Elasticsearch](../operate/elasticsearch#store-combinations)).
- **Choosing a store:** See [Choose the Stores](../operate/choosing-storage)—MongoDB by default, with an Elasticsearch search copy beside it when needed.

`wow.ddl` decides whether the stores create their tables, collections and indexes (`auto`, the default), only check them (`validate`), or neither (`none`). Even under `none` a store refuses a recorded format it cannot read, and a PostgreSQL store with [covered snapshots](../operate/postgresql#covered-snapshots) refuses to start without a usable `wow_database_life`.

## Beans the application gives

The host takes these from the application when it defines them, and falls back to its own otherwise:

| Bean | Does |
| --- | --- |
| Domain services | The parameters of command functions and processors, by type, or by name with `@DependencyName` |
| `CallerResolver` | Turns the authenticated principal into the caller. Without one, the host reads the development headers in a development profile (`wow.dev-profiles`), and does not start anywhere else, whatever address it binds |
| `AccessPolicy` | Declares read and write access rules over aggregate `@Access` attributes ([Ownership and Access](./ownership#write-an-access-policy)) |
| `CommandAuthorizer` | Says whether it objects to the caller sending a command to an aggregate |
| `ReadAuthorizer` | Says whether it objects to the caller reading a model at all: a query, a state read, a trace or the model's descriptor, before anything is read ([Authorize reads](../operate/security#authorize-reads)) |
| `ServiceRouteAuthorizer` | Says whether it objects to the caller calling a `@ServiceRoute` ([Service Routes](./service-routes#who-may-call-it)) |
| `CommandTransformer`, `CommandValidator` | Change or check a command before it is decided |
| `ProblemMapper` | Maps custom application exceptions on HTTP routes to RFC 9457 problems ([HTTP API](../reference/http#mapped-failures)) |
| `GlobalIdGenerator`, `AggregateIdGenerator` | Generate request ids and aggregate ids; per type by `wow.aggregates.[<context>.<aggregate>].id-generator` |
| `FailureClassifier`, `FailureDescriber` | Classify and summarize the failures of subscription handlers ([Failures and Retries](./failures)) |
| A Bean Validation provider (`spring-boot-starter-validation`) | Checks the Jakarta constraints of every command body at admission, answering `wow.command.invalid` (400) ([Write an Aggregate](./aggregates#check-its-shape)) |
| `Observer`, `QueryObserver` | Watch the node's work: its stages, what it notices (such as a refusal), and query execution |

Outside a development profile, and unless CoSec decides the requests, the host starts only once the application states who authorizes commands, reads and `@ServiceRoute` routes: an authorizer bean of each kind, the type's `ALLOW_ALL` where everyone is let in ([Say who authorizes](../operate/security#say-who-authorizes)).

Application-facing hooks above (`CallerResolver`, `AccessPolicy`, authorizers, transformers, validators, `ProblemMapper`, plus `MaskStrategyResolver`, `QueryCountCache`, `ParkedNotifier`, and `WowOpenApiSecurity`) are stable public API, `QueryCountCache` itself included, while building one (`QueryCountCache.of` with a `SnapshotWriteCheckpoint`) uses Wow's SPI (`@WowSpi`) and needs `@OptIn(WowSpi::class)`. Lower-level runtime and backend seams accepted by the host—`GlobalIdGenerator`, `AggregateIdGenerator`, `FailureClassifier`, `FailureDescriber`, `Observer`, `CommandCaller`, `QueryFilter`, `QueryObserver`, `DatasetVisibility`, `DatasetPolicyResolver`, `PeerDiscovery` (also `@ExperimentalWowApi`), and store/transport/sink providers (`StoreProvider`, `TransportProvider`, `SinkProvider`)—are Wow's SPI (`@WowSpi`): a 10.x minor release may change one (a stage added to an observer, say; [API Levels](../reference/api-levels)), so a class that implements one opts in where it is written, `@OptIn(WowSpi::class)`, or the compiler warns; on an upgrade, read the release notes for the seams it implements.

Most hooks are ordered lists (`@Order`, `Ordered`, or `@Priority`), including authorizers, transformers, validators, `ProblemMapper`s, observers, failure classifiers/describers, query filters, and query observers:

- **Authorizers are all asked (`CommandAuthorizer`, `ReadAuthorizer`, `ServiceRouteAuthorizer`).** A command is allowed only when every `CommandAuthorizer` allows it; the first that denies it, in their order, is the answer, and the rest are not asked. Allowing means having no objection, not overruling the others, and there is no abstaining: an authorizer of one concern, such as the commands a service identity may call (`caller.service`), allows every command outside it. With `wow.cosec.authorizer.enabled`, CoSec's authorizer is one more of them. Without any, where such a node starts, a command is allowed, except Wow's operational commands, a scheduled job's and the snapshot rebuild's, and an operator's actions on parked entries: the public port and the operator's routes refuse them unless an authorizer decides them, `CommandAuthorizer.operational { … }` or CoSec's; an authorizer of another concern does not ([Authorize commands](../operate/security#authorize-commands)).
- **Read authorizers are all asked**, as the command authorizers are: a read is allowed only when every `ReadAuthorizer` allows it, the first that denies it answering. They are asked for every caller on every entry, the public port, a peer's read and in-process code reading as a caller; trusted in-process code, which reads with no caller, is not.
- **Observers are all told.** Every `Observer` sees each stage and event in their order. One that fails, an `Error` included, is left out of that call; it never fails the command, nor keeps the others from being told. The node logs a warning naming the observer's class and what it threw, the first at once and then at most once a minute for each observer, with how many it held back.

Six seams accept at most **one** active bean: `CallerResolver`, `GlobalIdGenerator`, `MaskStrategyResolver`, `DatasetVisibility` ([Masking and Visibility](../reference/masking-and-visibility)), `CommandCaller`, and `QueryCountCache`. Registering two beans for any of these fails startup naming the seam and both beans; disambiguate with `@Primary`.

## Configuration is checked

Spring binds the keys it knows and ignores the rest, so a misspelled key would silently do nothing. When it starts, the host binds every `wow.*` key of the configuration metadata on the class path, and every option a provider declares, as it then binds them, and refuses any `wow.*` key or `WOW_` variable that this binding does not read:

- An unknown key stops the start, naming it: a mistyped setting would leave a default in place, and some defaults allow everything. A key of an earlier version is refused as any other is, and the message points at the migration guide's configuration page, which maps it to today's; a key of a module that is not on the class path (`wow.cosid.*` without wow-cosid) with that module.
- Under a map of settings, such as `wow.aggregates`, `wow.stores`, `wow.callers` and `wow.peers`, each entry's own keys are checked to their leaves.
- A value its key cannot take, and two entries of a map that Spring takes for one name, stop the start too ([Keys are checked](../operate/configuration#keys-are-checked)).

An environment variable under a Wow group, such as `WOW_KAFKA_…`, is checked the same way. [Configuration Keys](../reference/configuration) lists every key.

## Run it

`./gradlew bootRun`, or the application's main function, starts a node. Without a `DataSource` or `MongoClient`, it keeps the data in memory, which only a development profile allows. Without Kafka, it starts anywhere as long as nothing it does needs topics, and says at startup that it publishes no stream; in development it keeps its topics in its JVM instead ([When a service needs Kafka](../operate/kafka#when-a-service-needs-kafka)). [Deployment Model](../operate/topology) describes what a production service needs.

Every route of the public port is authenticated, `GET /wow/openapi` included, and `GET /wow/manifest` when `wow.http.manifest.enabled` serves it (off by default): a request with no caller is answered 401 (`wow.auth.unauthenticated`). In development, a request names its caller with the development identity headers ([Who the caller is](./http#who-the-caller-is)). A node in the `cosec` profile, behind the CoSec gateway, believes the `CoSec-Identity` header the gateway forwards: a local client or a test that calls it directly sends the identity a gateway would, `CoSecIdentity("alice", listOf("buyer")).headers()` of `wow-cosec`, written as CoSec documents the header ([Put the gateway in front](../operate/security#put-the-gateway-in-front)).
