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

Running a complete Wow service—HTTP routes, subscriptions, timers, cluster coordination, and the query plane—coordinates several runtime components (`ServiceNode`, query engine, and read facade) that are `@InternalWowApi` in 10.0 ([API Levels](../reference/api-levels)), while `wow-http` builds on Spring WebFlux.

Accordingly, full services run on the Spring Boot host ([Host on Spring Boot](./spring-boot)), which binds configuration to those components and owns store lifecycles ("whoever opens a store closes it"): `ServiceNode.stop` drains the gateway, executors, and logs without closing stores, and the host closes every opened store in reverse order once both the node and in-flight queries finish (or if startup fails mid-way). A public host-composition API may arrive in a later 10.x release; until then, applications that cannot adopt Spring Boot keep their domain modules and `WowClient` callers Spring-free and deploy a thin Spring Boot host alongside them.
