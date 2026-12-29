# `@ahoo-wang/wow-ai-tools`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-ai-tools.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-ai-tools)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![文档](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/zh/typescript/ai-tools)

[English](./README.md)

**基于 Manifest 与视图引擎运行时的 [Wow](https://github.com/Ahoo-Wang/Wow) 安全 AI 工具包——不抓 DOM、不拼原始 SQL、写入默认关闭、不丢 `int64`/`decimal` 精度、超时重试不重复生效。**

`@ahoo-wang/wow-ai-tools` 将 Wow 服务的 Manifest、实时查询能力描述符与 `@ahoo-wang/wow-view-engine` 运行时封装为 16 个协议无关的工具（`WowTool`），可轻松接入 MCP 服务、OpenAI、Anthropic 或 Vercel AI SDK。所有写入工具默认关闭（fail-closed），经两阶段审批（`runWowToolWithApproval` + `ConfirmationSnapshotStore`）执行，并通过 `outcome_unknown` 请求 ID 记忆实现幂等重试。

## 四个入口

- **`@ahoo-wang/wow-ai-tools`** — 零依赖核心契约（`WowTool`、`ToolCallContext`、`WowCatalogProvider`）、审批执行器（`runWowToolWithApproval`）、结果/错误格式化、24 KB 完整 JSON 字节预算、`ConfirmationSnapshotStore`、稳定指纹与敏感值脱敏。
- **`@ahoo-wang/wow-ai-tools/client`** — 无头协议工具（`createWowClientTools`、`createWowCatalogProvider`），覆盖 Manifest 发现、快照/事件/数据集查询与聚合、白名单命令与自定义路由。不依赖 React、DOM 或 `wow-view-engine`，可直接用于 Node、MCP 服务与 CLI 代理。
- **`@ahoo-wang/wow-ai-tools/registry`** — 轻量级视图工具注册表与 React 桥接（`createViewToolRegistry`、`ToolRegistryProvider`、`ToolSurfaceScope`、表单与详情桥接钩子），适合随宿主外壳首屏挂载而不拉入工具实现。
- **`@ahoo-wang/wow-ai-tools/view`** — 无头视图引擎工具（`createViewEngineTools`）与组合工厂（`composeWowTools`），在助手面板打开时按需懒加载。

## 安装

仅使用协议工具（Node / MCP / 无头场景）：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-ai-tools
```

浏览器视图引擎宿主：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-view-engine @ahoo-wang/wow-ai-tools react
```

## 快速开始

### 无头 / MCP 服务（白名单命令 + 两阶段审批）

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

const fetcher = new Fetcher({
  baseURL: 'https://ordering.example.com',
  timeout: 30_000,
});

// 按会话/进程创建一次，以便内存中保留幂等写入的请求 ID 记录。
export const tools = createWowClientTools({
  services: { ordering: { fetcher } },
  defaultService: 'ordering',
  includeCatalogTool: true,
  profile: 'operator',
  commandPolicy: {
    enabled: true,
    allowedCommands: ['eshop-ordering.order.CancelOrder'],
    allowDestructive: false,
  },
});

export async function runTool(
  toolName: string,
  args: ToolJsonObject,
  conversationId: string,
  signal: AbortSignal,
  confirm: (prompt: ToolConfirmationPrompt | null) => Promise<boolean>,
) {
  const tool = tools.find(t => t.name === toolName);
  if (!tool) throw new Error(`Unknown tool: ${toolName}`);
  return runWowToolWithApproval(
    tool,
    args,
    { signal, conversationId },
    {
      mode: 'review',
      requestApproval: async ({ prompt }) =>
        (await confirm(prompt))
          ? 'confirmed'
          : { outcome: 'declined', reason: 'User declined' },
    },
  );
}
```

### 浏览器视图引擎宿主（按需加载 `/view`）

```tsx
import type { ReactNode } from 'react';
import {
  createViewToolRegistry,
  ToolRegistryProvider,
} from '@ahoo-wang/wow-ai-tools/registry';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui/workbench';

const registry = createViewToolRegistry();

export function App({
  engine,
  children,
}: {
  engine: ViewEngine;
  children: ReactNode;
}) {
  return (
    <ToolRegistryProvider registry={registry}>
      <ViewHost engine={engine}>{children}</ViewHost>
    </ToolRegistryProvider>
  );
}
```

用户打开助手面板时再动态导入 `composeWowTools`（或 `createViewEngineTools`）：

```ts
import type { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ViewToolRegistry } from '@ahoo-wang/wow-ai-tools/registry';

export async function loadTools(
  registry: ViewToolRegistry,
  fetcher: Fetcher,
  trimmedManifest: Manifest,
) {
  const { composeWowTools } = await import('@ahoo-wang/wow-ai-tools/view');
  return composeWowTools({
    locale: 'zh-CN',
    viewEngine: { registry, profile: 'operator' },
    wowClient: {
      services: {
        ordering: {
          fetcher,
          manifest: trimmedManifest,
          allowManifestFetch: false,
        },
      },
      defaultService: 'ordering',
      profile: 'operator',
    },
  });
}
```

## 写入与工具的存活时间

发出去却没有得到答复的写入，以 `outcome_unknown` 告诉模型，并带上请求 ID。`wow_command_execute` 与 `wow_service_route` 记着这个 ID：原样再调一次就是同一个请求，命令不会执行两遍。宿主因此要做到三点：

- **一段会话从头到尾用同一组工具**：一个页面、一个进程或一个会话创建一次，不要每条消息创建一次。ID 记在 `createWowClientTools` 或 `composeWowTools` 创建的工具的内存里；重新加载之后，同样的调用就是新请求，所以工具叫模型先去查状态。
- **一组工具服务多段会话或多个用户时，在调用上下文里给出 `conversationId`**。不给，就只按输入区分写入：两次一样的写入，后一次可能用上前一次丢了答复的 ID，并被告知没有再执行什么；丢了答复的那一方再调一次，发的就是新的写入。
- **把 `ok: true` 里的 `warnings` 也交给模型或用户**：再发的写入若早已执行过，就在那里说明，并说明此后同样的调用是一次新的写入。

## 文档

- [AI 工具指南](https://wow.ahoo.me/zh/typescript/ai-tools)
- [AI Agent 与助手](https://wow.ahoo.me/zh/data/agents)
- [视图引擎指南](https://wow.ahoo.me/zh/typescript/view-engine/)
- [wow-ai-tools 符号索引](https://wow.ahoo.me/reference/typescript/wow-ai-tools/symbols)
- [兼容性与版本](https://wow.ahoo.me/zh/typescript/compatibility#experimental-declarations)

[English](./README.md) · [许可证](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
