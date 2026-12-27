---
title: Configure a Service
description: "How a service's configuration takes effect: Spring Boot's sources and relaxed names, map keys, durations, what must match across nodes, development defaults, and the checks that catch a mistyped key."
outline: deep
---

# Configure a Service

A Wow service uses standard Spring Boot configuration (`application.yaml`, profiles, environment variables, CLI arguments) under the `wow` prefix. **Most keys ship with production-safe defaults**—and unlike plain Spring Boot, Wow **fails fast at startup** on any unknown `wow.*` key, nonexistent subscription/aggregate name, or missing durable store so typos never silently fall back to defaults. [Configuration Keys](../reference/configuration) lists every key with its type and default.

## Minimal production configuration

Most production services only need to choose a store, lock DDL validation, pin `wow.log.partitions` before first launch, connect Kafka (if crossing contexts), and enable CoSec gateway mode:

```yaml
spring:
  application:
    name: ordering-service
  datasource:
    url: jdbc:postgresql://postgres:5432/ordering
    username: ordering
    password: ${SPRING_DATASOURCE_PASSWORD}
server:
  request:
    header:
      forwarded:
        strategy: web-server
wow:
  ddl: validate
  log:
    partitions: 64
  kafka:
    bootstrap-servers: kafka:9092
    ddl: validate
  cosec:
    mode: gateway
```

