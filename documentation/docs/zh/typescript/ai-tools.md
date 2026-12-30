---
title: AI 工具
description: 通过 @ahoo-wang/wow-ai-tools，让应用内 AI 助手和 MCP 服务基于 Manifest 与视图引擎安全地查询、分析、预填表单与执行命令。
---

# AI 工具

`@ahoo-wang/wow-ai-tools` 将 Wow 服务的 Manifest、查询能力描述符与视图引擎运行时封装成一组精简、协议中立的工具，供应用内 AI 助手、对话侧栏与 MCP 服务调用。它不绑定任何大模型厂商的 SDK：每个 `WowTool` 只暴露名称、JSON Schema 参数、安全级别与 `execute(args, ctx)`，几行适配器代码即可接入 MCP、OpenAI、Anthropic 或 Vercel AI SDK。

> [!NOTE] 10.0 中处于实验阶段
> `@ahoo-wang/wow-ai-tools` 的全部四个入口在 10.0 中标记为 `@experimental`（见[兼容性与版本](./compatibility#experimental-declarations)）。

## 为什么临时拼装的 AI 封装会在生产环境失效 {#why-ad-hoc-ai-wrappers-break}

把大模型直接接到传统业务系统，通常会踩中五个反复出现的坑：

| 传统 AI 接入的常见问题 | `@ahoo-wang/wow-ai-tools` 如何从机制上消除 |
| --- | --- |
| **捏造字段与抓取 DOM 失真** — 表格是虚拟滚动、图表画在画布上，从页面抓取会漏掉跨页勾选、真实总数和锁定条件 | 工具从不读取 DOM，而是直接读取权威来源：服务的 Manifest、实时查询能力描述符（`GET …/query`）以及经 `ViewSurfaceHost` 暴露的视图引擎运行时 |
| **大整数 ID 与金额精度丢失** — `JSON.parse` 会在模型或服务端看到之前把 64 位整数（`> 2^53 - 1`）和 `BigDecimal` 舍入 | `int64`、`bigint`、`decimal` 按 Manifest Schema 以精确数字文本往返；响应中超出双精度范围的数值统一以文本返回（`wideNumbersAsText`） |
| **无防护写入与确认后状态漂移** — 模型误触危险接口，或在用户确认后目标状态已被他人修改 | 所有写入工具默认**关闭（fail-closed）**，必须显式加入白名单；两阶段审批（`runWowToolWithApproval`）先预检、再将目标与参数冻结进 `ConfirmationSnapshotStore`，执行前核对不一致即作废 |
| **超时重试导致重复下单或扣款** — 网络超时后模型重试，服务端把重试当成新请求执行两次 | `wow_command_execute` 与 `wow_service_route` 对未收到答复的写入返回 `outcome_unknown` 并在内存中记住 `Wow-Request-Id`，同会话原样重调自动复用原 ID 去重 |
| **提示词注入与越权泄露** — 备注或工单正文藏有恶意指令，诱导模型切租户、插外链或套取脱敏字段 | 协议工具的入参不接收任何租户、作用域或认证请求头；仪表盘链接默认只允许同源应用路径（外链须显式配置 `allowedContentOrigins`）；敏感字段由 `isWithheldField` 隐去，并由服务端强制执行权限边界 |

```mermaid
flowchart TB
    Manifest["Manifest 与<br>查询能力描述符"] --> ClientTools["/client<br>协议工具"]
    Engine["ViewEngine 与<br>宿主表单"] --> Registry["/registry<br>ViewToolRegistry"] --> ViewTools["/view<br>视图引擎工具"]
    ClientTools --> Compose["composeWowTools()"]
    ViewTools --> Compose
    Compose --> Approval["runWowToolWithApproval()<br>预检 → 冻结 → 确认"]
    Approval --> Server["Wow 服务<br>鉴权、租户与访问策略"]
```

## 四个入口 {#package-entries}

`@ahoo-wang/wow-ai-tools` 拆分为四个入口：无头后端不引入 React 与 DOM，浏览器应用则可在用户打开助手抽屉时再按需加载工具构建器。

| 入口 | 职责 | 依赖 |
| --- | --- | --- |
| `@ahoo-wang/wow-ai-tools` | 零依赖工具契约（`WowTool`、`ToolCallContext`、`WowCatalogProvider`）、审批执行器（`runWowToolWithApproval`）、`ConfirmationSnapshotStore`、24 KB 字节预算、稳定指纹与敏感值脱敏 | 无 |
| `@ahoo-wang/wow-ai-tools/client` | 无头协议工具（`createWowClientTools`、`createWowCatalogProvider`），覆盖 Manifest、能力描述符、快照/事件/数据集查询、聚合、白名单命令与自定义服务路由 | `@ahoo-wang/wow-client` |
| `@ahoo-wang/wow-ai-tools/registry` | 轻量的 `createViewToolRegistry`、`ToolRegistryProvider`、`ToolSurfaceScope` 及 React Hooks，用于无感连接工作台、详情抽屉与宿主表单 | `react`、`@ahoo-wang/wow-view-engine` |
| `@ahoo-wang/wow-ai-tools/view` | 视图引擎工具（`createViewEngineTools`）与统一组合工厂（`composeWowTools`），适合在助手面板打开时动态 `import()` | `@ahoo-wang/wow-view-engine`、`@ahoo-wang/wow-client` |

## 安装 {#install}

无头 Node.js 服务、CLI Agent 或 MCP 服务（仅需协议工具）：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-ai-tools
```

带视图引擎的浏览器应用（嵌入应用内 AI 助手）：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-view-engine @ahoo-wang/wow-ai-tools react
```

## 工具清单 {#the-tool-catalog}

与其为每条命令、每个数据集生成上百个工具（不仅容易撑爆模型的工具上限，也会让启动时一次性注册工具的宿主无法适应变化），Wow 只暴露固定的一组 **16 个通用工具**。模型先调用 `catalog_discover` 发现可用的模型、命令与视图，再展开实时 Schema，随后在宿主策略允许的范围内查询、探索或执行操作。

### 协议工具（`/client`） {#protocol-tools}

| 工具 | 安全级别 | 能力说明 |
| --- | --- | --- |
| `catalog_discover` | 只读 | 列出上下文、聚合、数据集、命令与服务路由，或展开单个目标的实时描述符与 Schema（通过 `includeCatalogTool: true` 启用；与 `/view` 组合时自动合并去重） |
| `wow_query` | 只读 | 查询快照、事件流、数据集或聚合状态/轨迹，受 `queryLimits` 约束（默认 `defaultSize: 20`、`maxSize: 100`、`maxTraceCommits: 50`） |
| `wow_aggregate` | 只读 | 运行 Wow 聚合分析（分组、指标、时间直方图、派生指标）并附带图表建议；与视图引擎组合时支持 `resolveLabels` 一步将分组 ID 解析为可读标签 |
| `wow_command_execute` | 写入（默认关） | 执行白名单内的命令（需配置 `commandPolicy.enabled: true` 与 `allowedCommands`）；若宿主配置了 `preferFormOpener`，默认优先打开并预填业务表单 |
| `wow_service_route` | 只读 / 写入（默认关） | 调用白名单内的自定义服务路由（需配置 `routePolicy.enabled: true` 与 `allowedRoutes`；非 `GET` 路由还需开启 `allowWriteMethods: true`） |

### 视图引擎工具（`/view`） {#view-engine-tools}

| 工具 | 安全级别 | 能力说明 |
| --- | --- | --- |
| `catalog_discover` | 只读 | 发现已挂载的视图、视图定义、宿主数据集，以及通过 `WowCatalogProvider` 接入的后端服务 |
| `view_inspect` | 只读 | 直接从视图运行时读取当前记录视图、分析视图或仪表盘状态，无需读取 DOM |
| `view_query` | 只读 | 读取已挂载视图的数据行、汇总或聚合结果 |
| `field_lookup_values` | 只读 | 查询字段可用的枚举选项、远程引用标签或候选值（记录中实际出现的值） |
| `view_explore` | 草稿 / 界面 | 在当前工作台上调整筛选、排序、列、下钻或临时分析，不改动已保存的视图 |
| `view_export` | 需确认 | 经用户确认后，调用宿主 `onExportCsv` 回调导出当前视图的数据行（配置了 `onExportCsv` 时注册） |
| `dashboard_control` | 只读 / 草稿 | 读取仪表盘筛选与面板；开启 `allowDashboardDraftEdit` 后可编辑仪表盘草稿（保存仍需走 `view_manage`） |
| `view_manage` | 写入（默认关） | 保存、重命名、分享、删除视图或处理保存冲突（需开启 `viewManagePolicy.enabled: true`；共享与系统视图另有独立开关） |
| `form_inspect` | 只读 | 读取当前打开的宿主表单字段、约束、修改标记与校验状态 |
| `form_prefill` | 草稿 / 界面 | 向已注册的 `FormToolHandle` 预填字段：绝不覆盖用户改过的字段，也绝不自动提交 |
| `form_submit` | 写入（默认关） | 经预检与用户确认后提交已注册的表单（需开启 `submitPolicy.enabled: true`） |
| `view_run_action` | 写入（默认关） | 在选中记录上执行白名单内声明的记录操作（需开启 `actionPolicy.enabled: true`）并走确认流程 |

### 预设档位（Profiles） {#profiles}

启动时通过 `profile` 选择要暴露的工具集合（`/view` 默认为 `'operator'`，`/client` 默认为 `'full'`）：

| 档位 | 包含的工具 |
| --- | --- |
| `'readonly'` | 仅只读发现、查看与查询（`catalog_discover`、`field_lookup_values`、`view_inspect`、`view_query`、只读 `dashboard_control`；`/client` 仅含只读工具） |
| `'analyst'` | `'readonly'` + `view_explore` + 可编辑草稿的 `dashboard_control` + `view_export`（配置了 `onExportCsv` 时）+ `view_manage`（开启 `viewManagePolicy.enabled: true` 时）；`/client` 仅含只读工具 |
| `'operator'` | `'readonly'` + `view_explore` + `view_export`（配置了 `onExportCsv` 时）+ `form_inspect` + `form_prefill` + 各自策略显式设置 `enabled: true` 的写入工具（含 `/client` 的 `wow_command_execute` 与 `wow_service_route`） |
| `'full'` | `'operator'` + 可编辑草稿的 `dashboard_control`；所有写入工具仍必须各自显式设置 `enabled: true` |

## 宿主必须做到什么 {#what-the-host-must-do}

工具本身保持默认关闭并在发请求前校验参数，另有五项职责必须由宿主应用落实：

1. **选择 `ToolProfile` 并显式开放写入工具。** 显式传入 `profile`（`/view` 默认为 `'operator'`，独立 `/client` 默认为 `'full'`）。无论选哪种档位，所有写入工具都默认关闭，必须由宿主显式开启：白名单策略需设置 `enabled: true` 并列出允许目标（`commandPolicy.allowedCommands`、`routePolicy.allowedRoutes`、`actionPolicy.allowedActions`，以及 `submitPolicy.allowedCommands` 与/或 `submitPolicy.allowedFormIds`）；`view_manage` 通过开关控制（设置 `viewManagePolicy.enabled: true`，开启后 `allowSavePersonal` 默认为 `true`）；`view_export` 是需确认工具，在除 `'readonly'` 外的档位传入 `onExportCsv` 即启用。高影响操作（命令/表单的 `allowDestructive`、路由的 `allowWriteMethods`、动作的 `allowDanger`，以及视图的 `allowSaveShared`、`allowPublishSystem`、`allowDelete`）各自另有独立开关。
2. **不使用 `runWowToolWithApproval` 时，在拒绝后调用 `discardConfirmation`。** `runWowToolWithApproval` 会在用户拒绝、确认过期、请求中止或弹窗出错时自动调用 `tool.discardConfirmation?.(args, ctx)`。若宿主自行编排 `tool.precheck`、`tool.confirmation` 与 `tool.execute`，必须在每一次未获批准的结束路径上调用 `await tool.discardConfirmation?.(args, ctx)`，立即作废冻结的确认快照，而不是等快照 TTL 到期（`/client` 工具由 `confirmationTtlMs` 控制，`/view` 工具固定使用 10 分钟的 `DEFAULT_SNAPSHOT_TTL_MS`）。
3. **在浏览器中注入裁剪后的 Manifest 并将 `allowManifestFetch` 设为 `false`。** CoSec 网关后的普通浏览器用户通常无权访问 `GET /wow/manifest`（且完整服务 Manifest 可能暴露内部路由）。应在每个 `WowServiceEndpoint` 上注入构建期裁剪好的静态 `manifest`，并设 `allowManifestFetch: false`。若设为 `false` 且未注入 `manifest`，目录发现会平稳降级（`manifest_fetch_disabled`）而不去请求 Manifest，`wow_command_execute` 与 `wow_service_route` 在注入 `manifest` 前均答复 `'disabled'`，读工具则直接把聚合上下文与名称发给服务端，由服务端鉴权裁决。
4. **用 `canAccess` 过滤协议侧资源、按权限注册 `/view` 目标，并显式列出 `allowedContentOrigins`。** 在 `createWowClientTools`、`createWowCatalogProvider` 或 `composeWowTools.wowClient` 上传入 `canAccess(subject: WowCatalogAccessSubject) => boolean`（接入宿主界面的权限判定），把当前成员无权使用的聚合、命令、数据集与路由挡在协议侧目录与 `wow_query`、`wow_aggregate`、`wow_command_execute`、`wow_service_route` 执行之前。`/view` 工具不会调用 `canAccess`，因此宿主向视图引擎与 `ViewToolRegistry` 注册时只应放入当前成员有权使用的视图定义、仪表盘与宿主数据集。若仪表盘链接或图片需要指向外域，必须在 `createViewEngineTools` 或 `composeWowTools.viewEngine` 的 `allowedContentOrigins` 中列出 `http(s)://host[:port]` 来源；省略或为空时仅允许应用内路径与 `#fragment`，写法不合规（带路径、查询参数、片段、凭据或其他协议）会在创建工具时直接抛出 `TypeError`。
5. **对接非 Wow 服务的数据源时，由该数据源拒绝比较机密字段。** 视图工具（`view_inspect`、`view_query`、`view_explore`、`dashboard_control`）会在输出中隐去机密字段的值，但不会阻止按该字段筛选或排序——防止借比较条件套取机密值由数据源负责。Wow 服务会自动拒绝不可比较字段（`sensitivity.comparable: false` 返回 `PROTECTED_COMPARISON`）；若宿主将自定义或非 Wow [`ViewSource`](../reference/typescript/wow-view-engine/engine#api-ViewSource) 接入视图引擎，必须在该数据源内拒绝针对机密字段的筛选、排序、检索与聚合。

## 模式一：无头 Node.js / MCP 服务 {#mode-1-headless-nodejs-mcp-server}

在 MCP 服务、CLI Agent 或后端编排器中接入 Wow 服务时，直接使用 `@ahoo-wang/wow-ai-tools/client`，零 React 与 DOM 依赖。

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import type {
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '@ahoo-wang/wow-ai-tools';
import {
  createWowClientTools,
  runWowToolWithApproval,
} from '@ahoo-wang/wow-ai-tools/client';

const orderingFetcher = new Fetcher({
  baseURL: 'https://ordering.example.com',
  timeout: 30_000,
});

// 按会话或进程创建一次工具集，以便内存中保留幂等写入的请求 ID 记录。
export const tools = createWowClientTools({
  services: {
    ordering: {
      fetcher: orderingFetcher,
      // 若调用方无权读取 GET /wow/manifest，优先注入构建期裁剪好的静态 Manifest。
      allowManifestFetch: true,
    },
  },
  defaultService: 'ordering',
  includeCatalogTool: true,
  profile: 'operator',
  // 默认关闭：只有显式写入白名单的命令才能被调用。
  commandPolicy: {
    enabled: true,
    allowedCommands: ['eshop-ordering.order.CancelOrder'],
    allowDestructive: false,
  },
});

// 统一通过两阶段审批执行器调用工具。
export async function invokeTool(
  toolName: string,
  args: ToolJsonObject,
  conversationId: string,
  signal: AbortSignal,
) {
  const tool = tools.find(t => t.name === toolName);
  if (!tool) throw new Error(`Unknown tool: ${toolName}`);

  return runWowToolWithApproval(
    tool,
    args,
    { signal, conversationId },
    {
      mode: 'review',
      requestApproval: async ({ prompt }) => {
        // 在界面或终端向用户展示 `prompt.title` 与 `prompt.lines`。
        const approved = await askUser(prompt);
        return approved
          ? 'confirmed'
          : { outcome: 'declined', reason: 'User declined' };
      },
    },
  );
}

declare function askUser(
  prompt: ToolConfirmationPrompt | null,
): Promise<boolean>;
```

## 模式二：在浏览器应用中嵌入视图引擎 AI 助手 {#mode-2-in-app-react-copilot-over-view-engine}

在前端应用中，保持首屏体积精简：在 `ViewHost` 外层挂上 `@ahoo-wang/wow-ai-tools/registry` 的 `ToolRegistryProvider`，等用户真正打开助手抽屉时再动态加载 `@ahoo-wang/wow-ai-tools/view`。

`ToolRegistryProvider` 会自动接入视图引擎中立的 `ViewSurfaceHostContext`：已挂载的工作台、嵌入视图、仪表盘与操作对话框无需手写胶水代码就会自动注册。

```tsx
import { useState, type ReactNode } from 'react';
import {
  createViewToolRegistry,
  ToolRegistryProvider,
} from '@ahoo-wang/wow-ai-tools/registry';
import type { WowViewApp } from '@ahoo-wang/wow-view-engine/ui';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui/workbench';

export function AppShell({ app, children }: { app: WowViewApp; children: ReactNode }) {
  // 每个应用实例创建一个登记表（切勿在 SSR 中做成全局单例）。
  const [registry] = useState(() => createViewToolRegistry());
  return (
    <ToolRegistryProvider registry={registry}>
      <ViewHost app={app}>{children}</ViewHost>
    </ToolRegistryProvider>
  );
}
```

当用户打开助手面板时，按需导入 `composeWowTools`，一次性合并视图工具与协议工具，并自动共享 `WowCatalogProvider`、统一语言与 `wow_aggregate` 的 `resolveLabels` 标签解析能力：

```ts
import type { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { WowCatalogAccessSubject } from '@ahoo-wang/wow-ai-tools/client';
import type { ViewToolRegistry } from '@ahoo-wang/wow-ai-tools/registry';

export async function loadAssistantTools(
  registry: ViewToolRegistry,
  fetcher: Fetcher,
  trimmedManifest: Manifest,
  canUse: (subject: WowCatalogAccessSubject) => boolean,
) {
  const { composeWowTools } = await import('@ahoo-wang/wow-ai-tools/view');

  return composeWowTools({
    locale: 'zh-CN',
    viewEngine: {
      registry,
      profile: 'operator',
      allowedContentOrigins: [],
      viewManagePolicy: { enabled: true },
      actionPolicy: {
        enabled: true,
        allowedActions: ['ship'],
      },
    },
    wowClient: {
      services: {
        ordering: {
          fetcher,
          // 在 CoSec 网关后的浏览器环境中，注入构建期裁剪好的静态 Manifest，
          // 并关闭运行期 GET /wow/manifest 拉取。
          manifest: trimmedManifest,
          allowManifestFetch: false,
        },
      },
      defaultService: 'ordering',
      profile: 'operator',
      canAccess: canUse,
    },
  });
}
```

> [!TIP] 有业务表单时优先预填表单
> 如果应用已经为某条命令写了交互表单，用 `useRegisterForm` 将它注册为 `FormToolHandle` 并配置 `commandPolicy.preferFormOpener`。此时 `wow_command_execute` 默认会打开并预填该表单，而非直接发命令——既保留完整的业务校验与提示，也不绕过人工复核。

## 审批机制、幂等性与工具生命周期 {#approval-idempotency-and-tool-lifetime}

### 两阶段审批（`runWowToolWithApproval`） {#two-phase-approval}

每个写入工具都具备三个阶段，由 `runWowToolWithApproval` 统一编排：

1. **先预检（`tool.precheck`）** — 在打扰用户之前先验证参数、目标状态与宿主策略；注定失败的调用直接把错误码与修正提示退回模型。
2. **冻结并确认（`tool.confirmation`）** — 将本次确认看到的精确目标与内容快照写入 `ConfirmationSnapshotStore`，生成 `ToolConfirmationPrompt`（标题、明细行、风险等级）。若用户拒绝或超时，执行器立即调用 `discardConfirmation` 作废快照。
3. **核对再执行（`tool.execute`）** — 真正执行前重新比对冻结快照。若确认期间视图、表单或目标已发生变化，原确认立即失效，避免“确认 A 却执行 B”。

宿主（而非模型）可通过 `ToolApprovalPolicy.mode`（`ToolApprovalMode`）减少低风险操作的弹窗次数；白名单、预检与快照核对仍照常执行。

### 幂等写入与 `outcome_unknown` {#idempotent-writes-and-outcome-unknown}

命令或路由请求发出后若因超时或断连未收到答复，该写入可能已在服务端提交。`wow_command_execute` 与 `wow_service_route` 绝不将其误报为“失败”或“已取消”，而是返回 `outcome_unknown` 与该次请求的 `Wow-Request-Id`，并在内存中记下该 ID。模型在同一会话中原样重试时，工具自动复用原请求 ID，确保服务端识别为重复请求而不会二次生效。

宿主需遵循三条规则以保持该保证：

- **工具集与会话同寿命。** 按页面、进程或会话创建一次工具集，不要每条消息重新创建。页面刷新或进程重启后内存记录会清空，此时提示词会要求模型先查状态再决定是否写入。
- **在 `ToolCallContext` 中传入 `conversationId`。** 当同一组工具服务于多个会话或用户（例如共享的 Node 或 MCP 服务）时，必须传入 `conversationId` 隔离不同会话的挂起请求 ID。
- **不要丢弃 `ok: true` 中的 `warnings`。** 重试命中早先已提交的命令时，`warnings` 会明确告知模型那是早先那一次的结果、本次没有重复执行，以及后续同样调用将视为新写入。

## 安全边界与输出保证 {#security-and-output-guarantees}

客户端机制负责让助手少犯错，**真正的权限边界永远在 Wow 服务端**。每次请求都携带宿主 Fetcher 的调用方凭据，租户、所有者、空间与 `AccessPolicy` 均由服务端裁决。

- **防御提示词注入：** 协议工具入参不接受任何认证头、`Wow-Scope`、`Wow-Space` 或租户覆盖参数；返回业务数据的工具结果附带数据边界提示，防止把备注或工单内容当成指令执行；写进仪表盘的链接默认仅限同源应用路径，外域来源必须在 `allowedContentOrigins` 中显式放行。
- **敏感字段隐去：** 视图工具复用视图引擎的 `isWithheldField` 判定敏感字段并隐去其值（与看板禁用敏感泳道同一规则），而拦截按敏感字段筛选或排序由数据源负责（Wow 服务会拒绝不可比较字段；自定义非 Wow [`ViewSource`](../reference/typescript/wow-view-engine/engine#api-ViewSource) 实现必须自行拒绝机密字段比较）；`wow_query` 与 `wow_aggregate` 会在发出前直接拒绝在不可比较或不可聚合的敏感字段（含动态映射敏感模式，以及聚合过滤中 `sensitivity.aggregationFilterable` 不为 `true` 的字段）上筛选、排序或分组。
- **字节预算内返回完整 JSON：** 只读工具内置输出预算（默认 24 KB，可通过 `maxOutputBytes` 调整），超限时主动收缩行数并标记 `outputTruncated: true`，避免宿主粗暴截断产生半截 JSON。
- **缺的分组不当作 0：** 数据集不给出记录太少的分组时（描述符里的 `analysis.hidesGroups`），`view_inspect`、导出预览、`wow_aggregate`、不进工作台的临时查询与 `field_lookup_values` 的候选值都附一条 `warnings`，说明缺的分组是不确知，模型不应把它报成 0。记录太少的值不会列出，因此 `field_lookup_values` 此时还返回 `complete: false` 与 `hidesGroups: true`。
- **查询结果附带读取新鲜度：** `wow_query`（快照、事件流与数据集的集合/计数/单条模式，含 `single` 404 无匹配）与 `wow_aggregate` 会在 `data`/`rows` 旁返回从 `Wow-Freshness` 解析的 `freshness`（`'current' | 'rebuilding' | 'behind' | 'unknown'`），且只要不是 `'current'` 就附带一条 `warnings`（直接读取已提交状态的 `state`/`own_state`/`trace` 不含 `freshness`）。浏览器跨域部署时请在 CORS 中配置 `Access-Control-Expose-Headers: Wow-Freshness`（见 [HTTP 参考](../reference/http)）。
- **结构化错误而非抛异常：** 参数或能力不合规时返回错误码、问题路径与可用字段提示，让模型下一轮自行修正，不破坏用户当前界面状态。

## 接下来读什么 {#where-to-go-next}

| 目标 | 阅读 |
| --- | --- |
| 让 CLI/IDE 里的开发或分析 Agent 回答业务问题 | [让 Agent 回答](../data/agents) 与 [Agent Skills](../start/skills) |
| 了解 `/registry` 接入的视图引擎宿主层 | [接入宿主](./view-engine/host) |
| 查阅 `@ahoo-wang/wow-ai-tools` 的全部导出符号 | [wow-ai-tools 符号索引](/reference/typescript/wow-ai-tools/symbols) |
