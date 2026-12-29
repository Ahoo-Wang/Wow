---
title: TypeScript
description: Wow 的六个 TypeScript 包：消除哪些样板代码与前后端漂移、每个包的职责，以及版本与 peer 依赖要求。
---

# TypeScript

在传统微服务架构中，后端领域模型每改一个字段，前端往往要手改 DTO、URL 拼接、异步轮询、筛选表单乃至脆弱的 AI 适配脚本。在 Wow 中，**一份服务 Manifest 驱动整个前端与 AI 技术栈**：路由、等待链、精确数字序列化、错误码、查询字段、可配置视图与 AI 工具 Schema 始终与 Kotlin 领域模型保持一致。

| 传统前端接入的痛点 | Wow TypeScript 如何消除 |
| --- | --- |
| **手写 DTO 与接口漂移** | `wow-generator` 直接从 `manifest/baseline.json` 生成强类型客户端；`generate --check` 在 CI 中拦截任何前后端偏差 |
| **异步流程轮询与重复提交** | `WaitPlan` 一次调用（或 SSE 进度流）即可跨命令、快照与多上下文 Saga 等待结果，内置 UUIDv7 `Wow-Request-Id` 幂等保障 |
| **JS 中 `BigDecimal` / `Long` 静默丢失精度** | `int64`、`bigint` 与 `decimal` 生成精确数字 `string`，传输时自动无引号序列化，杜绝 IEEE-754 精度误差 |
| **每个业务对象重复写列表、筛选、图表与看板页** | `@ahoo-wang/wow-view-engine` 将任意查询路由或数据集变成可配置的工作台、嵌入组件或仪表盘，最快 5 行接入（`<QuickTable />`、`<QuickAnalysis />`） |
| **抓取 DOM 失真或无防护的 AI 助手** | `@ahoo-wang/wow-ai-tools` 提供 16 个基于 Manifest 与视图运行时的通用工具，自带默认关闭白名单、两阶段审批与幂等写入恢复 |

```mermaid
flowchart LR
    Model["Kotlin 领域模型<br>聚合 · @Sensitive · 访问策略"] --> Manifest["Manifest<br>baseline.json"]
    Manifest --> Gen["wow-generator<br>强类型客户端与契约"]
    Gen --> Client["wow-client 与 wow-react<br>WaitPlan · 查询 DSL · Hooks"]
    Client --> View["wow-view-engine 与 wow-view-store<br>快速嵌入 · 工作台 · 仪表盘"]
    View --> AI["wow-ai-tools<br>应用内助手与 MCP 工具"]
    Manifest -.-> AI
```

## 六个核心包 {#the-packages}

全部六个包位于 [`typescript/`](https://github.com/Ahoo-Wang/Wow/tree/main/typescript)，均基于 [Fetcher](https://fetcher.ahoo.me/)——只需配置一次基础 URL 与鉴权拦截器，所有客户端自动复用：

| 包 | 职责 | 依赖 |
| --- | --- | --- |
| `@ahoo-wang/wow-client` | 带跨上下文 `WaitPlan` 的命令发送、状态读取、强类型快照/事件/数据集查询（`/dsl`）、服务路由（`/routes`）、Manifest 与 RFC 9457 错误处理 | `@ahoo-wang/fetcher`、`@ahoo-wang/fetcher-eventstream` |
| `@ahoo-wang/wow-generator` | 从服务 Manifest（或任意 OpenAPI 3 文档）生成类型化客户端与错误/等待契约。提供 `wow-generator` CLI | `wow-client` |
| `@ahoo-wang/wow-react` | 管理查询状态、分页、游标与流式结果的 React 19 Hooks | `wow-client`、React 19 |
| `@ahoo-wang/wow-view-engine` | 基于 Wow 路由与数据集的可配置视图引擎：5 行嵌入 `<QuickTable />` / `<QuickAnalysis />`、完整工作台、看板与仪表盘 | `wow-client`、React 19 |
| `@ahoo-wang/wow-view-store` | 将保存的视图、用户偏好与租户级数据集措辞持久化到 Wow 视图存储服务（`platform/view-store`） | `@ahoo-wang/fetcher`、`wow-view-engine`、`wow-client` |
| `@ahoo-wang/wow-ai-tools` | 协议中立的 AI 工具包（`/client`、`/registry`、`/view`），支撑无头 MCP 服务与应用内助手，内置两阶段审批与幂等恢复 | `wow-client`（可选：`wow-view-engine`、React 19） |

仅需发命令和查数据的前端只需 `wow-client` 与 `wow-generator`。使用 React 时加入 `wow-react`；需要自助式列表/分析/仪表盘时加入 `wow-view-engine`（与 `wow-view-store`）；接入 AI 助手或 MCP 服务时加入 `wow-ai-tools`。

## 版本与 peer 依赖 {#versions-and-peers}

所有 TypeScript 包随 Wow 同步发布，使用同一 tag 与版本号：`@ahoo-wang/wow-client` 10.0.0 对应 Wow 10.0.0。应用内全部 Wow 包应保持同一版本并与后端服务一致，建议使用 `~` 范围或精确版本锁定次版本（次版本可能变更的内容见[兼容性与版本](./compatibility#versions)）。

| 要求 | 范围 |
| --- | --- |
| Node.js（生成器、MCP 服务与 SSR） | `>=22.12.0` |
| 模块格式 | 仅 ES 模块（`"type": "module"`）；Node.js `>=22.12.0` 上的 CommonJS 可通过 `require(esm)` 加载 |
| TypeScript | 6 或更高；CI 同时在 6.0 与最新 7.x 上验证 |
| `@ahoo-wang/fetcher`、`fetcher-eventstream`（OpenAPI 客户端另需 `fetcher-decorator`） | `^5.1.5 \|\| ^6.0.0 \|\| ^8.0.0-rc.1` |
| React 与 React DOM（`wow-react`、视图引擎界面与 `wow-ai-tools/registry`） | `^19.0.0` |
| `@ahoo-wang/wow-client`（其余 Wow 包） | 同一次版本，`~x.y.z` |

所有 peer 依赖均由应用自行安装与掌控版本。

## 安装 {#install}

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
pnpm add -D @ahoo-wang/wow-generator typescript
```

## 按任务继续 {#continue-by-task}

| 任务 | 阅读 |
| --- | --- |
| 从服务 Manifest 生成类型化客户端 | [生成客户端](./generate) |
| 发送命令并跨快照与 Saga 等待结果 | [发送命令](./commands) |
| 读取聚合状态，查询快照、事件与数据集 | [读取与查询](./queries) |
| 在 React 组件中运行 Wow 查询 | [React Hooks](./react) |
| 5 行嵌入表格/图表，或搭建可配置工作台 | [视图引擎](./view-engine/) |
| 为应用或 MCP 服务接入安全 AI 工具 | [AI 工具](./ai-tools) |
| 查阅各包的完整 API | [TypeScript 参考](../reference/typescript/) |

客户端发送与解析的路由、请求头和错误体见 [HTTP API](../reference/http)，查询语法见[查询语言](../reference/query-language)。
