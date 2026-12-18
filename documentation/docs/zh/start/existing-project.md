---
title: 在已有服务中引入 Wow
description: 把服务按 api、domain 和 server 三个模块组织，应用 Gradle 插件，命名上下文，并在 Spring Boot 应用中承载领域。
outline: deep
---

# 在已有服务中引入 Wow

[快速开始](./quickstart)把服务放在一个模块里。真实的服务会拆成三个模块，这样其他服务可以只依赖它的契约而不依赖它的领域，它的领域也只依赖内核而不依赖宿主。本页以 eShop 的 catalog 为例完成这样的设置；[eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop) 的每个服务都是这个形状。

## 你需要什么 {#what-you-need}

- JDK 21 或更高版本；生产环境在 JDK 25 上运行（[JDK](../operate/kubernetes#the-jdk)）。
- Gradle 9 和 Kotlin JVM 插件 2.3 或更高版本。Java 源码也可以：KSP 在 Kotlin 编译中读取它们（[用 Java 编写领域](../guide/java)）。
- 服务器需要 Spring Boot 4，处理 JSON 的领域代码需要 Jackson 3（`tools.jackson`）。

## 组织服务 {#lay-out-the-service}

| 模块 | 包含 | 插件 | 依赖 |
| --- | --- | --- | --- |
| `catalog-api` | 命令、事件以及它们携带的值：上下文的契约 | `me.ahoo.wow.api` | `wow-api` |
| `catalog-domain` | 聚合根、状态、错误码、Saga、投影和反应器 | `me.ahoo.wow` | `catalog-api`、`wow-kernel` |
| `catalog-server` | Spring Boot 应用：宿主、一个后端，以及作为 Bean 的领域服务 | `me.ahoo.wow.service` | `catalog-domain`、`wow-spring-boot`、一个后端 |

其他服务只依赖 `catalog-api`，从不依赖领域模块。领域模块只依赖内核，从不依赖运行时或宿主。没有对端按其契约编译的服务不需要 api 模块：只应用 `me.ahoo.wow.service` 的一个模块就是它的领域和服务器，[快速开始](./quickstart)即是如此。

## 准备构建 {#set-up-the-build}

`settings.gradle.kts` 只写一次 Wow 版本，即其插件的版本：

```kotlin
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        kotlin("jvm") version "2.4.21"
        id("me.ahoo.wow") version "10.0.0-rc.32"
        id("me.ahoo.wow.api") version "10.0.0-rc.32"
        id("me.ahoo.wow.service") version "10.0.0-rc.32"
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

每个插件都会加上 `platform("me.ahoo.wow:wow-bom:<其版本>")` 和其角色的 Wow 模块，所以 Wow 依赖都不写版本。每个插件只配置自己所在的模块，所以构建可以使用 Gradle 的 isolated projects 和配置缓存。

根目录的 `build.gradle.kts` 把 Kotlin JVM 插件放在根类路径上一次，让各子模块共享它，而不是各自重复加载：

<!-- sample: test/publication-consumer/build.gradle.kts -->

```kotlin
plugins {
    kotlin("jvm") apply false
}
```

`catalog-api/build.gradle.kts` 声明它携带其契约的领域模块：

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

`me.ahoo.wow.api` 加上 `wow-api`，组装所声明的领域模块的契约（`META-INF/wow/contract.json`），并由此编译 `<Context>Contract` 与各个 `<State>View`（[编译器生成什么](../guide/generated-code#the-contract-code-of-the-api-module)）。模块的 jar 只装它的类型；契约及其代码是模块的特性 `contract`，在同一模块内以分类器为 `contract` 的 jar 发布。服务无需写一行就能找到每个 api 模块的契约；用到另一个上下文生成代码的模块用 `wow.contract(...)` 索取，Maven 构建加上分类器 `contract`。领域模块的命令和事件所在的 api 模块没有声明它时，构建失败，并写出要加的那一行。

`catalog-domain/build.gradle.kts`：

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

应用 Kotlin JVM 插件之后，`me.ahoo.wow`：

- 加上 `wow-kernel`，生成的模型和绑定索引建立在它之上；
- 应用 KSP 和插件同版本的 `wow-compiler`，把模块的聚合编译为模型和它的那部分契约；
- 用模块中类型的 JSON Schema 补全这部分（`generateWowManifestFragment`），并提供给声明它的 api 模块。

`wow { }` 块用于配置它：

| 属性 | 默认值 | 含义 |
| --- | --- | --- |
| `alignJackson` | `true` | 在非发布的依赖作用域中把模块 JVM 类路径上的 Jackson 3（`tools.jackson.*`）对齐到其 Spring Boot BOM 管理的版本，避免 `springdoc 3.2` 等依赖把 Jackson 抬升到 Spring Boot 版本之上；显式声明了 `tools.jackson:jackson-bom` 或带版本号的 `jackson-databind` 时不干预（[Jackson](../operate/upgrades#jackson)） |
| `context` | 模块中唯一的 `@BoundedContext` | 模块中的聚合和处理器所属的上下文 |
| `contractPackage` | 无：必填 | api 模块为上下文生成的代码（`<Context>Contract`）所在的包，别的服务从这里 import，所以设一次就保持不变，不随模块增加聚合而变；模块有上下文却没设时 `generateWowContract` 失败，并给出要加的那一行（[编译器生成什么](../guide/generated-code#the-contract-code-of-the-api-module)） |
| `queryLeaves` | 空 | 模块各状态的查询路径止于的类（写 JVM 二进制名）与属性（`<类>#<名>`），用于编译器当成普通 bean、Jackson 却另行写出的类；它不改变 Wow 的 JSON 写出和读入的任何内容（[查询字段](../guide/generated-code#query-fields)） |
| `schemaOverrides` | 空 | 每个 JVM 类名对应一个 JSON Schema，用于由自定义序列化器写出的类型（[由自定义序列化器写出的类型](../guide/manifest#a-type-written-by-a-custom-serializer)） |
| `service` | 无 | 承载模块上下文的服务，写进其契约，服务的 Manifest 也取这个名字（[编译器生成什么](../guide/generated-code)） |

`catalog-server/build.gradle.kts`：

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

`me.ahoo.wow.service` 对服务器自己的源码（它的路由、Saga 和投影；没有则什么也不做）做 `me.ahoo.wow` 做的事，并且：

- 把运行时类路径上的各部分合并成服务的 Manifest，即 `build/wow/manifest.json`（`mergeWowManifest`），并写出它的 OpenAPI 文档（`generateWowOpenApi`）；
- 在合并的同时，把服务名和它提供的上下文写进服务器自己的资源 `META-INF/wow/service.json`：这就是它的节点必须使用的名字（见下文）；
- 写出构建所知道的 `wow-service` Helm chart 的 values，即 `build/wow/helm/values.yaml`（`generateWowHelmValues`，属于 `assemble`）：服务名、类路径上有契约的对端，以及 Manifest 的路由（[Kubernetes](../operate/kubernetes)）；
- 用这些 values 和部署的 values 把 chart 渲染成纯 YAML 的 Kustomize base，即 `build/wow/k8s/`（`generateWowKubernetes`，一旦 `kubernetes { values }` 写了文件就属于 `assemble`），供 `kubectl apply -k` 使用（[配合 Kustomize](../operate/kubernetes#with-kustomize)）；
- 根据服务名、Gradle 分发包名称、chart 的 `ports` values 与 `wow { docker { … } }` 覆写项，把多阶段非 root JVM 的 Dockerfile 写到 `build/wow/docker/Dockerfile`（`generateWowDockerfile`，属于 `assemble`）（[容器镜像](../operate/kubernetes#container-image)）；
- 每次构建都对照提交到仓库的基线检查 Manifest（`checkWowManifest`，属于 `check`；`updateWowManifestBaseline` 记录基线）；
- 检查运行时与测试类路径解析到的 Jackson 是 Wow 的 JSON 验证过的次版本，且其模块属于同一次版本（`checkWowJackson`，属于 `check`；`me.ahoo.wow` 也在领域模块的测试类路径上运行它），否则说明要改什么（[升级](../operate/upgrades)）；
- 注册测试套件 `integrationTest`，供在容器上运行的测试使用，不属于 `check`（[在真实存储上运行](../guide/testing-services#run-it-on-real-stores)）。

合并后的 Manifest 描述其上下文的契约写明的服务（各领域模块的 `wow { service }`，包括它自己的），这些名字须一致，否则以服务器的项目路径命名（`:catalog-server` 即 `catalog-server`），版本取项目的版本。它的 `wow { }` 块另有：

| 属性 | 默认值 | 含义 |
| --- | --- | --- |
| `manifestBaseline` | `manifest/baseline.json` | 兼容检查使用的、提交到仓库的基线 |
| `kubernetes { values; namespace }` | 无 | `generateWowKubernetes` 渲染 chart 所用的部署 values 文件与命名空间（[配合 Kustomize](../operate/kubernetes#with-kustomize)） |
| `docker { baseImage; applicationName; httpPort; internalPort; javaOpts; outputFile }` | JDK 25、分发包名、chart `ports`（`8080`/`9093`）、`-XX:+ExitOnOutOfMemoryError`、`build/wow/docker/Dockerfile` | `generateWowDockerfile` 的覆写项（[容器镜像](../operate/kubernetes#container-image)） |

服务只有一个名字，即合并后的 Manifest 的名字：对端按这个名字找到它，chart 的 values 带着它，基线记录它。服务器的配置重复这个名字，写在 `spring.application.name` 里，设置了 `wow.service` 时则写在 `wow.service` 里。类路径上有服务器的 `META-INF/wow/service.json` 的节点，对其中写明的上下文以别的名字运行时会拒绝启动。拒绝信息指明给出运行名字的那个键，以及要改的那一行：`Set spring.application.name: catalog-server`，或者在构建里改名。不用这个插件构建的服务器（例如用 Maven）没有这个文件，也就没有什么会把它的名字和构建的名字相比较。

宿主会带上 Spring Boot 和 WebFlux。用 MongoDB 时，选择 `wow-mongo` 而不是 `wow-postgres`；访问其他上下文时加上 `wow-kafka`，使用数仓时加上 `wow-clickhouse`（[在 Spring Boot 上运行](../guide/spring-boot#what-the-class-path-decides)）。

## 命名上下文 {#name-the-context}

领域模块在它自己的一个 object 上声明一次它的限界上下文：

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

这个名字是每个类型名（`eshop-catalog.product.CreateProduct`）、每个路由（`/eshop-catalog/product/{id}/create-product`）、每个主题（`wow.eshop-catalog.product.state`）和每张表的一部分，所以只选一次。上下文名由小写字母、数字和连字符组成，以字母开头，每个连字符都夹在两个字母或数字之间：要写 `eshop-catalog`，绝不能写 `eshop.catalog`，因为点用来分隔类型名的各个部分；也不能写 `eshop--catalog`，因为表名会把 `--` 读作分隔各部分的 `__`。编译器会拒绝违反这条规则的名字。

## 编写契约和领域 {#write-the-contract-and-the-domain}

api 模块包含命令和事件，它们是不带身份字段的数据类，其形状由 Jakarta 约束检查（[编写聚合](../guide/aggregates#write-the-commands)）。领域模块包含根、它的状态和它的错误码，即需要状态的规则（[编写聚合](../guide/aggregates#write-the-root)），并用测试 DSL 测试它们（[测试领域代码](../guide/testing)）。

## 编写服务器 {#write-the-server}

服务器是一个普通的 Spring Boot 应用。catalog 的服务器只需要它的应用类：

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

命令函数接收的领域服务是应用的 Bean。`DataSource` 或 `MongoClient` 决定后端，可以是宿主用 `spring.datasource.url` 或 `spring.mongodb.uri` 建的，也可以是应用自己的 Bean；两者都没有时，宿主只在开发 profile 中才在内存中运行（[在 Spring Boot 上运行](../guide/spring-boot#choose-a-backend)）。`CallerResolver` Bean 认证调用方，开发环境之外没有它宿主不会启动（[提供和调用 HTTP API](../guide/http#who-the-caller-is)）。

## 运行 {#run-it}

服务器的 `application.yaml` 按构建的名字写明服务名（`spring.application.name`），并如上所述给它一个数据库或开发环境的 profile 之后，`./gradlew :catalog-server:run` 在这台机器上启动一个节点。命令、状态读取和查询的提供方式与[快速开始](./quickstart#send-commands)中相同。上线生产之前，过一遍[运行 Wow](../operate/)。
