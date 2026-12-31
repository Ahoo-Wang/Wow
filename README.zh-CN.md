<p align="center">
  <img width="116" src="documentation/docs/public/images/logo.svg" alt="Wow"/>
</p>

<h1 align="center">Wow</h1>

<p align="center"><strong>领域模型即服务（Domain Model as a Service）</strong></p>

<p align="center">用 Kotlin 只写你的业务（领域规则、访问权限与想看的数据），直接获得能上线并安全演进多年的事件溯源系统：HTTP API、PostgreSQL / MongoDB 持久化、强类型 TypeScript 客户端、可配置数据工作台与安全 AI 工具——全栈零漂移。</p>

<p align="center">
  <a href="https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE"><img src="https://img.shields.io/badge/license-Apache%202-4EB1BA.svg" alt="License"/></a>
  <a href="https://github.com/Ahoo-Wang/Wow/releases"><img src="https://img.shields.io/github/release/Ahoo-Wang/Wow.svg" alt="GitHub release"/></a>
  <a href="https://central.sonatype.com/artifact/me.ahoo.wow/wow-bom"><img src="https://img.shields.io/maven-central/v/me.ahoo.wow/wow-bom" alt="Maven Central"/></a>
  <a href="https://codecov.io/gh/Ahoo-Wang/Wow"><img src="https://codecov.io/gh/Ahoo-Wang/Wow/branch/main/graph/badge.svg?token=uloJrLoQir" alt="Codecov"/></a>
  <a href="https://github.com/Ahoo-Wang/Wow/actions/workflows/ci.yml"><img src="https://github.com/Ahoo-Wang/Wow/actions/workflows/ci.yml/badge.svg" alt="CI"/></a>
  <a href="https://kotlin.link/"><img src="https://kotlin.link/awesome-kotlin.svg" alt="Awesome Kotlin"/></a>
  <a href="https://www.kaicode.org/2026.html"><img src="https://img.shields.io/badge/KaiCode'26-Excellent%20Award-1f6feb.svg" alt="KaiCode'26 Excellent Award"/></a>
</p>

<p align="center">
  <a href="https://wow.ahoo.me/zh/">中文文档</a> &middot;
  <a href="https://wow.ahoo.me/">English Docs</a> &middot;
  <a href="README.md">English README</a> &middot;
  <a href="https://wow.ahoo.me/storybook/">在线视图引擎（Storybook）</a> &middot;
  <a href="https://wow.ahoo.me/zh/start/quickstart">快速开始</a>
</p>

