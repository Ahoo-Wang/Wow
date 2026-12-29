---
title: 快速开始
description: 两分钟运行内置银行服务示例，或在一个 Gradle 模块中从零构建聚合、单元测试、HTTP 路由、RFC 9457 业务拒绝与快照查询。
outline: deep
---

# 快速开始

在 Wow 中，你只需用纯 Kotlin 编写领域模型：命令、事件、状态与做出决定的聚合。编译器会在构建期将它们绑定为内核模型与 Manifest，Spring Boot 宿主据此自动提供 HTTP 路由、参数校验、RFC 9457 错误响应与快照查询——无需手写控制器或仓储层。

::: warning 预发布版本
Wow 10.0.0-rc.37 为预发布版本。在 10.0.0 正式发布前，API、配置项与存储格式仍可能调整。
:::

## 方式 A：两分钟直接跑起来 {#option-a-run-it-in-two-minutes}

本地已安装 JDK 21+？直接克隆仓库并以内存模式启动银行示例服务，无需任何外部中间件：

```bash
git clone https://github.com/Ahoo-Wang/Wow.git && cd Wow
./gradlew :quickstart:run
```

看到服务监听 `8080` 端口后，直接跳到下方[发送命令](#send-commands)体验接口。

## 方式 B：从零构建自己的服务 {#option-b-build-it-from-scratch}

### 环境准备 {#what-you-need}

- 构建需 **JDK 21+**；生产环境推荐 **JDK 25**（[JDK 说明](../operate/kubernetes#the-jdk)）。
- **Gradle 9** 与 Kotlin JVM 插件。Wow Gradle 插件会自动引入 KSP、`wow-compiler` 与 `wow-bom`。

### 1. 配置构建 {#_1-set-up-the-build}

创建 `settings.gradle.kts`：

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

创建 `build.gradle.kts`：

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    // 单模块服务插件：自动配置 KSP + wow-compiler、wow-bom、wow-kernel 与服务 Manifest。
    id("me.ahoo.wow.service") version "10.0.0-rc.37"
    application
}

kotlin {
    jvmToolchain(21)
}

// 服务名称，与 spring.application.name 及编译产出的 Manifest 保持一致。
wow {
    service = "bank-service"
}

application {
    mainClass.set("me.ahoo.wow.example.quickstart.BankServerKt")
}

// 开发 profile：内存存储、内部端口仅绑定回环地址、从请求头读取调用方身份。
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

Wow 插件连同 marker 一起发布到 Maven Central，因此 `pluginManagement` 必须包含 `mavenCentral()`。预发布版本需填写确切版本号（`10.0.0-rc.37`）。

### 2. 编写命令与事件 {#_2-write-the-commands-and-events}

用 `@BoundedContext` 声明一次限界上下文。命令和事件都是普通 Kotlin 数据类：命令无需携带聚合 ID（由路由路径传入），输入格式约束直接用标准 Jakarta Bean Validation 注解声明，在命令进入聚合前由准入层统一校验：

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

### 3. 编写状态与聚合 {#_3-write-the-state-and-the-aggregate}

`AccountState` 在纯函数 `onSourcing` 中根据事件演化状态；`Account` 在 `onCommand` 中基于最新状态做出决定，返回事件——若业务规则不满足，则调用 `reject(...)` 以声明过的 `@ErrorCode` 拒绝命令：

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

编译器会直接从返回类型推断每条命令可能产生的事件。更多多事件返回、异步检查与唯一键规则见[编写聚合](../guide/aggregates)。

### 4. 毫秒级单元测试 {#_4-test-it-in-milliseconds}

KSP 会在 `Account` 旁生成 `accountModel()`。`aggregateSpec` 直接在真实内核与内存日志上执行测试，无需启动 Spring 容器或数据库：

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

并发冲突、Saga、投影与定时任务的测试写法见[测试领域代码](../guide/testing)。

### 5. 启动服务 {#_5-run-the-service}

编写一个标准 Spring Boot 入口类，宿主会自动发现类路径上生成的模型并挂载全部路由：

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

添加 `src/main/resources/application.yaml`：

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

启动服务：

```bash
./gradlew run
```

服务会在 `8080` 端口暴露公开 HTTP API，并在 `9090` 端口监听内部集群通信端口（`dev` 模式下仅绑定回环地址）。开发模式下不带 `Wow-User` 的请求默认视为匿名调用方，方便本地调试；非开发模式下，若未配置真正的 `CallerResolver`（[提供和调用 HTTP API](../guide/http#who-the-caller-is)）并说明公开端口由谁授权（[说明由谁授权](../operate/security#say-who-authorizes)），宿主会直接拒绝启动。

## 发送命令 {#send-commands}

每条命令都会自动生成路由 `POST /<context>/<aggregate>/<id>/<command>`（kebab-case 命名）：

```bash
curl -X POST localhost:8080/bank/account/alice/open-account \
  -H 'Content-Type: application/json' -d '{"owner":"Alice"}'
curl -X POST localhost:8080/bank/account/alice/deposit \
  -H 'Content-Type: application/json' -d '{"amount":100}'
curl -X POST localhost:8080/bank/account/alice/withdraw \
  -H 'Content-Type: application/json' -d '{"amount":150}'
```

- `open-account` 与 `deposit` 会在快照更新完成后返回 `"status":"succeeded"` 及最新 `version`，因此紧接着的查询立即可见。
- `withdraw`（`150 > 100`）返回标准 **RFC 9457 `application/problem+json`**，状态码 `409`，错误码 `"code":"bank.account.insufficient-balance"`。

不合法的输入在准入层即被拦截，不会进入聚合：

```bash
curl -X POST localhost:8080/bank/account/alice/deposit \
  -H 'Content-Type: application/json' -d '{"amount":0}'
```

接口返回状态码 `400`、`"code":"wow.command.invalid"` 以及明细 `violations: [{"path":"amount","code":"positive","message":"must be greater than 0"}]`。

## 读取与查询 {#read-and-query}

无需手写任何投影或 SQL，即可直接读取聚合最新状态，并对全部快照执行结构化查询：

```bash
curl localhost:8080/bank/account/alice/state
curl -X POST localhost:8080/bank/account/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"gte","field":"state.balance","value":100}}'
```

第一条请求返回聚合状态信封（含 `state`: `{"balance":100,"owner":"Alice"}`、`version`: `2` 及元数据）；第二条在 `list` 下返回符合条件的快照记录。更多过滤、排序、分页与聚合指标见[查询快照](../guide/queries)。接入 PostgreSQL 或 MongoDB 后，这些查询由数据库原生执行（内存后端默认开启内存查询，可通过 `wow.query.memory.enabled: false` 关闭）。

## 你还免费获得了什么 {#see-what-else-you-got-for-free}

仅凭上面这几个 Kotlin 类，执行 `./gradlew assemble` 还会自动产出：

- **服务 Manifest（`build/wow/manifest.json`）**——统一描述所有命令、事件、业务错误码、状态 Schema 与查询能力。
- **OpenAPI 3.1 文档（`build/wow/openapi.json`）**——类路径引入 `springdoc-openapi-starter-webflux-ui` 后自动融合进 Swagger UI（`/swagger-ui.html`）。
- **强类型 TypeScript 客户端**——用 `wow-generator` 读取 `build/wow/manifest.json` 即可生成带类型校验的命令、状态与查询客户端（[生成客户端](../typescript/generate)）。
- **生产部署脚手架**——自动生成 Helm chart values（`build/wow/helm/values.yaml`）与多阶段非 root `Dockerfile`（`build/wow/docker/Dockerfile`）。

## 在 Kotlin 代码中发送命令 {#send-commands-from-kotlin-code}

应用内部注入 `CommandClient` 即可发送命令，同样经过完整的准入与校验链路：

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

`wait` 在等待计划完成后返回（默认等待快照落库）；`send` 在准入通过后立即返回（[调用其他服务](../guide/calling-services)）。

## 下一步：生产护栏与本地多服务联调 {#next-production-guardrails-local-multi-service-runs}

准备把项目纳入团队正式仓库时，可以按需开启以下能力：

- **在 CI 中锁住接口契约：** `./gradlew build` 会执行 `checkWowManifest`，将 `build/wow/manifest.json` 与提交在仓库里的 `manifest/baseline.json` 对比，防止意外引入破坏性变更（在未设置 `CI` 的本地构建中，若基线缺失，`checkWowManifest` 会先写出该文件但仍判失败，方便你评审并提交后重跑）。你也可以直接执行一次记录并提交基线：

```bash
./gradlew updateWowManifestBaseline
```

- **切换到 PostgreSQL 或 MongoDB：** 引入 `me.ahoo.wow:wow-postgres`（及 `com.zaxxer:HikariCP`）或 `me.ahoo.wow:wow-mongo`，以 `--args='--spring.profiles.active=postgres'`（或 `mongo`）启动。详见 [PostgreSQL](../operate/postgresql) 与 [MongoDB](../operate/mongodb)。
- **容器集成测试：** 插件会自动注册 `integrationTest` 源码集（`src/integrationTest/kotlin`，通过 `./gradlew integrationTest` 运行），与日常 `check` 隔离（[在真实存储上运行](../guide/testing-services#run-it-on-real-stores)）。

### 本地运行多个服务 {#run-several-services-locally}

借助 `wow-test-spring-boot` 提供的 `runWowLocal`（测试中用 `wowLocal { … }`），你可以把多个微服务拉起在同一个 JVM 里做本地开发、前端联调或端到端测试。各服务以 `dev` 模式运行在内存后端上，并共享同一份进程内主题，跨上下文 Saga 与事件流的行为与 Kafka 一致：

<!-- sample: fragment -->

```kotlin
fun main() = runWowLocal {
    service<InventoryServer>("eshop-inventory-service", listOf("eshop-inventory"), 8084, 9094)
    service<OrderingServer>("eshop-ordering-service", listOf("eshop-ordering"), 8083, 9093)
    service<BasketServer>("eshop-basket-service", listOf("eshop-basket"), 8082, 9092)
}
```

将被调用服务排在调用方之前，系统会自动为其注入对端内部地址（`wow.peers.<context>.url`）。加上 `-Dwow-local.ports=random` 可使用随机端口，加上 `-Dwow-local.exit-on-stdin-eof=true` 可在父进程关闭标准输入时自动退出。通过 Gradle `includeBuild` 组合的多仓服务即使都使用 `:domain` 子项目也能开箱共存，因为片段路径带有限界上下文前缀（`META-INF/wow/manifest/<context>/<module>.json`）；请为每个服务配置 `wow { service = "…" }`、为各被引入构建设置不同的 Maven `group`（或显式依赖替换），并通过 `properties` 传入各服务独立的 Spring 配置。完整的五服务配置见 [eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop)（`./gradlew :eshop-e2e:eshopLocal`）。

## 接下来读什么 {#where-to-go-next}

- **跨上下文端到端实战：** 在[端到端教程](./tutorial)中跟踪购物篮结账经过 Saga、投影与 TypeScript 前端。
- **多模块拆分与老项目接入：** 见[多模块布局与接入已有服务](./existing-project)。
- **理解核心心智模型：** 阅读[架构总览](../concepts/)与[从模型到视图、数据集与 AI](../concepts/views-datasets-ai)。
- **部署上线：** 查阅[运行 Wow](../operate/)与 [Kubernetes](../operate/kubernetes)。
- **示例源码：** 本页对应 [`examples/quickstart`](https://github.com/Ahoo-Wang/Wow/tree/main/examples/quickstart)。在 Wow 仓库之外独立建项目时，请直接使用上方的 `settings.gradle.kts` 与 `build.gradle.kts`，并为 `wow-bom` 与 Spring Boot BOM 之外的可选第三方依赖指定明确版本（例如 `org.springdoc:springdoc-openapi-starter-webflux-ui:3.3.0`）。
