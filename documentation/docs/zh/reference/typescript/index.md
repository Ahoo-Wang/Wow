---
title: TypeScript 参考
description: 各个 Wow TypeScript 包的参考，以及它们的状态与入口。
---

# TypeScript 参考

每个包一份参考。按任务阅读请从 [TypeScript 指南](../../typescript/)开始；支持的服务端、API 稳定性与运行环境见[兼容性矩阵](../../typescript/compatibility.md)。

| 包 | 状态 | 入口 | 参考 |
| --- | --- | --- | --- |
| `@ahoo-wang/wow-client` | Wow 9.2.0 起在 npm 上 | `@ahoo-wang/wow-client`、`/dsl`（不含 HTTP 的查询 DSL）、`/errors`、`/routes`、`/testing` | [wow-client](./wow-client/) |
| `@ahoo-wang/wow-generator` | Wow 9.2.0 起在 npm 上（编程 API 为 `@experimental`；生成的代码已冻结） | 命令 `wow-generator`；`CodeGenerator` | [wow-generator](./wow-generator/) |
| `@ahoo-wang/wow-react` | Wow 9.2.0 起在 npm 上（全部导出均为 `@experimental`） | `@ahoo-wang/wow-react` | [wow-react](./wow-react/) |
| `@ahoo-wang/wow-view-engine` | Wow 9.2.0 起在 npm 上 | `@ahoo-wang/wow-view-engine`、`/react`（`/react/surface-host`）、`/spi`、`/ui`（`/ui/embed`、`/ui/workbench`、`/ui/dashboard`）、`/testing`、`/react-router` 与样式表（`/styles.css`、`/embed.css`、`/themes.css`、`/shadcn-bridge.css`）；命令行 `wow-view-engine theme-check` | [wow-view-engine](./wow-view-engine/) |
| `@ahoo-wang/wow-view-store` | Wow 9.2.0 起在 npm 上 | `@ahoo-wang/wow-view-store` | [wow-view-store](./wow-view-store/) |
| `@ahoo-wang/wow-ai-tools` | Wow 10.0.0 起在 npm 上（`@experimental`） | `@ahoo-wang/wow-ai-tools`、`/client`、`/registry`、`/view` | [指南](../../typescript/ai-tools) · [根入口](/reference/typescript/wow-ai-tools/symbols)、[`/client`](/reference/typescript/wow-ai-tools/symbols-client)、[`/registry`](/reference/typescript/wow-ai-tools/symbols-registry)、[`/view`](/reference/typescript/wow-ai-tools/symbols-view)（英文） |

这六个包均带 provenance 发布到 npm。
