---
title: 架构总览
description: Wow 如何通过五个平面，将一份领域模型转化为端到端的事件溯源系统，完整兑现“写、传、用”三大价值且零漂移。
---

# 架构总览

大多数服务端架构迫使团队把同一套业务规则重复写五遍：数据库表结构、REST 控制器、OpenAPI 文档、前端 TypeScript 客户端、BI 数仓同步脚本，以及 AI 工具定义。每一份副本都会逐渐漂移，把它们粘合起来的胶水代码往往比业务逻辑本身还要多。

Wow 扭转了这一局面。你只需要编写领域模型、谁能访问什么、以及你想看什么。其余一切——HTTP 路由、服务契约、类型化客户端、查询引擎、受治理的数据工作台、跨服务分析数据集与安全的 AI 工具——全部从这一份单一事实来源自动推导。如需了解业务对比与实测基准，请先看[为什么选择 Wow](../start/why-wow) 与[性能](../guide/performance)。

## 三大核心价值 {#three-constitutional-values}

Wow 的每一项机制，都直接服务于三大承诺之一：

1. **写（Write）**——将请求原子地转化为已提交的状态变更。带同一请求 ID 重试多少次，状态也至多变一次；乐观版本控制消除并发写覆盖。
2. **传（Deliver）**——每个订阅从自己的检查点出发，按聚合先后至少一次收到所订的每条已提交事实，且重投时派生命令的请求 ID 不变。单个处理函数持续失败时，只停放出错的那一个聚合，既不悄悄跳过，也不拖垮其他业务。
3. **用（Use）**——从同一份模型推出 HTTP 路由、OpenAPI、类型化 TypeScript 客户端、快照与事件查询、交互式视图工作台、受治理的 ClickHouse 数据集及安全 AI 工具：模型说过的不用再写，人只声明要看什么。

## 五个平面，一份事实真相 {#five-planes-one-source-of-truth}

命令从边缘进入，基于最新状态做出决定，向事件日志完成唯一一次追加。之后的一切能力——快照、业务流程、数据分析、前端工作台与 AI 助手——全部从日志和编译期生成的 Manifest 派生。

```mermaid
flowchart TB
    subgraph Contract[契约平面]
        MODEL[领域模型<br/>Kotlin 聚合与处理器]
        COMPILER[KSP 编译器]
        MANIFEST[(Manifest)]
    end
    subgraph Write[写平面]
        GATEWAY[准入<br/>身份 · 授权]
        ROUTER[分区路由器]
        KERNEL[内核<br/>决定 · 演化 · 追加]
    end
    LOG[(事件日志<br/>每个上下文一份 · 分区存储)]
    subgraph Flow[订阅平面]
        SUBS[订阅运行时<br/>租约 · 检查点 · 单聚合停放]
        SNAP[快照]
        PROCESSORS[投影 · Saga · 反应器]
        SINKS[Sink<br/>Kafka · ClickHouse · Elasticsearch]
    end
    subgraph Use[读与使用平面]
        QUERY[统一查询引擎<br/>快照 · 事件 · 数据集]
        EDGE[HTTP API 与 OpenAPI]
        CLIENTS[TypeScript 客户端 · 视图引擎 · AI 工具]
        CONSOLES[运维台 · 分析目录 · 数据洞察]
    end
    CHANNEL[内部端口<br/>命令转发 · 等待信号 · 内部调用]

    MODEL --> COMPILER --> MANIFEST
    COMPILER --> KERNEL
    EDGE --> GATEWAY --> ROUTER --> KERNEL --> LOG
    LOG --> SUBS --> SNAP & PROCESSORS & SINKS
    PROCESSORS --> GATEWAY
    SNAP & PROCESSORS & SINKS --> QUERY --> EDGE
    MANIFEST --> EDGE & CLIENTS & CONSOLES
    ROUTER <-.-> CHANNEL
    SUBS -.-> CHANNEL
```

| 平面 | 帮你省去什么 | 延伸阅读 |
| --- | --- | --- |
| **契约平面** | 手写控制器、OpenAPI 漂移、手写前端客户端与运行时反射 | [决定与演化](./programming-model)、[一份契约：Manifest](./contract) |
| **写平面** | 并发覆盖、重试导致的重复副作用、散落各处的鉴权校验 | [写：从准入到追加](./write-path)、[身份、租户与访问](./identity) |
| **事件日志** | 双写丢消息、事务外箱（Outbox）表与独立的内部事件总线 | [日志就是总线](./event-log) |
| **订阅平面** | 毒丸消息拖垮整条队列、静默丢弃死信、痛苦的读库迁移脚本 | [订阅、失败与重放](./subscriptions)、[等待结果](./waits) |
| **读与使用平面** | 重复的 CRUD 投影代码、另起炉灶的 BI 平台与不安全的 AI 胶水层 | [读模型](./read-models)、[从模型到视图、分析与 AI](./views-datasets-ai) |

## 部署形态 {#deployment-footprint}

一个系统的所有 Wow 服务运行在同一个集群内，每个节点监听两个端口：

- **公开端口**：提供由 Manifest 推导出的 HTTP API，通常位于网关或 CoSec 之后。
- **内部端口**：承载同服务节点间的命令转发、低延迟等待信号及跨服务同步调用。内部端口绝不暴露到集群之外，以网络策略作为信任边界（见[内部端口](./identity#the-internal-port)）。

每个服务只需要 **PostgreSQL** 或 **MongoDB** 保存事件日志。当事件或命令需要跨限界上下文流转时引入 **Kafka**（见[上下文之间](./cross-context)）；需要跨服务宽表分析时引入 **ClickHouse**；需要全文检索时引入 **Elasticsearch**。

## 推荐阅读路线 {#guided-reading-path}

按你最关心的问题选择阅读顺序：

- **如何编写业务规则**：[决定与演化](./programming-model) → [日志就是总线](./event-log)
- **写入如何兼顾高速与强一致**：[写：从准入到追加](./write-path) → [等待结果](./waits)
- **分布式流程如何应对失败与演进**：[订阅、失败与重放](./subscriptions) → [上下文之间](./cross-context)
- **一份模型如何驱动视图、分析与 AI**：[读模型](./read-models) → [一份契约：Manifest](./contract) → [从模型到视图、分析与 AI](./views-datasets-ai)
- **多租户与数据权限如何统一守住**：[身份、租户与访问](./identity)

本区用到的全部术语均在[术语表](../reference/glossary)中给出统一定义与中英文对照。
