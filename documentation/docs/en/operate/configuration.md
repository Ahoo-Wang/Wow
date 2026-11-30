---
title: Configure a Service
description: "How a service's configuration takes effect: Spring Boot's sources and relaxed names, map keys, durations, what must match across nodes, development defaults, and the checks that catch a mistyped key."
outline: deep
---

# Configure a Service

A service is configured as any Spring Boot application is: `application.yaml`, profiles, environment variables and command-line arguments, under the prefix `wow`. Most keys have defaults that fit production. This page explains how the configuration takes effect and what the host checks. [Configuration Keys](../reference/configuration) lists every key, with its type and default.

## Where the values come from

The host reads Spring Boot's environment, so every source Spring Boot knows works, in its order of precedence: command-line arguments over environment variables over profile-specific files over `application.yaml`. Names bind relaxed: `wow.log.max-poll-interval`, `wow.log.maxPollInterval` and the environment variable `WOW_LOG_MAXPOLLINTERVAL` are one key.

Keep secrets out of the files. A deployment sets each one as an environment variable from its secret store, such as the database password, `SPRING_DATASOURCE_PASSWORD`, which the eShop's Kubernetes manifests take from a Secret.

## Write the values

| Value | Written as |
| --- | --- |
| A duration | `500ms`, `30s`, `5m`, or ISO-8601 `PT30S` |
| A list | A YAML list, or a comma-separated string from an environment variable: `WOW_HTTP_REQUESTFACTS=X-Region,X-Channel` |
| A key of a map that holds dots | In brackets: `wow.aggregates.[eshop-ordering.order].tenant`, `wow.subscriptions.[eshop-ordering.OrderSummaryProjection.onEvent].start` |

In YAML, quote a bracketed key so the brackets stay part of it:

```yaml
wow:
  subscriptions:
    "[eshop-ordering.ShipmentNotifier.onOrderShipped]":
      retry:
        max-attempts: 8
```

## Names are checked

The host refuses to start on a name that matches nothing it serves, rather than ignoring it: a subscription under `wow.subscriptions` that no handler is, an aggregate type under `wow.aggregates` the node does not serve, a context under `wow.contexts` that is on no class path, an id generator nothing provides.

So does a setting that would start and do nothing: a code under `wow.` in `wow.http.errors` that the framework does not answer, a standard request fact (`app_id`, `user_agent`, `remote_ip`) in `wow.http.request-facts`, a `wow.ops.publish.context` that is no context name, an adaptive query `floor` above its `ceiling`, a Kafka `min-insync-replicas` above the `replication-factor` the topics are created with. A code of the application's in `wow.http.errors` that neither the service's Manifest nor a peer contract on the class path declares starts with a warning instead: it may still be right, a domain rejection's code no `@ErrorCode` declares, a `ProblemMapper`'s, or a peer's whose contract is not on the class path.

Such a failure, and any other value the host cannot start with, is a `WowConfigurationException`, which Spring Boot reports at the end of the log as a failure analysis instead of a stack of bean creation errors: what is wrong, the key and its value, and the action to take.

## Keys are checked

Spring ignores a key no property binds, so a misspelled key would leave its default in place without a word. When the host starts, it binds every key of the configuration metadata on the class path, and every option a provider declares, the way it then binds them. It stops on any `wow.*` key that this binding does not read:

- An unknown key stops the start, naming it, and the module that declares it when that module is not on the class path; the message points at the migration guide's configuration page, which maps the keys of earlier versions to today's.
- A key under one read as a single value is unknown. `wow.kafka.bootstrap-servers` is one comma-separated string, so `wow.kafka.bootstrap-servers[0]` is refused rather than leaving Kafka unconfigured.
- Under a map of settings (`wow.aggregates`, `wow.stores`, `wow.subscriptions`, `wow.schedules`, `wow.callers`, `wow.peers`, `wow.http.errors`), each entry's own keys are checked to their leaves: a mistyped `commands` would otherwise leave a service allowed to call every command. A store's settings are read only under a store that has its `type`.
- A value the key cannot take stops the start too, saying what it takes: a duration for `wow.peers.ordering.timeout: soon`, one of an enumeration's values, or the keys under a map or nested settings given a single value.

An environment variable named after a Wow group (`WOW_KAFKA_…`, `WOW_CLUSTER_…`: the first word of a key) is checked the same way. It is known when Spring reads it for a key in either of Spring's forms: underscores as dots with dashes left out (`WOW_COSEC_TENANTLEVEL_ROLES`), or the legacy form with dashes written as underscores too (`WOW_COSEC_TENANT_LEVEL_ROLES`). So a mistyped `WOW_CLUSTER_FORWARDTIMOUT` refuses the start like `wow.cluster.forward-timout`; give a variable of your own a name outside these groups. A variable whose first word is not a group is left alone, whatever its later words (`WOW_APP_KAFKA_URL`).

