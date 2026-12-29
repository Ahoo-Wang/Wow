---
title: Wow 系统中的数据
description: 一份事件日志如何用同一种查询语言与统一的权限脱敏边界，同时驱动实时快照、审计事件流、受治理的 ClickHouse 数据集、自助工作台与安全 AI 助手。
---

# Wow 系统中的数据

传统架构通常把业务列表、审计历史、BI 数仓与 AI 问答拆成四套互不相通的系统——各自维护一套查询语法、ETL 同步脚本和手工拷贝的权限表。在 Wow 中，**所有可查询的数据模型都源自同一份事件日志，使用同一种[查询语言](../reference/query-language)，并天然继承同一套租户隔离、访问策略与 `@Sensitive` 脱敏规则**。

| 传统数据栈的痛点 | Wow 如何消除 |
| --- | --- |
| **业务接口、SQL 报表与 ETL 各自为政** | 快照、事件流与 ClickHouse 数据集共用同一套强类型查询语法，并通过 `GET …/query` 自描述字段与能力边界 |
| **BI 权限失步与敏感字段泄露** | `@Sensitive` 脱敏标记与聚合 `AccessPolicy` 随 `wow_catalog` 血缘自动流入 ClickHouse 宽表；无权查看的左关联列自动置空而不扭曲主表汇总 |
| **每个业务分析需求都要重画看板页面** | 任意查询路由或已发布数据集都可以直接接入[工作台](./workbench)、[Wow Insights](./insights) 或 5 行嵌入的 `<QuickTable />` / `<QuickAnalysis />` |
| **直接 text-to-SQL 的 AI 机器人风险高** | 无论是 `wow-data-query` Agent Skill 还是 `@ahoo-wang/wow-ai-tools`，都只基于描述符查询，严格服从服务端的作用域与脱敏边界 |

```mermaid
flowchart LR
    Log[("事件日志<br>唯一事实源")] --> Snap["快照<br>当前状态"]
    Log --> Events["事件流<br>完整审计历史"]
    Log -->|ClickHouse Sink + wow_catalog| CH[("ClickHouse<br>受治理数据集")]
    Snap & Events & CH --> QL["统一查询语言<br>租户 · 访问策略 · @Sensitive"]
    QL --> UI["工作台 · Wow Insights<br>QuickTable / QuickAnalysis"]
    QL --> AI["AI 助手与 Agent<br>wow-ai-tools · wow-data-query"]
```

## 三种模型，同一种查询语言 {#three-models-one-query-language}

| 模型 | 一条记录对应 | 路由 | 适用场景 |
| --- | --- | --- | --- |
| 快照 | 聚合的最新状态及其系统字段 | `POST /<context>/<aggregate>/snapshot/query` | 当前状态：未完成订单、按价格排序的商品 |
| 事件流 | 聚合的一次提交及其包含的事件 | `POST /<context>/<aggregate>/events/query` | 历史事实与审计：上周取消的订单、商品调价记录 |
| 数据集 | 数仓分析表或宽表的一行 | `POST /wow/dataset/<context>/<name>/query` | 跨聚合、跨服务分析：按地区与月份统计销售额 |

快照和事件流由拥有该聚合的服务直接提供，在提交后片刻可见（见[写后即可查](../concepts/read-models#reading-your-own-writes)；当事件流由只读副本或经 `query.events.store` 指定的 Elasticsearch 存储回答时同样会滞后）。数据集从 ClickHouse 数仓（或本地 PostgreSQL 数据集）读取，由服务本地声明（[从服务发布数据集](../guide/datasets)），或在[分析目录](./datasets)中跨服务定义与治理。

## 模型接受什么 {#what-a-model-admits}

每个模型都自我描述。向其查询路由发送 `GET`，即可获取能力描述符：全部字段及其类型、允许的过滤操作符、是否支持排序/分组/聚合、可展开的集合以及预算上限。描述符以自身摘要作为 `ETag`，客户端可缓存并用 `If-None-Match` 校验。超出模型允许范围的查询在执行前即被拒绝，并在每个违规项中指明触发的规则（[错误](../reference/query-language#errors)）。

## 调用方看到什么 {#what-a-caller-sees}

查询请求从不声明“我是谁”，而是由服务端根据调用方凭据自动施加作用域。每个调用方只能读取自己租户、以及聚合声明的所有者与空间内的记录；获准跨作用域的调用方通过 `Wow-Scope` 指定目标。数据集的行沿用其主体的租户、所有者与空间，且受访问策略约束的聚合来源会自动执行其 `AccessPolicy`。声明为敏感的字段在公开端口的每次回答中都会脱敏：默认 `DISPLAY` 与 `CONFIDENTIAL` 字段均不可比较或排序（开启 `wow.query.sensitivity.display-comparable: true` 可允许 `DISPLAY` 比较与排序，`CONFIDENTIAL` 永远禁止比较）（[身份](../concepts/identity)）。

## 下一步 {#where-to-go-next}

| 面向角色 | 任务 | 阅读 |
| --- | --- | --- |
| 业务与运营人员 | 零代码探索数据、绘制图表并保存共享仪表盘 | [工作台](./workbench)与 [Wow Insights](./insights) |
| 数据分析师 | 用 JSON 查询语言完成过滤、分组、窗口与指标计算 | [分析查询](./querying) |
| 平台数据治理者 | 在 ClickHouse 上定义、审核并发布跨服务受治理宽表 | [数据集与分析目录](./datasets) |
| 平台与应用架构师 | 部署自助式 BI 门户，并通过联邦数据集 BFF 统一多服务目录 | [Wow Insights 与联邦数据集](./insights) |
| AI 与应用工程师 | 用终端/IDE Agent 问答，或在应用中嵌入 AI 助手与 MCP 服务 | [AI Agent 与助手](./agents)与 [AI 工具](../typescript/ai-tools) |
| 前后端研发工程师 | 从 TypeScript 或 Kotlin 发起查询，或查阅完整语法与错误码 | [读取与查询](../typescript/queries)、[查询快照](../guide/queries)、[查询事件流](../guide/event-queries)、[查询语言](../reference/query-language) |
