---
title: 不用 Spring 运行
description: 说明 10.0 中哪些 Wow 能力可以完全脱离 Spring 运行（领域模块、测试与跨服务客户端），以及为什么承载完整服务目前仍需 Spring Boot 宿主。
---

# 不用 Spring 运行

框架绑定不该侵入你的领域模型，也不该强迫每个 JVM 调用方引入 Spring。Wow 的内核、运行时、存储后端、测试 DSL 与类型化 HTTP 客户端均为零 Spring 依赖的纯 Kotlin 代码——你的领域模块、单元测试与跨服务调用方可以在任意 JVM 应用中直接运行，而 Spring Boot 仅负责最外层的服务宿主装配。

在 10.0 中，Spring Boot 是唯一受支持的完整服务宿主。本页说明哪些部分可脱离 Spring 独立运行，哪些部分仍需要宿主承载。

## 脱离 Spring 运行 {#without-spring}

- **领域模块**：构成服务的 `api` 与 `domain` 模块仅依赖 `wow-api` 和 `wow-kernel`，编译期生成的模型不包含任何 Spring 类型，领域 JAR 可直接复用到任何 JVM 应用中。
- **领域测试**：`wow-test` 提供的 `aggregateSpec`、`sagaSpec` 及处理器规格测试直接在内存存储与标准 JUnit 环境中运行生成模型（[测试领域代码](./testing)）。
- **调用其他服务**：`WowClient` 基于 JDK 原生 `HttpClient`，类路径完全不引入 Spring 即可根据 `*-api` 契约 JAR 向对端发送命令，并通过 HTTP 读取快照、事件、数据集与状态：

<!-- sample: fragment -->

```kotlin
val client = WowClient.service(
    "basket-service",
    EndpointResolver.of(emptyMap(), mapOf("ordering" to URI.create("http://ordering:9090"))),
)
client.commands.of(caller).wait(SubmitOrder(items), to = OrderingContract.Order.ref(tenant, orderId))
```

## 仍需宿主承载的部分 {#what-still-takes-the-host}

对外承载完整服务——包括 HTTP 路由、包含订阅/定时器/集群的服务节点以及读取侧——需要协调多个运行时组件。在 10.0 中，负责装配这些组件的核心类（服务节点、查询引擎以及提供状态读取与查询的读取门面）均属于内部 API（`@InternalWowApi`），应用无法在不显式引入内部 API 的前提下自行装配节点，而任何版本都不承诺保留内部 API 的兼容性（[API 级别](../reference/api-levels)）。同时，HTTP 路由模块 `wow-http` 构建在 Spring WebFlux 之上。

因此，完整服务需要运行在 Spring Boot 宿主上（[在 Spring Boot 上运行](./spring-boot)），由宿主负责将配置映射到各组件并管理其生命周期。存储生命周期同样由宿主负责（“谁打开、谁关闭”）：停止节点（`ServiceNode.stop`）只会关闭网关、执行器与日志而不会关闭存储；宿主会在节点及读查询全部停止后，按打开的逆序逐一关闭所有存储（启动中途失败时也会回收已打开的存储）。未来若引入其他框架宿主，也需承担相同职责。用于支持其他宿主的公开装配 API 可能会在后续 10.x 版本中推出；在此之前，无法使用 Spring Boot 的应用可以将领域逻辑与客户端保留在 Wow 中，并通过独立的 Spring Boot 服务对外承载运行。
