---
title: 在 Spring Boot 上运行
description: "在 Spring Boot 宿主上运行服务：按类路径自动装配、后端选择、应用自定义 Bean 扩展点，以及启动期严格配置校验。"
outline: deep
---

# 在 Spring Boot 上运行

手动装配一个事件溯源服务往往意味着上百行样板代码——数据库连接、HTTP 控制器、订阅循环、健康探针与配置检查。借助 `wow-spring-boot`，你的应用入口类可以完全留空：只需把领域模块和目标后端放到类路径上，宿主就会自动装配所有路由、存储、Sink，并在启动期严格校验每一项配置。

本页说明宿主如何按类路径完成装配，以及应用可以通过哪些扩展点接入。

## 应用入口 {#the-application}

eShop 的 catalog 服务是最精简的示例：仅有一个空的应用类。

<!-- sample: examples/eshop/catalog/catalog-server/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogServer.kt -->

```kotlin
package me.ahoo.wow.example.eshop.catalog.server

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * The eShop's catalog service on the Wow host: the host finds the product model through `eshop-catalog-domain`'s binding
 * index and serves its routes on the public port and the cluster on the internal one. It runs on the memory backend.
 */
@SpringBootApplication(proxyBeanMethods = false)
class CatalogServer

fun main(args: Array<String>) {
    runApplication<CatalogServer>(*args)
}
```

它的构建依赖 catalog 的领域模块和宿主：

<!-- sample: examples/eshop/catalog/catalog-server/build.gradle.kts#dependencies -->

```kotlin
dependencies {
    implementation(project(":eshop-catalog-domain"))
    implementation("me.ahoo.wow:wow-spring-boot")
    // Swagger UI over the service's routes (/swagger-ui.html): the host merges Wow's document into springdoc's.
    implementation("org.springdoc:springdoc-openapi-starter-webflux-ui")
    // A Bean Validation provider: the host checks each command's constraints with it.
    implementation("org.springframework.boot:spring-boot-starter-validation")
    // Actuator's health endpoint, which the host gives the node's readiness and liveness: the
    // deployment's probes read /actuator/health/readiness and /actuator/health/liveness.
    implementation("org.springframework.boot:spring-boot-health")
    implementation("org.springframework.boot:spring-boot-actuator-autoconfigure")
    // Traces and metrics on the node's seams, through the OpenTelemetry Java agent when the
    // deployment attaches one (deploy/eshop-*: the OpenTelemetry Operator's annotation), a no-op otherwise.
    implementation("me.ahoo.wow:wow-observability")
    // The `postgres` profile: the host runs on PostgreSQL when the application gives it a DataSource, and serves the
    // snapshot queries there, with the indexes the product's state declares.
    implementation("me.ahoo.wow:wow-postgres")
    // The pool the host makes of `spring.datasource.*` in the postgres profile.
    runtimeOnly("com.zaxxer:HikariCP")
    // The `mongo` profile: the host runs on MongoDB when the Mongo URI is set.
    implementation("me.ahoo.wow:wow-mongo")
    // The `search` and `search-only` profiles, MongoDB with the products' snapshots copied to or kept only on
    // Elasticsearch, over the client Spring Boot's Elasticsearch support makes of `spring.elasticsearch.uris`.
    implementation("me.ahoo.wow:wow-elasticsearch")
    implementation("org.springframework.boot:spring-boot-elasticsearch")
    // The `cosec` profile, behind the CoSec gateway: CoSec's gateway mode reads the principal the gateway verified
    // from its CoSec-Identity header, and wow-cosec's resolver makes it the caller.
    implementation("me.ahoo.wow:wow-cosec")
    implementation(libs.cosec.spring.boot)
    implementation(libs.cosec.webflux)
    testImplementation("me.ahoo.wow:wow-test-spring-boot")
    // The springdoc bridge's acceptance: the document checked against the OpenAPI 3.1 schema.
    testImplementation(libs.json.schema.validator)
}
```

宿主模块为 `me.ahoo.wow:wow-spring-boot`，基于 Spring WebFlux。它与所有其他 Wow 模块的版本统一由 BOM `me.ahoo.wow:wow-bom` 管理。

## 类路径决定什么 {#what-the-class-path-decides}

只要类路径上引入了对应模块，宿主就会按需自动装配（需要配置项的模块同时结合配置生效）：

