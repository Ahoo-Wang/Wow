---
layout: home
kaicodeAward: true
title: 领域模型即服务
hero:
  name: "Wow"
  text: "领域模型即服务"
  tagline: "用 Kotlin 只写你的业务领域，直接获得能上线并安全演进多年的事件溯源系统：API、读模型、强类型 TypeScript 客户端、可配置数据工作台与安全 AI 工具。"
  image:
    src: /images/logo.svg
    alt: Wow
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/start/quickstart
    - theme: alt
      text: 为什么选择 Wow
      link: /zh/start/why-wow
    - theme: alt
      text: 性能评测
      link: /zh/guide/performance
    - theme: alt
      text: GitHub
      link: https://github.com/Ahoo-Wang/Wow
features:
- title: 只写领域模型
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12 3-1.912 5.813a2 2 0 0 1-1.275 1.275L3 12l5.813 1.912a2 2 0 0 1 1.275 1.275L12 21l1.912-5.813a2 2 0 0 1 1.275-1.275L21 12l-5.813-1.912a2 2 0 0 1-1.275-1.275L12 3Z"/></svg>'
  details: "命令做出决定，事件演化状态，KSP 在编译期完成绑定：协程优先、零控制器样板、零运行时反射。"
  link: /zh/concepts/programming-model
- title: 日志即总线
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M8 6h13"/><path d="M8 12h13"/><path d="M8 18h13"/><path d="M3 6h.01"/><path d="M3 12h.01"/><path d="M3 18h.01"/></svg>'
  details: "向 PostgreSQL 或 MongoDB 追加日志是唯一的写入。快照、Saga、投影、Kafka 事件流与 ClickHouse 均按检查点跟随，告别事务外箱与双写丢失。"
  link: /zh/concepts/event-log
- title: 一份 Manifest，全栈零漂移
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/></svg>'
  details: "编译期产出的 Manifest 统一驱动 HTTP 路由、RFC 9457 错误响应、OpenAPI 3.1、CI 兼容性门禁、Helm / Dockerfile 产物与强类型 TypeScript 客户端。"
  link: /zh/concepts/contract
- title: 多跳因果等待与视图引擎
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7"/><rect x="14" y="3" width="7" height="7"/><rect x="14" y="14" width="7" height="7"/><rect x="3" y="14" width="7" height="7"/></svg>'
  details: "用 WaitPlan SSE 流式跟踪跨服务 Saga 进度，告别轮询；直接基于实时查询提供可配置表格、分析图表与仪表盘。"
  link: /zh/concepts/views-datasets-ai
- title: 受治理数据集与安全 AI 工具
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>'
  details: "租户、归属、访问策略与字段脱敏声明一次，贯穿写入、查询、ClickHouse 数据集、AI 工具与七个 Agent Skills 一致执行。"
  link: /zh/typescript/ai-tools
- title: 单聚合停放与实测性能
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M13 2 3 14h9l-1 8 10-12h-9l1-8z"/></svg>'
  details: "毒丸故障仅停放出错的那一个聚合，记入失败台账并由 ops 控制台统一处置；GCP C3 实测单节点持续 50k+/s，八节点触达单 PG 225k/s 上限。"
  link: /zh/guide/performance
---

## 写一次业务模型，获得完整全栈能力 {#write-once-get-the-entire-stack}

只需用纯 Kotlin 编写领域决策——无需控制器、仓储层或 DTO 映射代码：

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt#withdraw -->

```kotlin
fun onCommand(command: Withdraw): Withdrawn {
    if (command.amount > state.balance) {
        reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
    }
    return Withdrawn(command.amount)
}
```

无需启动服务器或数据库，直接在真实内核上毫秒级验证业务规则：

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt#withdraw -->

```kotlin
@Test
fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
    given(AccountOpened("Alice"), Deposited(100))
    whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
    whenCommand(Withdraw(30)) {
        expectEvents(Withdrawn(30))
        expectState { balance.assert().isEqualTo(70) }
    }
}
```

无需再写一行基础设施胶水代码，你立即获得：

1. **HTTP 路由、RFC 9457 业务拒绝响应与内置快照查询：**

```bash
curl -X POST localhost:8080/bank/account/alice/withdraw \
  -H 'Content-Type: application/json' -d '{"amount":150}'
# → 409 Conflict (application/problem+json): "code":"bank.account.insufficient-balance"

curl -X POST localhost:8080/bank/account/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"gte","field":"state.balance","value":100}}'
```

2. **强类型 TypeScript 客户端与跨服务多跳因果等待（`WaitPlan`）：**

```ts
import { WaitPlan } from '@ahoo-wang/wow-client';
import { EshopBasketContract } from './generated/basket/index.js';
import { EshopOrderingContract } from './generated/ordering/index.js';

// `baskets` 为 wow-generator 生成的 BasketCommandClient
const placed = await baskets.checkoutBasketOwn(
  {},
  {
    wait: WaitPlan.of(
      EshopBasketContract.Wait.committed(),
      EshopBasketContract.Wait.handled('BasketCheckoutSaga.onBasketCheckedOut'),
      EshopOrderingContract.Wait.committed(),
    ),
    timeout: 10_000,
  },
);
```

- **契约与交付：** 编译期 `manifest.json`、OpenAPI 3.1、CI 兼容性基线门禁（`checkWowManifest`）、Helm values、Kustomize YAML 与多阶段 Dockerfile。
- **视图与 AI：** 直接驱动在线 [View Engine 数据工作台](/storybook/)（支持快照与 ClickHouse 数据集），并配套带审批机制的 [`@ahoo-wang/wow-ai-tools`](/zh/typescript/ai-tools) 适配 MCP Server 与前端智能助手。

## 按角色快速进入 {#start-where-your-job-is}

| 你想做什么 | 从这里开始 |
| --- | --- |
| 评估 Wow 是否适合你的系统 | [为什么选择 Wow](/zh/start/why-wow)，再看[性能评测](/zh/guide/performance) |
| 用 Kotlin 构建业务服务 | [快速开始](/zh/start/quickstart)，再读[开发指南](/zh/guide/) |
| 在 TypeScript 前端调用服务与搭建界面 | [TypeScript 概览](/zh/typescript/)，再看[视图引擎](/zh/typescript/view-engine/) |
| 查询业务数据与发布受治理数据集 | [Wow 系统中的数据](/zh/data/)、[Wow Insights](/zh/data/insights) 与[数据工作台](/zh/data/workbench) |
| 接入 AI 助手与编程 Agent | [AI 工具](/zh/typescript/ai-tools)、[用 Agent 查数据](/zh/data/agents) 与 [Agent Skills](/zh/start/skills) |
| 在生产环境部署与运维服务 | [运行 Wow](/zh/operate/)，再看[ops 服务与控制台](/zh/operate/ops-console) |
| 从 Wow 9.x 升级到 V10 | [从 9.x 迁移](/zh/migrate/) |

## 荣誉 {#recognition}

Wow 荣获 [KaiCode’26 Excellent Award](https://www.kaicode.org/2026.html)。官方结果页重点提及了项目的模块化 DDD/CQRS 设计、规范且由多位评审者参与的代码审查、基于 Testcontainers 的集成测试、强制执行的测试覆盖率阈值、Detekt 静态分析、双语文档，以及长期的 Maven Central 语义化版本发布记录。