> **Wow 10.0 正在 `main` 分支预发布。** 稳定的 9.x 版本线位于 [`v9`](https://github.com/Ahoo-Wang/Wow/tree/v9) 分支（[从 9.x 迁移](https://wow.ahoo.me/zh/migrate/)）。

---

## 为什么团队选择 Wow

构建一套可上线的业务系统，通常要维护六套反复漂移的层次。Wow 从同一份编译期领域模型直接衍生它们：

| 传统技术栈的痛点 | Wow 的解法 |
| --- | --- |
| **大量 Controller、DTO、映射器与 OpenAPI 样板代码** | KSP 在编译期将聚合编译为统一的 **Manifest**，自动驱动 HTTP 路由、Jakarta 参数校验、RFC 9457 错误响应、OpenAPI 3.1 以及 Helm / Dockerfile 产物。 |
| **双写丢失与事务外箱（Outbox）运维负担** | **日志即总线。** 追加到 PostgreSQL 或 MongoDB 事件日志是唯一的写入；快照、Saga、投影、Kafka 流与 ClickHouse 均按各自检查点消费日志，零双写风险。 |
| **CQRS 最终一致性带来的“写后读不到”体验难题** | 调用方直接声明**多跳因果等待 `Wow-Wait` / `WaitPlan`**（支持跨 Saga、跨上下文的 SSE 进度流），告别前端盲目轮询。 |
| **前后端接口契约持续漂移** | `wow-generator` 直接从 Manifest 生成强类型 TypeScript 命令、状态与查询客户端；CI 中的 `checkWowManifest` 自动拦截破坏性契约变更。 |
| **独立 BI 系统割裂，数据权限与脱敏难以对齐** | 租户、归属、访问策略与敏感字段脱敏（`DISPLAY` / `CONFIDENTIAL`）只需声明一次，即在写入、快照/事件查询、ClickHouse 数据集与视图工作台中一致生效。 |
| **临时拼凑 AI 工具、写操作重试不安全** | `@ahoo-wang/wow-ai-tools` 提供受能力描述约束的查询工具、审批式命令执行与 `outcome_unknown` 幂等重试恢复；七个 Agent Skills 规范化 AI 开发与运维流程。 |

## 写一次业务模型，获得完整全栈能力

只需用纯 Kotlin 编写领域决策——无需手写控制器、仓储层或运行时反射：

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt#withdraw -->

```kotlin
fun onCommand(command: Withdraw): Withdrawn {
    if (command.amount > state.balance) {
        reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
    }
    return Withdrawn(command.amount)
}
```

无需启动服务器，直接在真实内核上毫秒级验证业务规则：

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

**无需再写胶水代码，你立即获得：**

1. **HTTP 命令路由、RFC 9457 业务拒绝响应与内置快照查询：**

```bash
curl -X POST localhost:8080/bank/account/alice/open-account \
  -H 'Content-Type: application/json' -d '{"owner":"Alice"}'
curl -X POST localhost:8080/bank/account/alice/deposit \
  -H 'Content-Type: application/json' -d '{"amount":100}'
curl -X POST localhost:8080/bank/account/alice/withdraw \
  -H 'Content-Type: application/json' -d '{"amount":150}'
# → 409 Conflict (application/problem+json): "code":"bank.account.insufficient-balance"

curl -X POST localhost:8080/bank/account/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"gte","field":"state.balance","value":100}}'
```

2. **自动生成的强类型 TypeScript 客户端与跨服务多跳等待（`WaitPlan`）：**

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

3. **编译期契约与交付产物：** 自动产出 `manifest.json`、OpenAPI 3.1、CI 兼容性基线门禁（`checkWowManifest`）、Helm values、Kustomize YAML 与多阶段非 root Dockerfile。
4. **交互式数据工作台与安全 AI 工具：** 开箱即用的 [`DataWorkbench`](https://wow.ahoo.me/storybook/) 让业务方自由配置表格、分析图表与仪表盘，配合协议无关的 [`@ahoo-wang/wow-ai-tools`](typescript/wow-ai-tools) 快速接入 MCP Server 或前端智能助手。

## 三大核心保证：写 · 传 · 用

Wow 的每一项机制都服务于[宪法](documentation/designs/constitution.md)中的三条核心价值：

- **写（至多一次的原子事实）：** 命令在无锁的单聚合车道内基于最新状态按序执行，原子追加至 PostgreSQL 或 MongoDB；携带同一请求 ID 重试多少次，状态都至多变更一次。KSP 在编译期生成绑定（协程优先、零运行时反射），租户、归属与访问权限在准入层统一守卫。
- **传（可靠、可重放的订阅流）：** 事件日志即总线，无需事务外箱或额外消息双写。每个订阅从各自检查点起按聚合先后至少一次收到所订事实，Saga 重投时派生命令的请求 ID 保持确定不变。单条“毒丸”失败仅**停放出错的那一个聚合**并记入失败台账（可在 ops 控制台查看与重试），绝不静默跳过事件，也不阻塞同分区其他聚合。
- **用（一份契约，全栈零漂移）：** 模型说过的不用再写。聚合最新状态天然可查询并受自适应查询舱壁保护；快照、投影、Elasticsearch 检索与 ClickHouse 数据集全部可从日志重建，且自动继承领域模型的租户隔离、访问血缘与字段脱敏规则，贯穿 TypeScript 客户端、视图引擎与 AI 工具。

## 架构总览

```mermaid
flowchart TB
    subgraph Compile["编译期契约"]
        MODEL[Kotlin 领域模型] --> KSP[wow-compiler / KSP] --> MAN[(Manifest)]
    end
    subgraph Write["写入与事件日志"]
        GW[准入 · 身份 · 授权] --> RT[分区路由] --> K[内核 · 无锁单聚合车道] --> LOG[(事件日志<br/>PostgreSQL / MongoDB)]
    end
    subgraph Deliver["订阅层（检查点 · 租约 · 失败停放）"]
        LOG --> SUB[订阅运行时]
        SUB --> SNAP[快照]
        SUB --> PROC[Saga · 投影 · 反应器]
        SUB --> SINK[Kafka · ClickHouse · ES]
    end
    subgraph Use["查询、视图与 AI"]
        SNAP & PROC & SINK --> Q[查询引擎与舱壁] --> HTTP[HTTP / SSE / Problem+JSON]
        HTTP --> TS[强类型 TS 客户端 · 视图引擎 · AI 工具]
    end
    KSP --> K
    PROC --> GW
    HTTP --> GW
    MAN --> HTTP & TS
```

每个服务可由单个或多个节点组成，通过同一 PostgreSQL 或 MongoDB 中的租约自动分担分区；限界上下文之间通过 Kafka 通信。完整设计见[架构总览](https://wow.ahoo.me/zh/concepts/)。

## 独立云主机实测性能

以下数据均由已提交的基准测试报告自动生成，测试环境为 GCP C3 独立虚拟机（Intel Xeon Platinum 8481C、本地 NVMe SSD、单可用区 VPC、`synchronous_commit=on`、`fsync=on`、JDK 25）：

| 测试场景 | 实测结果 | 说明 |
| --- | --- | --- |
| **单节点 PostgreSQL 17**（`22-vCPU`，`pool=32`，开启 Kafka） | **50,259/s** E1 持续写入（`p99 24.7 ms`）· **17,485/s** E3 Saga 链 | 直到 `c=4,096` 并发全程零错误（8-vCPU PG 下 E1 为 `47,871/s`） |
| **多节点水平扩展**（PG 17，`pool=32`，开启 Kafka） | **81,136/s** 三节点轮询负载均衡（`p99 63.2 ms`）· **225,250/s** E1 / **66,322/s** E3 八节点单库上限 | 八节点对单台 44 vCPU PG（压测端分区感知路由）触达 WAL 同步上限（约 199k 事件流/秒，应用 CPU 尚余 36% 空闲） |
| **在线故障切换与租约恢复**（三节点 PG & MongoDB） | `SIGTERM` 优雅下线 **0** 次 Saga 等待超时（`99.997–100%` 成功）· **1.2–1.4 s** 全部 64 个租约恢复 | 覆盖 32 轮稳态与切换实测及 20.1 秒 MongoDB 暂停恢复（`fdbd9dd709`） |
| **对比 Axon Framework 4**（同配 GCP C3，PG 17，关闭发布） | **2.11–2.53×** 写入吞吐 · **2.38–3.21×** Saga 链 · **≥ 6.17–6.50×** 单热点账户 | 交替 W-A-A-W 批次；**单命令堆内存分配减少 54%** |

<sub>完整方法、机器配置与原始报告见[性能评测](https://wow.ahoo.me/zh/guide/performance)。透明说明：吞吐与 Axon 对比数据采自构建 `826f205a09`，该版本使用了直连 Reactor Netty 入口（后续已移除并统一走标准 WebFlux；单节点配对验证未见收益，峰值与 Axon 对比未在 WebFlux 路径上重测）；切换与恢复数据采自 `fdbd9dd709`。</sub>

## 几分钟内跑起来

**方式 A — 零外部依赖，直接运行内置示例（需 JDK 21+）：**

```bash
git clone https://github.com/Ahoo-Wang/Wow.git && cd Wow

# 内存模式启动银行示例服务（http://localhost:8080）
./gradlew :quickstart:run

# 或在单个 JVM 内一键启动全部 5 个 eShop 微服务（catalog / basket / ordering / inventory / payment）
./gradlew :eshop-e2e:eshopLocal
```

**方式 B — 新建自己的服务：** 在 Gradle 中应用 `id("me.ahoo.wow.service")`，编写聚合，然后跟随[快速开始](https://wow.ahoo.me/zh/start/quickstart)或[跨上下文端到端教程](https://wow.ahoo.me/zh/start/tutorial)。

## 生态一览

### JVM 模块

| 类别 | 制品 | 用途 |
| --- | --- | --- |
| **核心与构建** | `wow-bom`、`wow-api`、`wow-kernel`、`wow-spring-boot`、`wow-test` | 版本清单、领域注解、KSP 生成内核模型、Spring Boot 宿主与内存测试 DSL |
| **存储与 Sink** | `wow-postgres`、`wow-mongo`、`wow-kafka`、`wow-clickhouse`、`wow-elasticsearch` | 事件日志、快照、租约、失败台账、跨上下文传输、数仓数据集与检索 |
| **边缘与扩展** | `wow-cosec`、`wow-cosid`、`wow-cocache`、`wow-observability`、`wow-spring-cloud` | 鉴权与身份解析、分布式 ID、跨上下文状态缓存、OpenTelemetry / Micrometer 观测 |

完整制品清单见[模块与制品](https://wow.ahoo.me/zh/reference/modules)。

### TypeScript 包

| 包名 | 用途 |
| --- | --- |
| `@ahoo-wang/wow-client` | 强类型命令发送（支持 `WaitPlan` / SSE）、状态读取、快照/事件/数据集查询与 Problem 解码 |
| `@ahoo-wang/wow-generator` | 直接从服务 Manifest（或 OpenAPI 3）生成强类型客户端与契约代码 |
| `@ahoo-wang/wow-react` | 面向 React 19 的查询、加载状态与订阅 Hooks |
| `@ahoo-wang/wow-view-engine` | 可配置数据工作台：表格、卡片、分析图表与持久化仪表盘（[在线 Storybook](https://wow.ahoo.me/storybook/)） |
| `@ahoo-wang/wow-view-store` | 将用户配置的视图与仪表盘持久化在 Wow 服务中 |
| [`@ahoo-wang/wow-ai-tools`](typescript/wow-ai-tools) | 协议无关的 AI 工具层，适配 MCP Server、CLI Agent 与前端助手，内置审批机制与幂等写入恢复 |

### 平台服务与示例

- [**Ops 运维服务与控制台**](platform/ops)：集中查看、诊断并重试所有服务的异常停放聚合。
- [**视图存储服务**](platform/view-store)：持久化并共享视图引擎的配置与仪表盘。
- [**分析目录**](platform/analytics/catalog)与 [**Wow Insights**](platform/analytics/insights)：受治理的跨服务 ClickHouse 数据集与分析工作台（孵化中）。
- [**eShop**](examples/eshop)：基于 PostgreSQL、Kafka 与 ClickHouse 的五个限界上下文服务，附完整 React Web 应用。
- [**Quickstart**](examples/quickstart)：快速开始指南对应的可运行银行示例服务。

### Agent Skills

仓库内置七个 [Agent Skills](skills)（`wow-develop`、`wow-operate`、`wow-client`、`wow-data-query`、`wow-view-definition`、`wow-view-host`、`wow-migrate`），为 AI 编程与运维 Agent 提供 Wow 10 架构护栏与标准工作流。可从 Ahoo Skills Hub 安装 `ahoo-wow-skills` 插件，或从对应发行 tag 复制 [`skills/`](skills)（详见 [Agent Skills 指南](https://wow.ahoo.me/zh/start/skills)）。

## 环境要求

| 组件 | 版本 |
| --- | --- |
| Java | 构建与运行需 JDK 21+（生产环境推荐 JDK 25） |
| Gradle | 9+ |
| Kotlin | 2.3+（构建版本 2.4.21） |
| KSP | 2.3.14 |
| Spring Boot | 4.2+（4.2.1） |

各数据库最低服务端版本与 10.x 次版本支持策略见[最低支持环境](https://wow.ahoo.me/zh/operate/upgrades#minimum-supported-environment)。

## 从 9.x 迁移

[从 9.x 迁移](https://wow.ahoo.me/zh/migrate/)涵盖源码改写（`wow-migrate` Skill）、数据导入（`migrate-data`）与安全切换。9.x 版本线继续在 [`v9`](https://github.com/Ahoo-Wang/Wow/tree/v9) 分支维护。

## 荣誉

<p align="center">
  <a href="https://www.kaicode.org/2026.html"><img width="260" src="documentation/docs/public/images/kaicode-2026-wow.svg" alt="KaiCode'26 Excellent Award"/></a><br/>
  <strong>KaiCode’26 Excellent Award</strong>
</p>

## 社区

- 请阅读[贡献指南](CONTRIBUTING.md)、[行为准则](CODE_OF_CONDUCT.md)与[安全策略](SECURITY.md)。
- 相关项目：[CosId](https://github.com/Ahoo-Wang/CosId)、[CoSec](https://github.com/Ahoo-Wang/CoSec)、[Simba](https://github.com/Ahoo-Wang/Simba)、[FluentAssert](https://github.com/Ahoo-Wang/FluentAssert)。

## 许可证

Wow 采用 [Apache 2.0 许可证](LICENSE)开源。