Everything else—state cache size, adaptive query concurrency, internal host binding, peer DNS discovery, and snapshot placement—is [derived automatically](#what-wow-derives).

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

So does a setting that would start and do nothing: a code under `wow.` in `wow.http.errors` that the framework does not answer, a standard request fact (`app_id`, `user_agent`, `remote_ip`) in `wow.http.request-facts`, a `wow.ops.publish.context` that is no context name, a `wow.schedules.<name>.enabled: false` for a name only `TENANT` jobs have, an adaptive query `floor` above its `ceiling`, a Kafka `min-insync-replicas` above the `replication-factor` the topics are created with. A code of the application's in `wow.http.errors` that neither the service's Manifest nor a peer contract on the class path declares starts with a warning instead: it may still be right, a domain rejection's code no `@ErrorCode` declares, a `ProblemMapper`'s, or a peer's whose contract is not on the class path.

Such a failure, and any other value the host cannot start with, is a `WowConfigurationException`, which Spring Boot reports at the end of the log as a failure analysis instead of a stack of bean creation errors: what is wrong, the key and its value, and the action to take.

## Key levels {#key-levels}

Every `wow.*` key in [Configuration Keys](../reference/configuration) and [Module Configuration Keys](../reference/module-configuration) carries one of three compatibility levels within 10.x:

| Level | Promise within 10.x |
| --- | --- |
| **Promised** | Keeps its name, meaning, and default value for the whole of 10.x (except where a security or defect fix explicitly documents a change). Holds keys that name a place, identity, credential, or stored value; switches or policies an operator decides; and operational bounds a caller, handler, or stopping pod meets. |
| **Tuning** | Internal performance, polling, batching, or queue sizing knob. A 10.x minor release may rename it, remove it, or change its default, naming each change in the release notes. A minor release that removes a tuning key logs a warning at startup instead of refusing to start, so an existing configuration file still starts both adjacent minor versions during a rolling upgrade. |
| **Experimental** | Tied to a feature or module shipping as experimental or incubating in 10.0 (such as `wow-cosec`, file-based dataset definitions, or the analytics catalog). A 10.x minor release may rename, remove, or change its default until the experimental marker is dropped, naming each change in the release notes. A minor release that removes an experimental key registers it as retired and logs a warning at startup instead of refusing to start, so an existing configuration file still starts both adjacent minor versions during a rolling upgrade. |

## Keys are checked {#keys-are-checked}

Spring ignores a key no property binds, so a misspelled key would leave its default in place without a word. When the host starts, it binds every `wow.*` key of the configuration metadata on the class path, and every option a provider declares, the way it then binds them. It stops on any key under `wow` that this binding does not read, however the key's root is written: Spring reads `Wow.cluster.forward-timeout` as `wow.cluster.forward-timeout`, so `Wow.cluster.forward-timout` is refused as `wow.cluster.forward-timout` is. A key Spring reads outside `wow` (`wowza.region`) is left alone, and so is one whose root itself is misspelt (`wwo.cluster.forward-timeout`): Spring does not read it as Wow's, and the check cannot tell it from another library's key. Under `wow`:

- An unknown key stops the start, naming it, and the module that declares it when that module is not on the class path; the message points at the migration guide's configuration page, which maps the keys of earlier versions to today's.
- A key under one read as a single value is unknown. `wow.kafka.bootstrap-servers` is one comma-separated string, so `wow.kafka.bootstrap-servers[0]` is refused rather than leaving Kafka unconfigured.
- Under a map of settings (`wow.aggregates`, `wow.stores`, `wow.subscriptions`, `wow.schedules`, `wow.callers`, `wow.peers`, `wow.http.errors`), each entry's own keys are checked to their leaves: a mistyped `commands` would otherwise leave a service allowed to call every domain command. A store's settings are read only under a store that has its `type`.
- A key left empty (`wow.cluster.forward-timeout:` in a file, `WOW_WAIT_MAXTIMEOUT=`, `wow.ddl: ${DDL:}`) is read, and its default applies.
- An entry of a map of settings given an empty value (`basket: {}` under `wow.callers`, or `basket:` with nothing after it) is bound as its defaults, and Spring then reads no key under that entry from any source: `WOW_CALLERS_BASKET_COMMANDS_0` beside it would be dropped. Such a key stops the start under `Wow configuration keys under an entry given an empty value`, naming the entry and the property source that gives it the empty value; its spelling is checked once the entry reads it. Where the key writes the entry's name, remove the empty value: the keys the other sources give under the entry then set it. A variable cannot write a name with a dash, a dot or a capital letter (`ordering-service`): removed, the empty value would let `WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0` make another entry, `orderingservice`, and leave `ordering-service` without its list. Keep such an entry, with a key of its own in the application's file in place of the empty value (`commands: []`), and the variable, in the legacy form (`WOW_CALLERS_ORDERING_SERVICE_COMMANDS_0`), overrides it.
- A group of settings given an empty value (`wow.cluster:` with nothing after it) stops the start under `Wow configuration groups given an empty value`, naming the property source. Nothing reads such a value, and it can hide the group's keys from every source: Spring binds settings given an empty value as their defaults, which drops `WOW_CLUSTER_FORWARDTIMEOUT` beside it. Remove it.
- A single value where settings go stops the start, with keys under it or without: `WOW_PEERS_ORDERING=http://x` beside the file's `wow.peers.ordering.timeout` is passed over by Spring, which builds the peer from its timeout.
- A value at `wow` itself (`wow: x`) stops the start under `A value at wow itself, which nothing reads`, naming its source, when any source gives it as a key, and never as a variable (`WOW` is left alone): Wow's settings are the keys under it, so remove the value. An empty `wow:`, or `wow: {}`, hides nothing and is accepted.

A value the key cannot take stops the start too. Spring Boot binds the host's settings before the check runs, lazily initialized or not, so for `wow.peers.ordering.timeout: soon` the log carries the binding's failure analysis, `Failed to bind properties under 'wow.peers.ordering.timeout' to java.time.Duration`, with the property and where it was set. Wow reports a `wow.*` key in Spring Boot's place: it shows the value, and the converter's reason, which repeats it, only when the key takes a number, a boolean, an enumeration's value, a duration, a period or a data size, since a URL or any other text may hold a credential (`wow.peers.<context>.url` written as `http://user:password@…`). The check refuses a value no binding before it met, such as a single value where a map or nested settings go, under `Wow configuration values that cannot be read`: it names the key and the property source it was set in, and says what the key takes (its type, an enumeration's values, or the keys that go under it), never the value, which may be a secret.

