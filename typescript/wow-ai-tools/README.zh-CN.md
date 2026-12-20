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
