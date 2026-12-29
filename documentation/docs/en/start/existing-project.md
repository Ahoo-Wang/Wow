---
title: Multi-Module & Existing Service Adoption
description: Adopt Wow incrementally inside an existing Spring Boot service, or structure a production Wow service across api, domain, and server Gradle modules.
outline: deep
---

# Multi-Module & Existing Service Adoption

The [Quickstart](./quickstart) puts everything into one Gradle module. In real teams, you usually take one of two paths:

1. **Incrementally introduce Wow into an existing Spring Boot service** — keep your existing routes and database while migrating one bounded context at a time.
2. **Structure a production multi-module service (`api` / `domain` / `server`)** — publish a lightweight contract jar for peer services while keeping your domain isolated from Spring and database drivers.

## Prerequisites

- **JDK 21+** to build; **JDK 25** recommended in production ([The JDK](../operate/kubernetes#the-jdk)).
- **Gradle 9** and **Kotlin JVM 2.3+** (domain models are written in Kotlin).
- **Spring Boot 4.2+** (WebFlux) for the server, and **Jackson 3** (`tools.jackson`) in domain code that touches JSON ([Minimum supported environment](../operate/upgrades#minimum-supported-environment)).

## Option 1: Adopt Wow inside an existing Spring Boot service

You do not need a big-bang rewrite to start using Wow. Because `wow-spring-boot` auto-configures over your application's existing infrastructure, a Wow bounded context can live side-by-side with your existing endpoints:

1. **Apply `me.ahoo.wow.service` to your server module** (or split a new `<context>-domain` module and add it as a dependency).
2. **Reuse your existing database:** Add `me.ahoo.wow:wow-postgres` (reuses your existing `DataSource` bean or `spring.datasource.url`) or `me.ahoo.wow:wow-mongo` (reuses your existing `MongoClient` or `spring.mongodb.uri`). Wow creates its own prefixed tables/collections (`<context>__*`) without touching your existing schema ([Host on Spring Boot](../guide/spring-boot#choose-a-backend)).
3. **Coexist with existing HTTP routes:** Wow mounts aggregate command and query routes under `/<context>/<aggregate>/…` on WebFlux, leaving your existing controllers untouched. Domain services remain ordinary Spring beans injected into command or saga functions.
4. **Bridge your existing authentication and authorization:** Provide a `CallerResolver` bean that maps your existing security principal (JWT, gateway headers, or CoSec) into Wow's caller scope ([Serve and Call the HTTP API](../guide/http#who-the-caller-is)), and, outside `dev` unless CoSec decides the requests, state who authorizes the public port ([Say who authorizes](../operate/security#say-who-authorizes)).
5. **Migrate one bounded context at a time:** Start with the domain area that suffers most from concurrency bugs, audit requirements, or multi-step workflows, and call Wow aggregates from legacy code via `CommandClient` while callers transition.

## Option 2: Production multi-module layout (`api` / `domain` / `server`)

When multiple services collaborate, split each service into three Gradle modules (the exact layout used by every service in [eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop)):

| Module | Holds | Plugin | Depends on |
| --- | --- | --- | --- |
| `catalog-api` | Commands, events, and shared value types (the context's public contract) | `me.ahoo.wow.api` | `wow-api` |
| `catalog-domain` | Aggregate roots, states, error codes, sagas, projections, and reactors | `me.ahoo.wow` | `catalog-api`, `wow-kernel` |
| `catalog-server` | Spring Boot host, storage backend, auth resolver, and Spring beans | `me.ahoo.wow.service` | `catalog-domain`, `wow-spring-boot`, a backend |

Peer services depend only on `catalog-api` — never on `catalog-domain`. The domain module depends only on `wow-kernel` — never on Spring or database drivers. If no peer service compiles against your contract, a single module with `me.ahoo.wow.service` (as in [Quickstart](./quickstart)) is enough.

### 1. Pin plugin versions once in `settings.gradle.kts`

```kotlin
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        kotlin("jvm") version "2.4.21"
        id("me.ahoo.wow") version "10.0.0-rc.36"
        id("me.ahoo.wow.api") version "10.0.0-rc.36"
        id("me.ahoo.wow.service") version "10.0.0-rc.36"
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "catalog"
include("catalog-api", "catalog-domain", "catalog-server")
```

Each plugin automatically imports `platform("me.ahoo.wow:wow-bom:<version>")` and configures only its own project, keeping builds compatible with Gradle's configuration cache and isolated projects.

Load the Kotlin plugin once in the root `build.gradle.kts`:

<!-- sample: test/publication-consumer/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm") apply false
}
```

### 2. Configure the API module (`catalog-api/build.gradle.kts`)

<!-- sample: test/publication-consumer/catalog-api/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm")
    id("me.ahoo.wow.api")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    wowContract(project(":catalog-domain"))
    // The commands' constraints (@field:Positive, @field:NotBlank). wow-bom constrains Wow's own modules alone, so
    // the api module names the version, Spring Boot's.
    api("jakarta.validation:jakarta.validation-api:3.1.1")
}
```

`me.ahoo.wow.api` adds `wow-api`, packages the domain's compiled contract (`META-INF/wow/contract.json`), and generates `<Context>Contract` plus read-only `<State>View` types into the module's `contract` feature jar ([What the Compiler Generates](../guide/generated-code#the-contract-code-of-the-api-module)). Peer modules consume that generated contract via `wow.contract(...)` (or classifier `contract` in Maven).

### 3. Configure the domain module (`catalog-domain/build.gradle.kts`)

<!-- sample: test/publication-consumer/catalog-domain/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm")
    id("me.ahoo.wow")
}

kotlin {
    jvmToolchain(21)
}

wow {
    contractPackage = "com.example.catalog.api"
}

dependencies {
    api(project(":catalog-api"))
    // The aggregate test DSL, package me.ahoo.wow.test.
    testImplementation("me.ahoo.wow:wow-test")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
```

`me.ahoo.wow` adds `wow-kernel`, wires KSP with `wow-compiler`, generates aggregate models and JSON Schemas (`generateWowManifestFragment`), and validates Jackson minor alignment (`checkWowJackson`).

Key `wow { }` properties on domain modules:

| Property | Default | Purpose |
| --- | --- | --- |
| `contractPackage` | Required | Package for generated `<Context>Contract` and `<State>View` types that peer services import |
| `service` | None | Service name written into the contract and inherited by the merged service Manifest |
| `context` | Module's `@BoundedContext` | Explicit context override when needed |
| `alignJackson` | `true` | Aligns Jackson 3 (`tools.jackson.*`) on JVM class paths to Spring Boot's BOM unless declared directly ([Jackson](../operate/upgrades#jackson)) |
| `detektPurity` | `true` | Applies aggregate `decide`-purity rules (forbidding non-deterministic clock/random calls) when Detekt is applied |
| `queryLeaves` / `schemaOverrides` | Empty | Customize query traversal leaves or JSON Schemas for custom serializers ([Query fields](../guide/generated-code#query-fields), [Manifest](../guide/manifest#a-type-written-by-a-custom-serializer)) |

### 4. Configure the server module (`catalog-server/build.gradle.kts`)

<!-- sample: test/publication-consumer/catalog-server/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm")
    id("me.ahoo.wow.service")
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("com.example.catalog.server.CatalogServerKt")
}

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    implementation(project(":catalog-domain"))
    // The host: Spring Boot auto-configuration, the public routes and the internal port.
    implementation("me.ahoo.wow:wow-spring-boot")
    // A backend. Without one, the host runs in memory, on one node.
    implementation("me.ahoo.wow:wow-postgres")
    implementation("com.zaxxer:HikariCP")
    // A Bean Validation provider: the host then checks the commands' Jakarta constraints.
    implementation("org.springframework.boot:spring-boot-starter-validation")
}
```

With one plugin, `me.ahoo.wow.service` automatically generates and verifies:

- **Unified contract & docs:** `build/wow/manifest.json` (`mergeWowManifest`), `build/wow/openapi.json` (`generateWowOpenApi`), and `META-INF/wow/service.json` (which guards against running under a mismatched `spring.application.name`).
- **CI guardrails:** `checkWowManifest` against `manifest/baseline.json` (`updateWowManifestBaseline` updates it), `checkWowJackson`, and the `integrationTest` suite (`src/integrationTest/kotlin`).
- **Ready-to-deploy cloud artifacts:** `build/wow/helm/values.yaml`, Kustomize YAML under `build/wow/k8s/` (when `kubernetes { values }` is configured), and a multi-stage non-root `build/wow/docker/Dockerfile` ([Kubernetes](../operate/kubernetes)).

Additional `wow { }` options on the server module:

| Property | Default | Purpose |
| --- | --- | --- |
| `manifestBaseline` | `manifest/baseline.json` | Committed Manifest baseline for compatibility checks |
| `autoInitializeBaseline` | `true` | Writes an initial `manifest/baseline.json` locally when missing (and fails once so you review and commit it) |
| `kubernetes { values; namespace }` | None | Deployment values and namespace for rendering `build/wow/k8s/` ([With Kustomize](../operate/kubernetes#with-kustomize)) |
| `docker { baseImage; applicationName; javaOpts; appJarPatterns; outputFile }` | JDK 25, dist name, `-XX:+ExitOnOutOfMemoryError` | Overrides for `generateWowDockerfile` ([Container image](../operate/kubernetes#container-image)) |

Swap `wow-postgres` for `wow-mongo` to use MongoDB, add `wow-kafka` for cross-context communication, and add `wow-clickhouse` for warehouse datasets ([Host on Spring Boot](../guide/spring-boot#what-the-class-path-decides)).

## Name the context

Declare `@BoundedContext` once in the domain module:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/CatalogBoundedContext.kt -->

```kotlin
package me.ahoo.wow.example.eshop.catalog.domain

import me.ahoo.wow.api.annotation.BoundedContext

/**
 * Names the bounded context of this module's aggregates for the compiler. The name is declared here, once: the api
 * module's generated `EshopCatalogContract.NAME` comes from it.
 */
@BoundedContext(name = "eshop-catalog", description = "The eShop catalog: products, their brands and types")
object CatalogBoundedContext
```

Choose this name carefully: it prefixes every type name (`eshop-catalog.product.CreateProduct`), HTTP route (`/eshop-catalog/product/{id}/create-product`), Kafka topic (`wow.eshop-catalog.product.state`), and database table. Use lowercase letters, digits, and single hyphens starting with a letter (`eshop-catalog` — never dots or double hyphens).

## Write the domain and server

Place commands and events in `catalog-api`, place aggregate roots, states, error codes, and `aggregateSpec` tests in `catalog-domain` ([Write an Aggregate](../guide/aggregates), [Test Domain Code](../guide/testing)), and keep `catalog-server` minimal:

<!-- sample: test/publication-consumer/catalog-server/src/main/kotlin/com/example/catalog/server/CatalogServer.kt -->

```kotlin
package com.example.catalog.server

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication(proxyBeanMethods = false)
class CatalogServer

fun main(args: Array<String>) {
    runApplication<CatalogServer>(*args)
}
```

## Run it

Set `spring.application.name` in `application.yaml` to match your service name, supply your database configuration (or the `dev` profile for local in-memory testing), and start the node with `./gradlew :catalog-server:run`. Commands, state reads, and snapshot queries work exactly as in the [Quickstart](./quickstart#send-commands). Before shipping to production, review [Running Wow](../operate/).