Wow's settings are read with Spring Boot's own conversions alone everywhere — the host's four properties beans (`WowProperties`, `QueryProperties`, `ObservabilityProperties` and `QueryStateProperties`), its conditions, its environment post-processors and the configuration key check alike: an application's converters (`@ConfigurationPropertiesBinding` beans) never reach them. A value only such a converter reads stops the start: Spring Boot's failure analysis refuses it, or the check does, under `Wow configuration values that cannot be read`, saying that Wow reads its settings with Spring Boot's conversions alone. Write every value as Spring Boot reads it: a duration as `30s` or `PT30S`, a size as `10MB`.

An environment variable named after a Wow group (`WOW_KAFKA_…`, `WOW_CLUSTER_…`: the first word of a key), in any case, is checked the same way: Spring reads `wow_cluster_forwardtimeout` too, so `wow_cluster_forwardtimout` is refused like `WOW_CLUSTER_FORWARDTIMOUT`. It is known when Spring reads it for a key in either of Spring's forms: underscores as dots with dashes left out (`WOW_COSEC_TENANTLEVEL_ROLES`), or the legacy form with dashes written as underscores too (`WOW_COSEC_TENANT_LEVEL_ROLES`). So a mistyped `WOW_CLUSTER_FORWARDTIMOUT` refuses the start like `wow.cluster.forward-timout`; give a variable of your own a name outside these groups. A variable in neither form, some dashes left out and some written as underscores (`WOW_LOG_MAX_POLLINTERVAL` for `wow.log.max-poll-interval`), is read by nothing, and refused. A variable whose first word is not a group is left alone, whatever its later words and its case (`WOW_APP_KAFKA_URL`, `wow_pg_password`).

A variable cannot write the dash or the dot of a map entry's name, because Spring takes its first word after the map as the entry:

- An entry whose name holds a dot (`wow.aggregates.[shop.cart]`, a subscription, a dotted error code) is set in the configuration alone. A variable written for it (`WOW_AGGREGATES_SHOP_CART_TENANT`) is refused.
- An entry whose name holds a dash (`wow.peers.eshop-ordering`) is defined in the application's file. A variable then overrides its settings in the legacy form, every dash of the key written as an underscore, the entry's and the setting's (`WOW_PEERS_ESHOP_ORDERING_PUBLIC_URL` for `wow.peers.eshop-ordering.public-url`). Without that entry the variable reaches nothing, and it is refused, saying so.
- Under the chart's `settings`, the entry comes as `SPRING_APPLICATION_JSON`, which overrides every variable: beside it, a variable can only add a setting the tree leaves out.
- Written with the dashes left out (`WOW_PEERS_ESHOPORDERING_URL`), the variable gives the map a second entry, `eshopordering`, beside the configuration's; under `wow.stores` that is a second store. It is refused, naming the variable to write instead. Alone, it gives the map an entry `eshopordering`, which no peer named `eshop-ordering` matches.
- Two entries of one map that Spring takes for one name are refused the same way, wherever they are written. Spring compares the names without their dashes, underscores and case, except a name in brackets, which it compares as written: `wow.stores.main_store` beside `wow.stores.main-store` is refused, naming the entry to keep, the one with the most dashes; `wow.peers.Ordering` beside `wow.peers.ordering` is refused, naming both.

