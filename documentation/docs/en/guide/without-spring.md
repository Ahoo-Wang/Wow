---
title: Host without Spring
description: What of Wow runs without Spring in 10.0, a domain, its tests and the clients of other services, and why serving a service still takes the Spring Boot host.
---

# Host without Spring

Framework lock-in shouldn't infect your domain model or force Spring onto every JVM client. Wow's kernel, runtime, backends, test DSL, and typed HTTP client are pure Kotlin with zero Spring dependencies—so your domain modules, unit tests, and cross-service callers run anywhere on the JVM, while Spring Boot stays cleanly isolated to the service host.

In 10.0, Spring Boot is the only supported host for running a full service. This page explains what runs without Spring and what still requires the host.

## Without Spring

- **A domain module.** The api and domain modules a service is made of depend on `wow-api` and `wow-kernel`, and the models the compiler generates for them use no Spring type. A domain jar can be shared with any JVM application.
- **Its tests.** `aggregateSpec`, `sagaSpec` and the processor specs of `wow-test` run the generated models on in-memory stores, in a plain JUnit test ([Testing](./testing)).
- **Calling other services.** `WowClient` sends commands to the peers named in their `*-api` jars and reads their snapshots, events, datasets and states over HTTP, on the JDK's `HttpClient`, with no Spring on the class path:

<!-- sample: fragment -->

```kotlin
val client = WowClient.service(
    "basket-service",
    EndpointResolver.of(emptyMap(), mapOf("ordering" to URI.create("http://ordering:9090"))),
)
client.commands.of(caller).wait(SubmitOrder(items), to = OrderingContract.Order.ref(tenant, orderId))
```

## What still takes the host

Serving a service, its routes, its node with the subscriptions, the timers and the cluster, and its read side, is a composition of many parts, and in 10.0 the classes that compose it are internal API (`@InternalWowApi`): the service node, the query engine and the read facade that serves state reads and queries. An application cannot build a node from them without opting into internal API, which no release promises to keep ([API Levels](../reference/api-levels)). The HTTP routes, `wow-http`, are built on Spring WebFlux.

So a service runs on the Spring Boot host ([Host on Spring Boot](./spring-boot)), which maps its configuration onto those parts and owns their lifecycle. The stores are part of it: whoever opens a store closes it, and that is the host, not the node. Stopping a node (`ServiceNode.stop`) closes its gateway, executors and logs but no store; the host closes every store it opened once the node and the queries that read it have stopped, in reverse order of opening, and also when its start fails after some stores were opened. A host of another framework would take on the same duty. A public composition API for other hosts may come in a later 10.x release; until then, an application that cannot use Spring Boot keeps its domain and its clients on Wow and serves through a Spring Boot service of its own beside it.
