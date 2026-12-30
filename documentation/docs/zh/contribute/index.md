---
title: 代码库导览
description: Wow 仓库怎样组织，哪个模块可以依赖哪个模块，架构测试强制执行的规则，以及改动必须遵守的 API 级别。
---

# 代码库导览

Wow 仓库包含框架的 JVM 模块、TypeScript 包、平台服务、eShop 示例、文档站点和 Agent Skills。`main` 只包含 Wow 10：9.x 线位于 `v9` 分支。本页是地图；[AGENTS.md](https://github.com/Ahoo-Wang/Wow/blob/main/AGENTS.md) 说明怎样构建和测试、改动之前先读哪一页设计，[CONTRIBUTING.md](https://github.com/Ahoo-Wang/Wow/blob/main/CONTRIBUTING.md) 说明一个改动怎样合入。

## 布局 {#layout}

| 目录 | 包含 |
| --- | --- |
| `api/` | `:annotations`，稳定性标记（`@InternalWowApi`、`@ExperimentalWowApi`、`@WowSpi`）；`:api`，编程模型（注解、`Decision`、`DecideScope`、`StateEvent`）；`:manifest`，以普通数据表示的契约；`:query-api`，查询协议及其 Kotlin DSL |
| `compiler/` | `:compiler`，写出模型和 Manifest 片段的 KSP 处理器；`:gradle-plugin`，插件 `me.ahoo.wow`、`me.ahoo.wow.api` 与 `me.ahoo.wow.service`；`:manifest-tools`，补全并合并片段 |
| `core/` | `:spi`，后端实现的端口；`:kernel`，decide、evolve 和 append 循环；`:runtime`，节点（准入、路由、集群通道、执行器、订阅、等待）；`:reactor`，Reactor 适配器 |
| `query/` | `:query`，查询引擎；`:query-tck`，每个查询后端都要通过的契约 |
| `backends/` | 每种技术一个模块：`:postgres`、`:mongo`、`:elasticsearch`、`:clickhouse`、`:kafka` |
| `edge/` | `:http`，来自 Manifest 的路由；`:openapi`；`:client`，类型化的 HTTP 客户端；`:cosec`；`:observability` |
| `host/` | `:spring-boot`，组合节点的自动配置 |
| `extensions/` | `:cosid`、`:cocache-api`、`:cocache`、`:spring-cloud`、`:models`；`:gateway-affinity`，孵化中、不发布 |
| `migration/` | `:migrate-data`，导入 9.x 事件流 |
| `test/` | `:test-dsl`（制品 `wow-test`）、`:test-query`、`:test-spring-boot`、`:tck` 和 `:tck-containers`、`:test-matrix`（每个矩阵套件共用的框架）、`:simulation`（多个写者共用一份日志）、`:architecture`、基准测试、覆盖率报告 |
| `bom/` | `:bom`（`wow-bom`）和 `:wow-dependencies` |
| `platform/` | ops 服务与控制台、视图存储、分析目录、Wow Insights |
| `examples/` | eShop 的五个上下文及其 e2e 测试、快速开始 |
| `typescript/` | npm 包及其 Storybook，有自己的规则，见 `typescript/AGENTS.md` |
| `documentation/` | 站点（`docs/`）和设计记录（`designs/`） |
| `skills/` | 七个 Agent Skills |

Gradle 项目名不带 `wow-` 前缀（`core/kernel` 中的 `:kernel`）；构建把每个项目发布为 `wow-<name>`。

## 依赖方向 {#dependency-direction}

```mermaid
flowchart BT
    ANN[annotations]
    API[api] --> ANN & QAPI
    QAPI[query-api] --> ANN
    MAN[manifest] --> ANN & API
    COMP[compiler] --> API & MAN
    SPI[spi] --> API & QAPI
    KER[kernel] --> SPI
    RT[runtime] --> KER & MAN
    RX[reactor] --> SPI
    Q[query] --> QAPI & SPI & MAN
    BE[backends] --> SPI
    BE -. 查询后端 .-> Q
    HTTP[http] --> RT & Q
    OAPI[openapi] --> MAN
    HOST[spring-boot] --> RT & HTTP
    TEST[test-dsl] --> KER
    TCK[tck] --> SPI
```

权威的列表是 `:architecture` 中的 `ArchitectureRules.ALLOWED_PROJECT_DEPENDENCIES`。它的测试保证的规则包括：

- `:query-api` 只依赖本身无依赖的 `:annotations`，不导入任何 JSON 库；`:manifest` 建立在 `:api` 之上，不导入 JSON 库，也不导入协程。`:api` 多了两个库，各有一个理由：协程的 `Flow`，它的 `QueryApi` 用它流式返回行；Jackson 的树类型（`tools.jackson.databind.node`），自由形状内容的唯一形状。不指明类的读取，即按聚合类型读状态，或读到模型里没有类的事件，结果是 `ObjectNode`，进程内与 HTTP 下一样。`:api` 不导入 Jackson 的其他部分，也不导入任何框架。
- 内核对集群、订阅、等待或驱动一无所知；运行时只依赖协程和 Jackson，不依赖 Spring、Reactor 或驱动。
- 后端依赖 `:spi`，提供查询时还依赖 `:query`；后端之间从不相互依赖。
- 契约、内核、运行时、查询引擎、客户端、后端，以及除 Spring Cloud 的两个（`:spring-cloud` 和 `:gateway-affinity`）之外的扩展，都不导入 Reactor；后端也不导入 Spring。
- 只有 `:spring-boot`、`:test-spring-boot` 和 `:analytics-catalog-client` 在运行时依赖 Spring Boot。自带 `AutoConfiguration.imports` 的模块可以用 `compileOnly` 引入 Spring Boot，只用它的绑定器和条件注解；其他框架模块都不能使用它。
- eShop 的 domain 和 API 模块从不触及运行时，每个应用都针对公开 API 编译：只有 `InternalOptInTest` 列出的声明选择使用 `@InternalWowApi`，每个都写明理由。
- 生产源码中没有兼容代码：没有 `@Deprecated` 声明、没有 `compat(...)` 标记、没有 9.x 类型或已删除的 9.x 项目。
- Wow 自己的路由在路径里除聚合 id 外不放数据：`:http` 的路由声明的路径变量，以及 `:http` 或 `:spring-boot` 读取的路径变量，只能是聚合 id 或 Manifest 声明的名字（聚合、命令、数据集），所以租户、所有者或任何长度由数据决定的值都放在请求体里（`RouteSegmentRules`）。应用在自己的服务路由上声明的路径变量由应用负责。

`./gradlew :architecture:test` 运行它们，`:check` 包含它。

## API 级别 {#api-levels}

已发布模块的每个公开声明，都是公开、`@ExperimentalWowApi`、`@WowSpi` 或 `@InternalWowApi` 之一（[API 级别](../reference/api-levels)）。只有自己模块使用的声明是 `internal`；Wow 的模块之间共享但不做任何承诺的声明是 `@InternalWowApi`。每个已发布库模块（契约并非 JVM 库签名的 `:migrate-data` 与 `:manifest-tools` 除外）的 ABI 转储 `<module>/api/<module>.api` 记录前三个级别；公开签名改变而转储没有改变时，`:check` 失败：`./gradlew updateKotlinAbi` 会重写转储，差异与改动一起审查。

## 下一步 {#where-to-go-next}

- [测试层次](./testing)：改动需要哪些测试，以及 CI 关卡。
- [编写后端](./backends)：SPI 及其契约测试。
- [设计记录](./design-records)：代码为什么是现在的样子。
- [文档治理](./documentation)：每类文档放在哪里。
