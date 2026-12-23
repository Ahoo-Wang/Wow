# @ahoo-wang/wow-ai-tools

面向 [Wow](https://github.com/Ahoo-Wang/Wow) 的协议无关 AI 工具包，按消费场景拆分为四个 ESM 入口：

- **`@ahoo-wang/wow-ai-tools`** — 零依赖核心契约（`WowTool`、`ToolCallContext`、`WowCatalogProvider`）、审批执行器（`runWowToolWithApproval`）、结果/错误格式化、字节预算、`ConfirmationSnapshotStore`、稳定指纹与敏感值脱敏。
- **`@ahoo-wang/wow-ai-tools/client`** — 无头协议工具（`createWowClientTools`、`createWowCatalogProvider`），覆盖 Manifest 发现、快照/事件/数据集查询与聚合、白名单命令与自定义路由。不依赖 React、DOM 或 `wow-view-engine`，可直接用于 Node、MCP 服务与 CLI 代理。
- **`@ahoo-wang/wow-ai-tools/registry`** — 轻量级视图工具注册表与 React 桥接（`createViewToolRegistry`、`ToolRegistryProvider`、`ToolSurfaceScope`、表单与详情桥接钩子），适合随宿主外壳首屏挂载而不拉入工具实现。
- **`@ahoo-wang/wow-ai-tools/view`** — 无头视图引擎工具（`createViewEngineTools`）与组合工厂（`composeWowTools`），按需懒加载。

## 安装

仅使用协议工具（Node / MCP / 无头场景）：

```bash
pnpm add @ahoo-wang/wow-ai-tools @ahoo-wang/wow-client
```

浏览器视图引擎宿主：

```bash
pnpm add @ahoo-wang/wow-ai-tools @ahoo-wang/wow-client @ahoo-wang/wow-view-engine react
```

## 写入与工具的存活时间

发出去却没有得到答复的写入，以 `outcome_unknown` 告诉模型，并带上请求 ID。`wow_command_execute` 与 `wow_service_route` 记着这个 ID：原样再调一次就是同一个请求，命令不会执行两遍。宿主因此要做到三点：

- **一段会话从头到尾用同一组工具**：一个页面、一个进程或一个会话创建一次，不要每条消息创建一次。ID 记在 `createWowClientTools` 或 `composeWowTools` 创建的工具的内存里；重新加载之后，同样的调用就是新请求，所以工具叫模型先去查状态。
- **一组工具服务多段会话或多个用户时，在调用上下文里给出 `conversationId`**。不给，就只按输入区分写入：两次一样的写入，后一次可能用上前一次丢了答复的 ID，并被告知没有再执行什么；丢了答复的那一方再调一次，发的就是新的写入。
- **把 `ok: true` 里的 `warnings` 也交给模型或用户**：再发的写入若早已执行过，就在那里说明，并说明此后同样的调用是一次新的写入。
