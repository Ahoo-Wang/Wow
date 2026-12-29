---
title: Quickstart
description: Run a working Wow service in two minutes, or build a bank account service from scratch in one Gradle module — from domain code and tests to HTTP routes, RFC 9457 rejections, and snapshot queries.
outline: deep
---

# Quickstart

In Wow you write your domain in plain Kotlin: commands, events, state, and an aggregate that decides. The compiler binds them into models and a Manifest at build time, and the Spring Boot host turns them into HTTP routes, validation, RFC 9457 error responses, and snapshot queries — with no controller or repository to write.

::: warning Pre-release
Wow 10.0.0-rc.37 is a pre-release. Its API, configuration, and stored formats may still change before 10.0.0.
:::

## Option A: Run it in two minutes

Already have JDK 21+ installed? Clone the repository and start the sample bank service in memory with zero external dependencies:

```bash
git clone https://github.com/Ahoo-Wang/Wow.git && cd Wow
./gradlew :quickstart:run
```

Once it listens on port `8080`, jump straight to [Send commands](#send-commands) below.

## Option B: Build it from scratch

### What you need

- **JDK 21+** to build; **JDK 25** is recommended in production ([The JDK](../operate/kubernetes#the-jdk)).
- **Gradle 9** with the Kotlin JVM plugin. The Wow Gradle plugin automatically applies KSP, `wow-compiler`, and `wow-bom`.

### 1. Set up the build

Create `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "bank"
```

Create `build.gradle.kts`:

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    // One-module service plugin: wires KSP + wow-compiler, wow-bom, wow-kernel, and the service Manifest.
    id("me.ahoo.wow.service") version "10.0.0-rc.37"
    application
}

kotlin {
    jvmToolchain(21)
}

// Service name used by spring.application.name and the compiled Manifest.
wow {
    service = "bank-service"
}

application {
    mainClass.set("me.ahoo.wow.example.quickstart.BankServerKt")
}

// Development profile: in-memory store, loopback-only internal port, header-based caller identity.
tasks.named<JavaExec>("run") {
    systemProperty("spring.profiles.include", "dev")
}

dependencies {
    implementation("me.ahoo.wow:wow-spring-boot")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    testImplementation("me.ahoo.wow:wow-test")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("me.ahoo.test:fluent-assert-core:1.3.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
```

The plugin and its marker live on Maven Central, so `pluginManagement` needs `mavenCentral()`. Pre-releases require an exact version (`10.0.0-rc.37`).

### 2. Write the commands and events

Declare the bounded context once with `@BoundedContext`. Commands and events are plain Kotlin data classes. A command carries no aggregate ID (the route provides it), and input shape rules use standard Jakarta Bean Validation annotations checked at admission before the aggregate runs:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Bank.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import jakarta.validation.constraints.Positive
import me.ahoo.wow.api.annotation.BoundedContext
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.Summary

@BoundedContext(name = "bank", description = "Accounts and their balances")
object BankBoundedContext

@CreateAggregate
@Summary("Open an account")
data class OpenAccount(val owner: String)

@Summary("Deposit money")
data class Deposit(@field:Positive val amount: Long)

@Summary("Withdraw money")
data class Withdraw(@field:Positive val amount: Long)

@Summary("An account was opened")
data class AccountOpened(val owner: String)

@Summary("Money was deposited")
data class Deposited(val amount: Long)

@Summary("Money was withdrawn")
data class Withdrawn(val amount: Long)
```

### 3. Write the state and the aggregate

`AccountState` evolves purely from events via `onSourcing`. `Account` decides each command in `onCommand` against the latest state and returns events — or calls `reject(...)` with a declared `@ErrorCode` when a business rule fails:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.decide.reject

class AccountState {
    var owner: String = ""
        private set
    var balance: Long = 0
        private set

    fun onSourcing(event: AccountOpened) {
        owner = event.owner
    }

    fun onSourcing(event: Deposited) {
        balance += event.amount
    }

    fun onSourcing(event: Withdrawn) {
        balance -= event.amount
    }
}

@AggregateRoot
class Account(private val state: AccountState) {
    fun onCommand(command: OpenAccount): AccountOpened = AccountOpened(command.owner)

    fun onCommand(command: Deposit): Deposited = Deposited(command.amount)

    fun onCommand(command: Withdraw): Withdrawn {
        if (command.amount > state.balance) {
            reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
        }
        return Withdrawn(command.amount)
    }

    /** The codes it rejects with, by local name: the Manifest and its answers say `bank.account.insufficient-balance`. */
    object Rejections {
        @ErrorCode(description = "The balance does not cover the withdrawal.", status = 409)
        const val INSUFFICIENT_BALANCE = "insufficient-balance"
    }
}
```

The compiler infers each command's produced events from its return type. See [Write an Aggregate](../guide/aggregates) for multi-event decisions, async checks, and unique keys.

### 4. Test it in milliseconds

KSP generates `accountModel()` beside `Account`. `aggregateSpec` executes it on the real Wow kernel with an in-memory log — no Spring context or database needed:

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import me.ahoo.test.asserts.assert
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

class AccountSpec {
    private val model = accountModel()

    @Test
    fun `opening an account names its owner`() = aggregateSpec(model, id = "alice") {
        whenCommand(OpenAccount("Alice")) {
            expectEvents(AccountOpened("Alice"))
            expectState { owner.assert().isEqualTo("Alice") }
        }
    }

    @Test
    fun `a deposit adds to the balance`() = aggregateSpec(model, id = "alice") {
        given(AccountOpened("Alice"))
        whenCommand(Deposit(100)) {
            expectEvents(Deposited(100))
            expectState { balance.assert().isEqualTo(100) }
        }
    }

    @Test
    fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
        given(AccountOpened("Alice"), Deposited(100))
        whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
        whenCommand(Withdraw(30)) {
            expectEvents(Withdrawn(30))
            expectState { balance.assert().isEqualTo(70) }
        }
    }
}
```

```bash
./gradlew test
```

See [Test Domain Code](../guide/testing) for conflict tests, sagas, projections, and schedules.

### 5. Run the service

Add a standard Spring Boot entry point. The host discovers the compiled models on the class path and wires every route automatically:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/BankServer.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication(proxyBeanMethods = false)
class BankServer

fun main(args: Array<String>) {
    runApplication<BankServer>(*args)
}
```

Add `src/main/resources/application.yaml`:

<!-- sample: examples/quickstart/src/main/resources/application.yaml -->

```yaml
spring:
  application:
    name: bank-service
server:
  port: 8080
wow:
  # One node, its data in memory: for trying the service out, not for production. The `mongo` profile keeps it on
  # MongoDB, the `postgres` profile on PostgreSQL (application-mongo.yaml, application-postgres.yaml).
  internal:
    port: 9090
```

Start the server:

```bash
./gradlew run
```

The server listens on port `8080` (public HTTP API) and `9090` (loopback-only internal port in `dev`). In `dev`, requests without `Wow-User` run as anonymous so you can try routes immediately; outside `dev`, the host refuses to start without a real `CallerResolver` ([Serve and Call the HTTP API](../guide/http#who-the-caller-is)) and a statement of who authorizes its public port ([Say who authorizes](../operate/security#say-who-authorizes)).

## Send commands {#send-commands}

Every command automatically gets a route `POST /<context>/<aggregate>/<id>/<command>` (kebab-case):

```bash
curl -X POST localhost:8080/bank/account/alice/open-account \
  -H 'Content-Type: application/json' -d '{"owner":"Alice"}'
curl -X POST localhost:8080/bank/account/alice/deposit \
  -H 'Content-Type: application/json' -d '{"amount":100}'
curl -X POST localhost:8080/bank/account/alice/withdraw \
  -H 'Content-Type: application/json' -d '{"amount":150}'
```

- `open-account` and `deposit` return `"status":"succeeded"` and the new `version` once the snapshot holds the commit, so an immediate read sees the update.
- `withdraw` (`150 > 100`) returns an **RFC 9457 `application/problem+json`** response with HTTP `409` and `"code":"bank.account.insufficient-balance"`.

Invalid command input is rejected at admission before reaching the aggregate:

```bash
curl -X POST localhost:8080/bank/account/alice/deposit \
  -H 'Content-Type: application/json' -d '{"amount":0}'
```

This returns HTTP `400` with `"code":"wow.command.invalid"` and `violations: [{"path":"amount","code":"positive","message":"must be greater than 0"}]`.

## Read and query

Without writing a single projection or SQL query, you can read any aggregate's current state and run structured queries over all snapshots:

```bash
curl localhost:8080/bank/account/alice/state
curl -X POST localhost:8080/bank/account/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"gte","field":"state.balance","value":100}}'
```

The first returns the aggregate's state envelope (`state`: `{"balance":100,"owner":"Alice"}`, `version`: `2`, and metadata); the second returns matching snapshot records under `list`. See [Query Snapshots](../guide/queries) for filtering, sorting, paging, and aggregations. On PostgreSQL or MongoDB, the database executes these queries natively (and on the memory backend, in-memory query execution is enabled by default; set `wow.query.memory.enabled: false` to disable it).

## See what else you got for free

From those same Kotlin classes, `./gradlew assemble` also generates:

- **Service Manifest (`build/wow/manifest.json`)** — the single contract describing every command, event, rejection code, state schema, and query capability.
- **OpenAPI 3.1 (`build/wow/openapi.json`)** — automatically merged into Swagger UI (`/swagger-ui.html`) when `springdoc-openapi-starter-webflux-ui` is on the class path.
- **Typed TypeScript client** — run `wow-generator` against `build/wow/manifest.json` to generate strongly typed command, state, and query clients ([Generate a Client](../typescript/generate)).
- **Deployment artifacts** — Helm chart values (`build/wow/helm/values.yaml`) and a multi-stage non-root `Dockerfile` (`build/wow/docker/Dockerfile`).

## Send commands from Kotlin code

Inside a service, inject `CommandClient` to send commands through the exact same admission pipeline as HTTP:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Teller.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.result.CommandResult
import org.springframework.stereotype.Service

/** Deposits from application code, through the host's [CommandClient]: the same admission as the HTTP routes. */
@Service
class Teller(private val commands: CommandClient) {
    suspend fun deposit(accountId: String, amount: Long): CommandResult = commands.wait(Deposit(amount), accountId)
}
```

`wait` resolves once the wait plan completes (snapshot by default); `send` returns as soon as the command passes admission ([Call Other Services](../guide/calling-services)).

## Next: Production guardrails & local multi-service runs

When you move from trying Wow out to a real repository:

- **Lock your API contract in CI:** `./gradlew build` runs `checkWowManifest`, which compares `build/wow/manifest.json` against `manifest/baseline.json` so breaking changes cannot slip into a release (in a local build without `CI` set, `checkWowManifest` writes the missing file first and still fails so you can review and commit it). You can also record the baseline explicitly and commit it:

```bash
./gradlew updateWowManifestBaseline
```

- **Switch to PostgreSQL or MongoDB:** Add `me.ahoo.wow:wow-postgres` (+ `com.zaxxer:HikariCP`) or `me.ahoo.wow:wow-mongo` and run with `--args='--spring.profiles.active=postgres'` (or `mongo`). See [PostgreSQL](../operate/postgresql) and [MongoDB](../operate/mongodb).
- **Container integration tests:** The plugin registers an `integrationTest` source set (`src/integrationTest/kotlin`, run via `./gradlew integrationTest`) apart from `check` ([Run it on real stores](../guide/testing-services#run-it-on-real-stores)).

### Run several services locally {#run-several-services-locally}

A multi-service Wow system can run inside a single JVM for local development, frontend integration, or end-to-end tests using `runWowLocal` (or `wowLocal { … }` in tests) from `wow-test-spring-boot`. Every service runs in `dev` mode on the in-memory backend and shares one set of in-memory topics so cross-context sagas and streams flow just as they do on Kafka:

<!-- sample: fragment -->

```kotlin
fun main() = runWowLocal {
    service<InventoryServer>("eshop-inventory-service", listOf("eshop-inventory"), 8084, 9094)
    service<OrderingServer>("eshop-ordering-service", listOf("eshop-ordering"), 8083, 9093)
    service<BasketServer>("eshop-basket-service", listOf("eshop-basket"), 8082, 9092)
}
```

List called services before their callers so each service receives its peers' internal URLs (`wow.peers.<context>.url`). Pass `-Dwow-local.ports=random` for ephemeral ports and `-Dwow-local.exit-on-stdin-eof=true` to stop automatically when a parent test runner closes stdin. Polyrepo builds that share subproject paths such as `:domain` (combined via Gradle `includeBuild`) coexist on one classpath out of the box because fragments are namespaced under their bounded context (`META-INF/wow/manifest/<context>/<module>.json`); set `wow { service = "…" }` on each service, give included builds distinct Maven `group`s (or explicit dependency substitutions), and pass per-service Spring settings via `properties`. See [eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop) (`./gradlew :eshop-e2e:eshopLocal`) for a complete five-service setup.

## Where to go next

- **Two contexts end to end:** Follow a basket checkout across sagas, projections, and a TypeScript frontend in the [Tutorial](./tutorial).
- **Multi-module or existing Spring Boot app:** See [Multi-Module & Existing Service Adoption](./existing-project).
- **Mental model:** Read [Architecture Overview](../concepts/) and [Views, Datasets & AI](../concepts/views-datasets-ai).
- **Deploy it:** Go through [Running Wow](../operate/) and [Kubernetes](../operate/kubernetes).
- **Sample source:** This guide is backed by [`examples/quickstart`](https://github.com/Ahoo-Wang/Wow/tree/main/examples/quickstart). For a standalone project outside the Wow repo, use the `settings.gradle.kts` and `build.gradle.kts` above and specify explicit versions for optional third-party libraries outside `wow-bom` and Spring Boot's BOM (such as `org.springdoc:springdoc-openapi-starter-webflux-ui:3.3.0`).
