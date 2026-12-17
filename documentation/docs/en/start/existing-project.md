---
title: Add Wow to an Existing Service
description: Lay a service out in api, domain and server modules, apply the Gradle plugin, name the context, and host the domain in a Spring Boot application.
outline: deep
---

# Add Wow to an Existing Service

The [Quickstart](./quickstart) fits a service in one module. A real service splits into three, so that other services can depend on its contract without its domain, and its domain on the kernel without the host. This page sets that up, with the eShop's catalog as the example; every service of the [eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop) has the same shape.

## What you need

- JDK 21 or later; JDK 25 to run in production ([The JDK](../operate/kubernetes#the-jdk)).
- Gradle 9 and the Kotlin JVM plugin 2.3 or later. Java sources work too: KSP reads them within the Kotlin compilation ([Write the Domain in Java](../guide/java)).
- Spring Boot 4 for the server, and Jackson 3 (`tools.jackson`) in domain code that touches JSON.

## Lay out the service

| Module | Holds | Plugin | Depends on |
| --- | --- | --- | --- |
| `catalog-api` | Commands, events and the values they carry: the context's contract | `me.ahoo.wow.api` | `wow-api` |
| `catalog-domain` | Aggregate roots, states, error codes, sagas, projections and reactors | `me.ahoo.wow` | `catalog-api`, `wow-kernel` |
| `catalog-server` | The Spring Boot application: the host, a backend, the domain's services as beans | `me.ahoo.wow.service` | `catalog-domain`, `wow-spring-boot`, a backend |

Other services depend on `catalog-api` only, never on the domain. A domain module depends on the kernel only, never on the runtime or the host. A service that no peer compiles against needs no api module: one module that applies `me.ahoo.wow.service` alone is its domain and its server, as the [quickstart](./quickstart) is.

## Set up the build

`settings.gradle.kts` names the Wow version once, as the version of its plugins:

```kotlin
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        kotlin("jvm") version "2.4.21"
        id("me.ahoo.wow") version "10.0.0-rc.28"
        id("me.ahoo.wow.api") version "10.0.0-rc.28"
        id("me.ahoo.wow.service") version "10.0.0-rc.28"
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

Each plugin adds `platform("me.ahoo.wow:wow-bom:<its version>")` and the Wow module of its role, so no Wow dependency carries a version. Each plugin configures its own module only, so the build may use Gradle's isolated projects and its configuration cache.

The root `build.gradle.kts` puts the Kotlin JVM plugin on the root class path once so subprojects share it rather than loading it separately:

<!-- sample: test/publication-consumer/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm") apply false
}
```

`catalog-api/build.gradle.kts` declares the domain module whose contract it carries:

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

`me.ahoo.wow.api` adds `wow-api`, assembles the contract of the domain modules it declares, `META-INF/wow/contract.json`, and compiles `<Context>Contract` and the `<State>View`s from it ([What the Compiler Generates](../guide/generated-code#the-contract-code-of-the-api-module)). The module's jar holds its types alone; the contract and its code are the module's feature `contract`, published within it as the jar of classifier `contract`. A service finds every api module's contract without a line; a module that uses another context's generated code asks for it with `wow.contract(...)`, and a Maven build adds the classifier `contract`. A domain module whose commands and events are in an api module that does not declare it fails to build, naming the line to add.

`catalog-domain/build.gradle.kts`:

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

Once the Kotlin JVM plugin is applied, `me.ahoo.wow`:

- adds `wow-kernel`, which the generated models and the binding index build on;
- applies KSP with `wow-compiler` of the plugin's version, so the module's aggregates compile into models and its part of the contract;
- completes that part with the JSON Schemas of the module's types (`generateWowManifestFragment`), and offers the contract its api module declares.

The `wow { }` block configures it:

| Property | Default | Means |
| --- | --- | --- |
| `alignJackson` | `true` | Aligns Jackson 3 (`tools.jackson.*`) on the module's JVM class paths to the version managed by its Spring Boot BOM in a non-published dependency scope, so libraries such as `springdoc 3.2` do not lift Jackson above Spring Boot's version; steps aside when `tools.jackson:jackson-bom` or a versioned `jackson-databind` is declared directly ([Jackson](../operate/upgrades#jackson)) |
| `context` | The module's one `@BoundedContext` | The context of the module's aggregates and processors |
| `contractPackage` | None: required | The package of the code the api module generates for the context (`<Context>Contract`), which other services import, so it is set once and kept whatever aggregates the module gains; a module with a context and none fails `generateWowContract`, naming the line to add ([What the Compiler Generates](../guide/generated-code#the-contract-code-of-the-api-module)) |
| `queryLeaves` | Empty | The classes, by JVM binary name, and the properties (`<class>#<name>`) where the query paths of the module's states end, for a class the compiler takes for a plain bean that Jackson writes otherwise; it changes nothing Wow's JSON writes or reads ([Query fields](../guide/generated-code#query-fields)) |
| `schemaOverrides` | Empty | A JSON Schema per JVM class name, for a type a custom serializer writes ([A type written by a custom serializer](../guide/manifest#a-type-written-by-a-custom-serializer)) |
| `service` | None | The service that hosts the module's contexts, which its contract names and the service's Manifest takes ([What the Compiler Generates](../guide/generated-code)) |

`catalog-server/build.gradle.kts`:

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
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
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

`me.ahoo.wow.service` does what `me.ahoo.wow` does for the server's own sources (its routes, sagas and projections; nothing when it has none), and:

- merges every part on the runtime class path into the service's Manifest, `build/wow/manifest.json` (`mergeWowManifest`), and writes its OpenAPI document (`generateWowOpenApi`);
- writes the service's name and the contexts it serves into the server's own resources, `META-INF/wow/service.json`, with the merge: the name its nodes must run under (below);
- writes the values of the `wow-service` Helm chart that the build knows, `build/wow/helm/values.yaml` (`generateWowHelmValues`, part of `assemble`): the service's name, the peers whose contracts are on its class path and its Manifest's route ([Kubernetes](../operate/kubernetes));
- renders the chart with those values and the deployment's into a Kustomize base of plain YAML, `build/wow/k8s/` (`generateWowKubernetes`, part of `assemble` once `kubernetes { values }` names a file), for `kubectl apply -k` ([With Kustomize](../operate/kubernetes#with-kustomize));
- writes a multi-stage non-root JVM Dockerfile into `build/wow/docker/Dockerfile` (`generateWowDockerfile`, part of `assemble`) from the service name, the Gradle distribution name, the chart `ports` values and any `wow { docker { … } }` overrides ([Container image](../operate/kubernetes#container-image));
- checks every build's Manifest against the committed baseline (`checkWowManifest`, part of `check`; `updateWowManifestBaseline` records it);
- checks that its runtime and test class paths resolve Jackson at a minor Wow's JSON is verified on, its modules at one minor (`checkWowJackson`, part of `check`, which `me.ahoo.wow` runs on a domain module's test class path too), and says what to change otherwise ([Upgrading](../operate/upgrades));
- registers the `integrationTest` test suite for the tests that run on containers, outside `check` ([Run it on real stores](../guide/testing-services#run-it-on-real-stores)).

The merged Manifest describes the service the contracts of its contexts name (`wow { service }` of their domain modules, its own included), which must agree, else the server's project path (`:catalog-server` is `catalog-server`), at the project's version. Its `wow { }` block adds:

| Property | Default | Means |
| --- | --- | --- |
| `manifestBaseline` | `manifest/baseline.json` | The committed baseline of the compatibility check |
| `kubernetes { values; namespace }` | None | The deployment's values files and namespace that `generateWowKubernetes` renders the chart with ([With Kustomize](../operate/kubernetes#with-kustomize)) |
| `docker { baseImage; applicationName; httpPort; internalPort; javaOpts; outputFile }` | JDK 25, distribution name, chart `ports` (`8080`/`9093`), `-XX:+ExitOnOutOfMemoryError`, `build/wow/docker/Dockerfile` | Overrides for `generateWowDockerfile` ([Container image](../operate/kubernetes#container-image)) |

The service has one name, the merged Manifest's: its peers find it by that name, its chart values carry it and its baseline records it. The server's configuration repeats it, in `spring.application.name`, or in `wow.service` when that is set. A node whose class path holds the server's `META-INF/wow/service.json` refuses to start under another name for the contexts it names. The refusal names the key that gave the running name and the line to change: `Set spring.application.name: catalog-server`, or a new name in the build. A server built without the plugin, with Maven for example, carries no such file, and nothing compares its name with its build's.

The host brings Spring Boot and WebFlux with it. Choose `wow-mongo` instead of `wow-postgres` for MongoDB, add `wow-kafka` to reach other contexts and `wow-clickhouse` for the warehouse ([Host on Spring Boot](../guide/spring-boot#what-the-class-path-decides)).

## Name the context

A domain module declares its bounded context once, on an object of its own:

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

The name is part of every type name (`eshop-catalog.product.CreateProduct`), every route (`/eshop-catalog/product/{id}/create-product`), every topic (`wow.eshop-catalog.product.state`) and every table, so choose it once. A context name is lower-case letters, digits and hyphens, starting with a letter, each hyphen between two letters or digits: `eshop-catalog`, never `eshop.catalog`, since a dot separates the parts of a type name, and never `eshop--catalog`, since a table's name reads `--` as the `__` that separates its parts. The compiler refuses a name that breaks the rule.

## Write the contract and the domain

The api module holds the commands and events, data classes without identity fields, their shape checked by Jakarta constraints ([Write an Aggregate](../guide/aggregates#write-the-commands)). The domain module holds the root, its state and its error codes, the rules that need the state ([Write an Aggregate](../guide/aggregates#write-the-root)), and tests them with the test DSL ([Test Domain Code](../guide/testing)).

## Write the server

The server is an ordinary Spring Boot application. The catalog's needs nothing more than its class:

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

Domain services the command functions take are beans of the application. A `DataSource` or `MongoClient` chooses the backend, the host's of `spring.datasource.url` or `spring.mongodb.uri` or the application's bean; without either, the host runs in memory only in a development profile ([Host on Spring Boot](../guide/spring-boot#choose-a-backend)). A `CallerResolver` bean authenticates callers, and outside development the host does not start without one ([Serve and Call the HTTP API](../guide/http#who-the-caller-is)).

## Run it

Once the server's `application.yaml` names the service as its build does (`spring.application.name`) and, as above, gives it a database or a development profile, `./gradlew :catalog-server:run` starts one node on this machine. Commands, state reads and queries are served as in the [Quickstart](./quickstart#send-commands). Before production, go through [Running Wow](../operate/).