The variables Kubernetes gives a pod for a Service named `wow-<group>` are left alone ([Kubernetes](./kubernetes#service-links)).

## What must match across nodes

The nodes of one service form one cluster, so some settings must be the same on every node:

- The service's name: `spring.application.name`, or `wow.service` when that is set. It is the name the service's build gives it (`wow { service }`): a node built with Wow's Gradle plugin refuses to start under another, naming the key to change. It is fixed once the service has started on its stores, even before they hold an event: its checkpoints and its parked aggregates are kept under it. Started under another name, the node finds none of its own and refuses to start, naming the group and the service that has them; keep the old name, in the configuration and in the build. A node built without the plugin carries no build name, and its name is not compared with one ([Add Wow to an Existing Service](../start/existing-project)).
- `wow.log.partitions`: a power of two that divides 4,096 (64 by default), fixed once the log is created, at the service's first start, before it holds any entry. Choose it before the first deployment.
- The stores and the placement of each aggregate type: `wow.backend`, `wow.stores`, `wow.log.store`, `wow.snapshot.*`, `wow.aggregates.*.log`, which change only as the [configuration reference](../reference/configuration) says.

## What Wow derives {#what-wow-derives}

A node derives these values from its environment, so most services set none of them. Each key, where there is one, overrides what it derives:

| Value | Derived from | Key |
| --- | --- | --- |
| The service's name, which must be its build's | `spring.application.name` | `wow.service` |
| The node's id | A new one each start | `wow.node.id` |
| The address the node advertises, and the one its internal port binds | `127.0.0.1` in a development profile; otherwise the address this host's name resolves to, refused when it is a public address | `wow.node.address`, `wow.internal.host` |
| The state cache | A tenth of the maximum heap, split between the node's contexts | `wow.state-cache.capacity` |
| The memory the commits waiting in the node's sinks may take | A tenth of the maximum heap, split evenly between the sinks, one for each aggregate type each destination takes. A sink passes its share for a moment when large states come in a first burst, up to 16 at once, or when one is larger than the share | None: it follows the heap |
| How many queries a store runs at once | Its pool: a quarter of a pool the appends share (at least 2), as on MongoDB or on PostgreSQL without a `query-data-source`; all of a pool of the queries' own, such as a PostgreSQL `query-data-source`; 16 when the pool does not say its size | `wow.query.max-concurrent` |
| A topic's partitions, replication and `min.insync.replicas` | The log's partitions; the broker's defaults | `wow.log.partitions`, `wow.kafka.topics.*` |
| The backend | The application's `DataSource` or `MongoClient` | `wow.backend` |
| The topic transport | Kafka once `wow.kafka.bootstrap-servers` is set; in-JVM topics in development | `wow.transport` |
| Where snapshots are kept, and the store a type's queries read | The log's store; the type's own store | `wow.snapshot.store`, `wow.aggregates.[<context>.<aggregate>].snapshot.store` and `.query.snapshot.store` |
| A peer's nodes | DNS SRV records named after the service its contract names ([Configure a peer](../guide/calling-services#configure-a-peer-over-http)), or a Spring Cloud service registry ([Spring Cloud Discovery](./spring-cloud)) | `wow.peer.discovery`, `wow.peers.<context>.url` |
| The client's address behind the gateway | The connection's peer address (`server.request.header.forwarded.strategy: none`); set `web-server` behind a trusted gateway | `server.request.header.forwarded.strategy` (or the deprecated `server.forward-headers-strategy`, not both) |

## Development and production

A few defaults relax in a development profile, `dev` or `local` (`wow.dev-profiles`), and nowhere else. A profile named `test` or `demo` is not one unless `wow.dev-profiles` lists it: such a profile is often a shared environment's, which must not take its callers from request headers or keep its data in memory. An address states nothing: a node whose `wow.internal.host` or `wow.node.address` is a loopback address, or whose host name resolves to one (`127.0.1.1` in Debian's `/etc/hosts`), is a production node without such a profile.

| Without | In development | In production |
| --- | --- | --- |
| A `DataSource` or `MongoClient` | Runs in memory, with a warning | Refuses to start |
| `wow.internal.host` | The internal port binds `127.0.0.1` | The internal port binds the address this host's name resolves to, and refuses a public one |
| A statement of who authorizes the public port's commands, reads or service routes | A kind without an authorizer is allowed, except Wow's operational commands | Refuses to start, unless CoSec decides the requests ([Say who authorizes](./security#say-who-authorizes)) |

So a laptop needs no database, and a production node cannot start without one. `wow.ddl: validate` keeps a production node from creating tables ([PostgreSQL](./postgresql#manage-the-schema)).

## See what the node took

Spring Boot Actuator's `configprops` and `env` endpoints, when the application exposes them, show the values each key is bound to. Expose them on a management port only: they show the configuration of the node. Most values [Wow derives](#what-wow-derives) for a key that is not set are not among them.