| 模块 | 自动装配的能力 |
| --- | --- |
| `wow-postgres` | 基于应用 `DataSource` 的 PostgreSQL 后端 |
| `wow-mongo` | 基于应用 `MongoClient` 的 MongoDB 后端 |
| `wow-kafka` | 配置 `wow.kafka.bootstrap-servers` 后启用 Kafka 传输：跨上下文的发布事件流、命令与回执（[Kafka](../operate/kafka)） |
| `wow-clickhouse` | ClickHouse 数仓 Sink 与数据集查询（[ClickHouse](../operate/clickhouse)） |
| `wow-elasticsearch` | `elasticsearch` 存储类型（用于快照及其查询）以及事件流检索索引 Sink |
| `wow-observability` | 节点关键路径的链路追踪与指标 |
| `wow-cosec` | 公开路由的 CoSec 认证与授权（[保护部署](../operate/security)）；10.0 阶段为实验性特性，将在后续 10.x 次版本中移除实验标记 |
| `wow-cosid` | 基于 CosId 的聚合 ID 生成器 |
| `wow-reactor` | 支持返回 Reactor `Mono` 与 `Flux` 的处理函数 |

当类路径包含 Spring Boot Actuator 时，宿主会自动把节点健康状态注册到就绪（readiness）与存活（liveness）探针分组（[部署模型](../operate/topology#starting-and-stopping)）。

## 宿主装配什么 {#what-the-host-assembles}

- **领域模型**：类路径上的每个领域模块都包含编译期生成的绑定索引。宿主自动加载模型，从应用 Bean 中注入领域服务依赖，并将各模块的 Manifest 片段合并为完整的服务 Manifest。可通过 `wow.contexts.include` 和 `wow.contexts.exclude` 指定当前节点承载的上下文（默认承载全部）。
- **存储**：为每个上下文初始化事件日志、快照与定时器存储（按下方规则选择后端）。
- **双端口**：在应用的 WebFlux 服务器上暴露公开 HTTP 路由，同时在独立端口 `wow.internal.port` 上启动内部服务端口，承载集群通道、等待信号与服务间同步调用和读取（[部署模型](../operate/topology#two-ports)）。开发 profile 下内部端口默认绑定 `127.0.0.1`（除非通过 `wow.internal.host` 指定其他地址）。
- **订阅与 Sink**：自动拉起绑定索引中列出的所有处理器订阅，以及类路径模块提供的 Sink。
- **生命周期**：按“存储就绪 → 绑定内部端口 → 加入集群节点”的顺序启动，停止时按严格逆序优雅退出。

## 选择后端 {#choose-a-backend}

当配置未显式声明命名存储实例时，由 `wow.backend` 决定数据后端：

| `wow.backend` | 节点行为 |
| --- | --- |
| `auto`（默认） | 检测到 `DataSource` 时选用 PostgreSQL，检测到 `MongoClient` 时选用 MongoDB（无论是应用自定义 Bean，还是宿主根据 `spring.datasource.url` / `spring.mongodb.uri` 自动创建的）。两者同时存在时拒绝启动，要求通过 `wow.backend` 明确指定 |
| `postgres`、`mongo` 或社区存储提供者类型 | 强制使用指定后端；缺少所需依赖或 Bean 时拒绝启动 |
| `memory` | 显式启用内存后端：仅限单节点运行，进程退出后数据即消失 |

在 `auto` 模式下，如果两个存储 Bean 都不存在，节点默认拒绝启动；仅当激活了开发 profile（`wow.dev-profiles`）时才会回退到内存后端并输出警告（绑定回环地址 `wow.internal.host` 并不等同于开发模式）。生产节点绝不会意外退回到内存存储。

当服务需要将不同聚合分散存放到多个存储中时，可在 `wow.stores.<name>` 下声明命名存储实例（指定 `type` 如 `postgres`、`mongo`、`elasticsearch`、`memory` 及其底层 Bean），然后按需绑定：

- **默认与按聚合指定主存储**：配置 `wow.log.store`、`wow.snapshot.store`，或按聚合类型配置 `wow.aggregates.[<context>.<aggregate>].log.store` 与 `.snapshot.store`。
- **独立查询副本**：配置 `query.snapshot.store` 可将快照同步复制到另一存储供查询使用（布局示例见 [PostgreSQL](../operate/postgresql)）；配置 `query.events.store` 指向 Elasticsearch 存储时，宿主会自动启动 Sink 为事件建立索引（[Elasticsearch](../operate/elasticsearch#store-combinations)）。
- **存储选型建议**：参见[选择存储](../operate/choosing-storage)——默认推荐使用 MongoDB，按需搭配 Elasticsearch 作为检索副本。

`wow.ddl` 控制存储是否自动创建表、集合与索引（默认 `auto`）、仅校验结构（`validate`）还是跳过（`none`）。即便设为 `none`，存储仍会拒绝无法读取的已记录格式；启用[覆盖快照](../operate/postgresql#covered-snapshots)的 PostgreSQL 存储若缺少可用的 `wow_database_life` 表也会拒绝启动。

## 应用提供的 Bean {#beans-the-application-gives}

如果应用定义了以下 Bean，宿主会自动接管；未定义时则使用框架默认实现：

| Bean | 作用 |
| --- | --- |
| 领域服务 | 按类型自动注入命令函数与处理器参数，也可通过 `@DependencyName` 按名称指定 |
| `CallerResolver` | 将已认证主体解析为调用方身份。未定义时，开发 profile（`wow.dev-profiles`）下回退为读取开发请求头；其他环境下节点拒绝启动（无论绑定什么地址） |
| `AccessPolicy` | 基于聚合 `@Access` 访问属性声明读写访问策略（[归属与访问](./ownership#write-an-access-policy)） |
| `CommandAuthorizer` | 决定是否允许调用方向目标聚合发送命令 |
| `ReadAuthorizer` | 在执行任何读取之前决定是否允许调用方读取模型——涵盖查询、状态读取、追踪及模型描述（[授权读取](../operate/security#authorize-reads)） |
| `ServiceRouteAuthorizer` | 决定是否允许调用方调用某个 `@ServiceRoute`（[服务路由](./service-routes#who-may-call-it)） |
| `CommandTransformer`、`CommandValidator` | 在命令进入决定前执行改写或校验 |
| `ProblemMapper` | 将 HTTP 路由上抛出的应用自定义异常映射为 RFC 9457 Problem（[HTTP API](../reference/http#mapped-failures)） |
| `GlobalIdGenerator`、`AggregateIdGenerator` | 生成全局请求 ID 与聚合 ID；按类型可通过 `wow.aggregates.[<context>.<aggregate>].id-generator` 指定 |
| `FailureClassifier`、`FailureDescriber` | 对订阅处理函数的异常进行分类与摘要描述（[失败与重试](./failures)） |
| Bean Validation 实现（`spring-boot-starter-validation`） | 在准入阶段校验命令体的 Jakarta 约束，不通过时返回 `wow.command.invalid`（400）（[编写聚合](./aggregates#check-its-shape)） |
| `Observer`、`QueryObserver` | 监听节点的运行阶段、关键事件（例如命令被拒绝）与查询执行 |

开发 profile 之外，且请求不由 CoSec 决定时，只有应用说明了命令、读取和 `@ServiceRoute` 路由各由谁授权，宿主才会启动：每一类给一个授权器 Bean，对所有人开放的给该类型的 `ALLOW_ALL`（[说明由谁授权](../operate/security#say-who-authorizes)）。

面向应用的扩展钩子（`CallerResolver`、`AccessPolicy`、各类授权器、转换器、校验器、`ProblemMapper`，以及 `MaskStrategyResolver`、`QueryCountCache`、`ParkedNotifier` 与 `WowOpenApiSecurity`）均属于稳定公开 API；`QueryCountCache` 本身也是，但构建它（以 `SnapshotWriteCheckpoint` 调用 `QueryCountCache.of`）用到 Wow 的 SPI（`@WowSpi`），需要 `@OptIn(WowSpi::class)`。宿主同时接管的底层运行时与后端扩展点——`GlobalIdGenerator`、`AggregateIdGenerator`、`FailureClassifier`、`FailureDescriber`、`Observer`、`CommandCaller`、`QueryFilter`、`QueryObserver`、`DatasetVisibility`、`DatasetPolicyResolver`、`PeerDiscovery`（同时带 `@ExperimentalWowApi`）以及存储/传输/Sink 提供者（`StoreProvider`、`TransportProvider`、`SinkProvider`）——标注为 `@WowSpi`：10.x 次版本可能会扩展这些 SPI（例如为观察者新增回调阶段，参见[API 级别](../reference/api-levels)），因此实现类需标注 `@OptIn(WowSpi::class)` 以免编译器告警，并在升级前查阅对应扩展点的发布说明。

大多数扩展点支持按顺序（`@Order`、`Ordered` 或 `@Priority`）注册多个 Bean，涵盖各类授权器、转换器、校验器、`ProblemMapper`、观察者、失败分类器/描述器、查询过滤器与查询观察者：

- **所有授权器都会参与校验（`CommandAuthorizer`、`ReadAuthorizer`、`ServiceRouteAuthorizer`）。** 仅当全部 `CommandAuthorizer` 都放行时命令才被允许；按顺序首个拒绝的授权器立即决定结果，后续不再询问。“允许”仅表示“无异议”而非覆盖其他授权器，且不存在弃权语义：只关注特定场景的授权器（例如按 `caller.service` 控制服务身份权限）对其职责之外的命令应直接放行。开启 `wow.cosec.authorizer.enabled` 后，CoSec 授权器也会加入该链。未注册任何授权器时，在这样的节点能启动的地方，普通命令默认放行，但 Wow 的运维命令（定时任务控制、快照重建、停放条目操作）除外——公开端口与运维路由会一律拒绝这些操作，除非显式注册了运维授权器（`CommandAuthorizer.operational { … }` 或 CoSec 授权器，[授权命令](../operate/security#authorize-commands)）。
- **所有读取授权器都会参与校验**，规则与命令授权器相同：全部放行才允许读取，首个拒绝即生效。校验覆盖公开端口、对端服务读取以及以调用方身份发起的进程内读取；不携带调用方身份的受信任进程内代码除外。
- **所有观察者都会按顺序收到通知。** 单个 `Observer` 抛出异常（包括 `Error`）只会跳过该观察者本次回调，绝不会导致命令失败，也不影响其他观察者。节点会记录警告日志说明异常类与观察者类名：首次立即输出，之后每个观察者每分钟至多输出一次并附带被折叠的次数。

六个扩展点为单实例（节点至多接受**一个**生效 Bean）：`CallerResolver`、`GlobalIdGenerator`、`MaskStrategyResolver`、`DatasetVisibility`（[脱敏与可见性](../reference/masking-and-visibility)）、`CommandCaller` 与 `QueryCountCache`。若同一扩展点存在多个 Bean，启动会失败并列出冲突的扩展点与 Bean 名称；请用 `@Primary` 指定唯一生效项。

## 启动期严格配置校验 {#configuration-is-checked}

Spring 默认只绑定已识别的键而静默忽略未知键，这会导致拼写错误的配置悄然失效。Wow 宿主在启动时会对照类路径上的配置元数据及各存储提供者声明的选项，严格校验所有 `wow.*` 配置项与 `WOW_` 环境变量，拒绝任何未被读取的键：

- 未知键会直接阻止启动并报错定位：拼错的配置项会导致默认值悄然生效（而某些默认值可能过于宽松）。旧版本的配置键同样会被拒绝，错误信息会指向迁移指南的配置对照页；未引入对应模块时的配置键（例如未引入 `wow-cosid` 却配置了 `wow.cosid.*`）则会明确提示缺少的模块名。
- 对于映射类配置（如 `wow.aggregates`、`wow.stores`、`wow.callers`、`wow.peers`），校验会递归深入到每一个叶子键。
- 无效的配置值，以及被 Spring 归一化为同名的重复映射项，同样会阻止启动（[键会被检查](../operate/configuration#keys-are-checked)）。

Wow 分组下的环境变量（如 `WOW_KAFKA_…`）执行相同校验。完整清单见[配置项](../reference/configuration)。

## 启动运行 {#run-it}

通过 `./gradlew bootRun` 或应用 `main` 函数即可启动节点。未配置 `DataSource` 或 `MongoClient` 时，数据会保存在内存中（仅开发 profile 允许）。未配置 Kafka 时，只要当前服务不需要跨上下文主题即可正常启动，启动日志会提示未启用事件流发布；开发环境下则自动改用 JVM 内存主题（[服务什么时候需要 Kafka](../operate/kafka#when-a-service-needs-kafka)）。生产环境部署要求见[部署模型](../operate/topology)。

公开端口的所有路由默认均需认证，包括 `GET /wow/openapi` 以及开启 `wow.http.manifest.enabled` 后的 `GET /wow/manifest`（默认关闭）：未携带调用方身份的请求一律返回 401（`wow.auth.unauthenticated`）。开发环境下可通过开发身份请求头传入调用方（[调用方是谁](./http#who-the-caller-is)）。在 `cosec` profile 下部署于 CoSec 网关之后的节点信任网关转发的 `CoSec-Identity` 请求头：本地调试或直连测试时，可使用 `wow-cosec` 的 `CoSecIdentity("alice", listOf("buyer")).headers()` 按 CoSec 规范构造请求头（[把网关放在前面](../operate/security#put-the-gateway-in-front)）。