A variable cannot write the dash or the dot of a map entry's name, because Spring takes its first word after the map as the entry:

- An entry whose name holds a dot (`wow.aggregates.[shop.cart]`, a subscription, a dotted error code) is set in the configuration alone. A variable written for it (`WOW_AGGREGATES_SHOP_CART_TENANT`) is refused.
- An entry whose name holds a dash (`wow.peers.eshop-ordering`) is defined in the configuration, or under the chart's `settings`. A variable then overrides its settings with the name's dashes as underscores (`WOW_PEERS_ESHOP_ORDERING_URL`). Without that entry the variable reaches nothing, and it is refused, saying so.
- Written with the dashes left out (`WOW_PEERS_ESHOPORDERING_URL`), the variable gives the map a second entry, `eshopordering`, beside the configuration's; under `wow.stores` that is a second store. It is refused, naming the variable to write instead. Alone, it gives the map an entry `eshopordering`, which no peer named `eshop-ordering` matches.

The variables Kubernetes gives a pod for a Service named `wow-<group>` are left alone ([Kubernetes](./kubernetes#service-links)).

## What must match across nodes

The nodes of one service form one cluster, so some settings must be the same on every node, and should change only as the reference describes:

- The service's name: `spring.application.name`, or `wow.service` when that is set. It is the name the service's build gives it (`wow { service }`): a node built with Wow's Gradle plugin refuses to start under another, naming the key to change. A node built without the plugin carries no build name, and its name is not checked ([Add Wow to an Existing Service](../start/existing-project)).
- `wow.log.partitions`: a power of two that divides 4,096 (64 by default), fixed once the log holds entries. Choose it before the first deployment.
- The stores and the placement of each aggregate type: `wow.backend`, `wow.stores`, `wow.log.store`, `wow.snapshot.*`, `wow.aggregates.*.log`.

## What Wow derives {#what-wow-derives}

A node derives these values from its environment, so most services set none of them. Each key overrides what it derives:

| Value | Derived from | Key |
| --- | --- | --- |
| The service's name, which must be its build's | `spring.application.name` | `wow.service` |
| The node's id | A new one each start | `wow.node.id` |
| The address the node advertises, and the one its internal port binds | `127.0.0.1` in a development profile; otherwise the address this host's name resolves to, refused when it is a public address | `wow.node.address`, `wow.internal.host` |
| The state cache | A tenth of the maximum heap, split between the node's contexts | `wow.state-cache.capacity` |
| How many queries a store runs at once | Its pool: a quarter of a pool the appends share (at least 2), as on MongoDB or on PostgreSQL without a `query-data-source`; all of a pool of the queries' own, such as a PostgreSQL `query-data-source`; 16 when the pool does not say its size | `wow.query.max-concurrent` |
| A topic's partitions, replication and `min.insync.replicas` | The log's partitions; the broker's defaults | `wow.log.partitions`, `wow.kafka.topics.*` |
| The backend | The application's `DataSource` or `MongoClient` | `wow.backend` |
| The topic transport | Kafka once `wow.kafka.bootstrap-servers` is set; in-JVM topics in development | `wow.transport` |
| Where snapshots are kept, and the store a type's queries read | The log's store; the type's own store | `wow.snapshot.store`, `wow.aggregates.[<context>.<aggregate>].snapshot.store` and `.query.snapshot.store` |
| A peer's nodes | DNS SRV records named after the service its contract names ([Configure a peer](../guide/calling-services#configure-a-peer-over-http)), or a Spring Cloud service registry ([Spring Cloud Discovery](./spring-cloud)) | `wow.peer.discovery`, `wow.peers.<context>.url` |
| The client's address behind the gateway | The forwarded headers the gateway writes (`server.request.header.forwarded.strategy: web-server`) | `server.request.header.forwarded.strategy` (or the deprecated `server.forward-headers-strategy`, not both) |

## Development and production

A few defaults relax in a development profile, `dev` or `local` (`wow.dev-profiles`), and nowhere else. A profile named `test` or `demo` is not one unless `wow.dev-profiles` lists it: such a profile is often a shared environment's, which must not take its callers from request headers or keep its data in memory. An address states nothing: a node whose `wow.internal.host` or `wow.node.address` is a loopback address, or whose host name resolves to one (`127.0.1.1` in Debian's `/etc/hosts`), is a production node without such a profile.

| Without | In development | In production |
| --- | --- | --- |
| A `DataSource` or `MongoClient` | Runs in memory, with a warning | Refuses to start |
| `wow.internal.host` | The internal port binds `127.0.0.1` | The internal port binds the address this host's name resolves to, and refuses a public one |

So a laptop needs no database, and a production node cannot start without one. `wow.ddl: validate` keeps a production node from creating tables ([PostgreSQL](./postgresql#manage-the-schema)).

## See what the node took

Spring Boot Actuator's `configprops` and `env` endpoints, when the application exposes them, show the values each key is bound to. Expose them on a management port only: they show the configuration of the node.
