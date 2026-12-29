---
title: 一份契约：Manifest
description: Wow 如何在构建期从 Kotlin 领域模型编译出唯一一份 Manifest 契约，让 HTTP 路由、OpenAPI、TypeScript 客户端、视图、跨服务调用与 AI 工具彻底零漂移。
---

# 一份契约：Manifest

在常见的微服务研发流程里，同一套服务结构要被维护成五六份副本：后端控制器、手写 OpenAPI 注解、前端 TypeScript 类型、跨服务客户端接口、表格列定义以及 AI 工具参数 Schema。只要后端改了一个字段名或加了一个错误码，线上总有某个消费方悄悄出错。

Wow 在构建期直接从 Kotlin 领域模型编译出**唯一一份权威契约——Manifest**，并由此派生出所有消费端接口。领域模型改一次，路由、客户端、视图、跨服务校验与兼容性检查全部同步更新。

## Manifest 描述什么 {#what-the-manifest-describes}

Manifest 是一份由编译器生成的 JSON 文档，以稳定逻辑名（`context.aggregate.Name`）和基于 Jackson 生成的真实 JSON Schema 描述服务中的每个限界上下文：

- **聚合**：状态 JSON Schema、快照开关、归属模式（`OWNER` / `TENANT`）与支持的生命周期命令。
- **命令**：逻辑名、请求体 Schema、创建语义、可能产出的事件及 HTTP 路由。
- **事件**：逻辑名、`@Alias` 历史别名、修订号与事件 Schema。
- **查询与订阅**：可查询字段以及每个 `@Projection`、`@Saga` 和 `@Reactor`（含 Saga 派生的命令）。
- **发布的事件流与服务路由**：Kafka 主题名（及是否附带完整状态），以及上下文用 `@ServiceRoute` 声明的自定义接口。
- **错误码**：框架内置 `wow.*` 错误码及领域用 `@ErrorCode` 声明的业务错误码、HTTP 状态码与说明。

下面是取自 `examples/quickstart` 的真实 Manifest 裁剪片段，展示单个命令与业务错误码（默认取值如 `OWNER` 归属会被省略）：

```json
{
  "format": 1,
  "service": { "name": "bank-service" },
  "contexts": [
    {
      "name": "bank",
      "aggregates": [
        {
          "name": "account",
          "commands": [
            {
              "name": "Withdraw",
              "schema": "#/$defs/bank.account.Withdraw",
              "creation": "none",
              "produces": ["Withdrawn"],
              "routes": [{ "method": "POST", "path": "/bank/account/{id}/withdraw" }]
            }
          ]
        }
      ],
      "errors": [
        {
          "code": "bank.account.insufficient-balance",
          "status": 409,
          "description": "The balance does not cover the withdrawal."
        }
      ]
    }
  ]
}
```

## 怎样构建 {#how-it-is-built}

```mermaid
flowchart LR
    CODE[Kotlin 领域模型<br/>聚合与处理器] --> KSP[KSP 编译器<br/>+ Jackson Schema 生成]
    KSP --> MAN[(服务 Manifest<br/>唯一 JSON 契约)]
    MAN --> HTTP[HTTP 路由与准入]
    MAN --> OAPI[OpenAPI / springdoc]
    MAN --> TS[类型化 TS 客户端<br/>wow-generator]
    MAN --> VIEW[视图引擎<br/>默认视图与能力描述]
    MAN --> PEER[跨服务契约 Jar<br/>供对端服务校验]
    MAN --> AI[AI 工具与 Agent Skills]
```

每个 Gradle 领域模块在构建期产出各自的 **Manifest 片段**。Gradle 插件会直接询问 Jackson 如何序列化已编译的类，从而让 `@JsonProperty`、命名策略与 Kotlin 默认值在线上格式中 100% 真实还原，运行时零反射，最后合并为服务级 Manifest。若出现重复的上下文、聚合、命令、事件或订阅名，服务在启动阶段即拒绝运行。

运行中的服务通过内部端口的 `GET /wow/manifest` 提供契约（公开端口默认关闭，按需开启后对已认证调用方开放）。

## 从它推出什么 {#what-is-derived-from-it}

| 消费方 | 自动获得的能力 |
| --- | --- |
| **HTTP 运行时与准入** | 命令、查询与状态路由；命令解码；等待计划校验；错误码到 HTTP 状态码映射 |
| **OpenAPI** | 完整 OpenAPI 文档，Spring Boot 宿主下自动合并进 springdoc |
| **TypeScript 客户端** | `wow-generator` 生成强类型命令、查询字段、事件与按聚合归类的错误码 |
| **视图引擎** | 默认记录表格、可筛选字段与允许的业务操作 |
| **AI 工具与 Skills** | 准确的 Schema 发现能力，杜绝模型编造字段名或命令参数 |

数据集是在运行期的分析目录中定义的，因此不在构建期 Manifest 内；视图引擎与 AI 工具会无缝整合两者（见[从模型到视图、分析与 AI](./views-datasets-ai)）。

## 服务之间的契约 {#contracts-between-services}

当服务 B 要向服务 A 发命令或订阅 A 发布的事件流时，它只需要 A 的公开契约，而不必依赖 A 的领域实现。

构建期 Wow 会提取对端所需的子集（`META-INF/wow/contract.json`），作为 API 模块的 `contract` 特性随类型 Jar 一同发布。下游服务只要依赖上游 API 模块，契约就会自动进入类路径，在构建期与启动期自动校验发出的命令、跨上下文等待链以及订阅的事件流，无需任何手工配置。关于 Gradle/Maven 依赖写法与跨次版本前向兼容细则，见[Manifest 与兼容](../guide/manifest)。

## 兼容 {#compatibility}

由于前端客户端、对端服务与历史日志都依赖契约，**Wow 在构建期自动对照仓库中的基线文件（`manifest/baseline.json`）执行兼容性检查**，按主版本线把所有变更分为三类：

| 变更级别 | 典型例子 | 构建结果 |
| --- | --- | --- |
| **增量变更（Additive）** | 新增命令、新增可选字段、停用事件但保留其退役名 | 更新基线后放行 |
| **破坏性变更（Breaking）** | 删除命令、新增必填字段、删除或修改已暴露事件/状态的字段类型 | 当前主版本线**构建失败**；仅在升级下一个主版本时允许 |
| **不可读变更（Unreadable）** | 未经退役直接删除事件、移除 `@Alias`、降低修订号、不再读取已存储的字段、重命名聚合或上下文存储键 | **始终失败**——任何版本号都无法让已存历史重新可读（除非服务显式以 `-Pwow.manifest.discardHistory` 声明放弃该段历史，但仍绝不允许静默丢弃当前事件修订号或定时命令需读取的字段） |

事件修订号保障服务内部的历史日志永远可读，而 Manifest 兼容性门禁则守住所有外部消费者（查询、状态追溯、发布流与客户端），防止破坏性改动悄然上线。完整逐字段兼容与序列化细则见[兼容性规则](../reference/compatibility-rules)与[Schema 与序列化](../reference/schema-and-serialization)。

## 延伸阅读 {#go-deeper}

- 管理基线、自定义序列化器与对端契约：[Manifest 与兼容](../guide/manifest)
- 从 Manifest 生成类型化 TypeScript 客户端：[生成客户端](../typescript/generate)
- 查看 Manifest 完整字段规范：[Manifest 格式](../reference/manifest)
