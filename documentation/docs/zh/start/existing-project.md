---
title: 多模块布局与接入已有服务
description: 在已有 Spring Boot 服务中渐进引入 Wow，或按 api、domain、server 三个 Gradle 模块组织生产级 Wow 服务。
outline: deep
---

# 多模块布局与接入已有服务

[快速开始](./quickstart)把所有代码放在了一个 Gradle 模块里。在真实团队落地时，通常有两条路径：

1. **在已有 Spring Boot 服务中渐进引入 Wow**——保留现有接口与数据库，按限界上下文逐个迁移。
2. **按生产级三模块（`api` / `domain` / `server`）组织新服务**——对外仅发布轻量的契约包，让领域层完全不依赖 Spring 与数据库驱动。

## 环境要求 {#prerequisites}

- 构建需 **JDK 21+**；生产环境推荐 **JDK 25**（[JDK 说明](../operate/kubernetes#the-jdk)）。
- **Gradle 9** 与 **Kotlin JVM 2.3+**（领域模型使用 Kotlin 编写）。
- 服务端使用 **Spring Boot 4.2+**（WebFlux），领域代码中涉及 JSON 序列化时使用 **Jackson 3**（`tools.jackson`；见[最低支持环境](../operate/upgrades#minimum-supported-environment)）。

## 方式一：在已有 Spring Boot 服务中渐进引入 Wow {#option-1-adopt-wow-inside-an-existing-spring-boot-service}

引入 Wow 不需要一次性重写整个系统。`wow-spring-boot` 会复用应用现有的基础设施，让新写的 Wow 限界上下文与原有业务接口和平共存：

1. **在服务端模块应用 `me.ahoo.wow.service` 插件**（或新建独立的 `<context>-domain` 模块并作为依赖引入）。
2. **复用现有数据库：** 引入 `me.ahoo.wow:wow-postgres`（自动复用现有 `DataSource` Bean 或 `spring.datasource.url`）或 `me.ahoo.wow:wow-mongo`（复用现有 `MongoClient` 或 `spring.mongodb.uri`）。Wow 只管理自身带上下文前缀的表或集合（`<context>__*`），不会干扰原有表结构（[在 Spring Boot 上运行](../guide/spring-boot#choose-a-backend)）。
3. **与现有 HTTP 接口共存：** Wow 将聚合的命令与查询路由挂载在 WebFlux 的 `/<context>/<aggregate>/…` 路径下，原有 Controller 照常工作；已有领域服务继续作为普通 Spring Bean 注入到命令函数或 Saga 中。
4. **对接现有鉴权与授权体系：** 提供一个 `CallerResolver` Bean，将现有安全上下文（JWT、网关请求头或 CoSec）映射为 Wow 的调用方身份与租户/归属范围（[提供和调用 HTTP API](../guide/http#who-the-caller-is)）；在非开发环境下，若请求不由 CoSec 决定，还需说明公开端口由谁授权（[说明由谁授权](../operate/security#say-who-authorizes)）。
5. **按上下文逐步演进：** 优先从并发冲突多、需要完整审计历史或跨步编排的核心域切入；老代码可通过 `CommandClient` 调用新聚合，平滑完成过渡。

## 方式二：生产级三模块布局（`api` / `domain` / `server`） {#option-2-production-multi-module-layout-api-domain-server}

当多个服务需要彼此协作时，将每个服务拆分为三个 Gradle 模块（[eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop) 的全部五个服务都采用这一布局）：

| 模块 | 包含内容 | Gradle 插件 | 依赖 |
| --- | --- | --- | --- |
| `catalog-api` | 命令、事件与共享值对象（上下文公开契约） | `me.ahoo.wow.api` | `wow-api` |
| `catalog-domain` | 聚合根、状态、错误码、Saga、投影与反应器 | `me.ahoo.wow` | `catalog-api`、`wow-kernel` |
| `catalog-server` | Spring Boot 宿主、存储后端、鉴权解析器与业务 Bean | `me.ahoo.wow.service` | `catalog-domain`、`wow-spring-boot`、存储后端 |

其他服务只依赖 `catalog-api`，绝不依赖 `catalog-domain`；领域模块只依赖 `wow-kernel`，完全不接触 Spring 或驱动。如果当前服务没有对端按契约编译，用单模块 `me.ahoo.wow.service`（如[快速开始](./quickstart)）即可。

### 1. 在 `settings.gradle.kts` 中统一锁定插件版本 {#_1-pin-plugin-versions-once-in-settings-gradle-kts}

```kotlin
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        kotlin("jvm") version "2.4.21"
        id("me.ahoo.wow") version "10.0.0-rc.37"
        id("me.ahoo.wow.api") version "10.0.0-rc.37"
        id("me.ahoo.wow.service") version "10.0.0-rc.37"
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

每个插件都会自动引入对应版本的 `platform("me.ahoo.wow:wow-bom:<version>")`，且只配置自身所在子模块，天然兼容 Gradle 配置缓存与 Isolated Projects。

在根 `build.gradle.kts` 中声明一次 Kotlin 插件供子模块共享：

<!-- sample: test/publication-consumer/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm") apply false
}
```

### 2. 配置 API 模块（`catalog-api/build.gradle.kts`） {#_2-configure-the-api-module-catalog-api-build-gradle-kts}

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

`me.ahoo.wow.api` 自动引入 `wow-api`，打包领域模块编译出的契约（`META-INF/wow/contract.json`），并生成 `<Context>Contract` 与只读的 `<State>View` 放入该模块的 `contract` feature jar 中（[编译器生成什么](../guide/generated-code#the-contract-code-of-the-api-module)）。其他服务通过 `wow.contract(...)` 引用该契约包（Maven 中使用 `contract` classifier）。

### 3. 配置领域模块（`catalog-domain/build.gradle.kts`） {#_3-configure-the-domain-module-catalog-domain-build-gradle-kts}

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

`me.ahoo.wow` 自动引入 `wow-kernel`、配置 KSP 与 `wow-compiler`，生成聚合模型与 JSON Schema（`generateWowManifestFragment`），并在 `check` 中校验 Jackson 次版本一致性（`checkWowJackson`）。

领域模块常用 `wow { }` 配置项：

| 属性 | 默认值 | 用途 |
| --- | --- | --- |
| `contractPackage` | 必填 | 生成 `<Context>Contract` 与 `<State>View` 的包名，供对端服务导入，设定后保持稳定 |
| `service` | 无 | 写入契约的服务名，并由合并后的服务 Manifest 继承 |
| `context` | 模块内的 `@BoundedContext` | 需要时显式指定所属上下文 |
| `alignJackson` | `true` | 自动把类路径上的 Jackson 3（`tools.jackson.*`）对齐到 Spring Boot BOM 版本；显式声明 Jackson BOM 时自动退让（[Jackson 升级说明](../operate/upgrades#jackson)） |
| `detektPurity` | `true` | 模块启用 Detekt 时自动挂载聚合 `decide` 纯度规则（拦截非确定性的时钟或随机数调用） |
| `queryLeaves` / `schemaOverrides` | 空 | 为自定义序列化类型指定查询路径终止类或自定义 JSON Schema（[查询字段](../guide/generated-code#query-fields)、[Manifest](../guide/manifest#a-type-written-by-a-custom-serializer)） |

### 4. 配置服务端模块（`catalog-server/build.gradle.kts`） {#_4-configure-the-server-module-catalog-server-build-gradle-kts}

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

仅靠 `me.ahoo.wow.service` 插件，构建即可自动生成并校验：

- **统一契约与接口文档：** 合并产出 `build/wow/manifest.json`（`mergeWowManifest`）、`build/wow/openapi.json`（`generateWowOpenApi`）与 `META-INF/wow/service.json`（启动时核对 `spring.application.name`，防止服务名写错）。
- **CI 护栏：** 对照 `manifest/baseline.json` 执行兼容性检查（`checkWowManifest`，通过 `updateWowManifestBaseline` 更新基线）、Jackson 版本检查（`checkWowJackson`），并注册独立的容器集成测试套件 `integrationTest`（`src/integrationTest/kotlin`）。
- **开箱即用的云原生交付物：** 自动生成 `build/wow/helm/values.yaml`、Kustomize YAML（配置 `kubernetes { values }` 后输出到 `build/wow/k8s/`），以及多阶段非 root `build/wow/docker/Dockerfile`（[Kubernetes 部署](../operate/kubernetes)）。

服务端模块额外的 `wow { }` 配置项：

| 属性 | 默认值 | 用途 |
| --- | --- | --- |
| `manifestBaseline` | `manifest/baseline.json` | 兼容性检查对照的基线文件路径 |
| `autoInitializeBaseline` | `true` | 本地构建发现基线缺失时自动写出初始 `manifest/baseline.json`（并报错提醒你评审后提交） |
| `kubernetes { values; namespace }` | 无 | 渲染 `build/wow/k8s/` 所用的部署 values 与命名空间（[配合 Kustomize](../operate/kubernetes#with-kustomize)） |
| `docker { baseImage; applicationName; javaOpts; appJarPatterns; outputFile }` | JDK 25、分发包名、`-XX:+ExitOnOutOfMemoryError` | 覆盖 `generateWowDockerfile` 的默认镜像参数（[容器镜像](../operate/kubernetes#container-image)） |

将 `wow-postgres` 换成 `wow-mongo` 即可切换 MongoDB；引入 `wow-kafka` 即可跨上下文通信；引入 `wow-clickhouse` 即可启用数仓与数据集查询（[在 Spring Boot 上运行](../guide/spring-boot#what-the-class-path-decides)）。

## 命名限界上下文 {#name-the-context}

在领域模块中声明一次 `@BoundedContext`：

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

上下文名称会成为所有类型名（`eshop-catalog.product.CreateProduct`）、HTTP 路由（`/eshop-catalog/product/{id}/create-product`）、Kafka 主题（`wow.eshop-catalog.product.state`）和数据库表名的前缀，务必一次性定好。命名规则为小写字母、数字与单个连字符，必须以字母开头（如 `eshop-catalog`，不可包含 `.` 或 `--`）。

## 编写领域与启动类 {#write-the-domain-and-server}

将命令和事件放入 `catalog-api`，把聚合根、状态、错误码与 `aggregateSpec` 测试放在 `catalog-domain`（[编写聚合](../guide/aggregates)、[测试领域代码](../guide/testing)），`catalog-server` 只需保留极简的 Spring Boot 启动类：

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

## 启动运行 {#run-it}

在 `application.yaml` 中将 `spring.application.name` 设为与构建一致的服务名，配置数据库连接（或使用 `dev` profile 做本地内存验证），随后运行 `./gradlew :catalog-server:run`。命令发送、状态读取与快照查询方式与[快速开始](./quickstart#send-commands)完全一致。上线前请核对[运行 Wow](../operate/)。
