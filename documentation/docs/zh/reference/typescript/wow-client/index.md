---
title: 'wow-client 参考'
description: '@ahoo-wang/wow-client 包：它的六个入口、各自导出什么，以及生成的符号索引和 API 报告在哪里。'
---

# wow-client 参考

`@ahoo-wang/wow-client` 是 Wow 服务路由的 TypeScript 客户端，基于 [Fetcher](https://fetcher.ahoo.me/)：带等待的命令、状态读取、快照查询、事件查询和数据集查询、Manifest，以及服务回答的 problem。`wow-generator` 写出的客户端构建在它之上。怎样使用它，见 [TypeScript 指南](../../../typescript/)；本参考列出它导出什么。

## 入口 {#entries}

| 入口 | 包含 | 符号 |
| --- | --- | --- |
| `@ahoo-wang/wow-client` | `CommandClient` 及命令选项、`WaitPlan`、`CommandRejectedError`、`StateClient`、`SnapshotQueryClient`、`EventQueryClient`、`QueryModelClient`、`DatasetClient`、`fetchManifest`、`WowProblemError` 与 `FrameworkErrorCodes`、等待的各跳（`Hop`）、线上类型和精确数字的 JSON 辅助函数；不含查询 DSL，那是 `/dsl` 的 | [根入口](/reference/typescript/wow-client/symbols)（英文） |
| `@ahoo-wang/wow-client/dsl` | 只有查询 DSL：`filter`、`aggregation`、排序、投影、分页、游标查询、查询工厂、能力描述符的类型和 `QueryErrorCodes`，没有 Fetcher，也没有 `fetcher-eventstream` 安装的任何流补丁 | [`/dsl`](/reference/typescript/wow-client/symbols-dsl)（英文） |
| `@ahoo-wang/wow-client/errors` | 错误类（`WowProblemError`、`CommandRejectedError`）、类型守卫（`isWowProblemError`、`isCommandRejectedError`、`isProblem`）、`FrameworkErrorCodes` 与 RFC 9457 problem 辅助函数（`readProblem`、`toWowProblemError`、`retryOf`、`requestIdOf`），不含 `CommandClient` 与 Fetcher | [`/errors`](/reference/typescript/wow-client/symbols-errors)（英文） |
| `@ahoo-wang/wow-client/routes` | `ServiceRoutes` 与 `ServiceRouteOptions`：按服务的 Manifest 给出的名字调用服务自己的路由，即处理函数是服务自身代码的那些路由；生成的 `<Context>Routes` 建立在它之上 | [`/routes`](/reference/typescript/wow-client/symbols-routes)（英文） |
| `@ahoo-wang/wow-client/testing` | 用于测试和开发运行的辅助函数，从不用于生产：`commandResultOf`、`snapshotOf`、`problemOf` 和 `problemResponse` 构建服务会回答的内容，供假实现使用；`developmentCaller` 用只有开发运行才读取的请求头，以某个调用方的身份发送每个请求 | [`/testing`](/reference/typescript/wow-client/symbols-testing)（英文） |
| `@ahoo-wang/wow-client/spi` | 各 Wow 包共用、应用不需要的辅助函数：遍历 Manifest 的 JSON Schema（`schemaPartsOf`、`computedNames`、`requiredInputNames`），以及按别名、动态键与敏感级别查找查询模型的字段（`fieldLookupOf`、`resolveModelField`），没有 Fetcher。全部是 `@experimental`：次版本可能改动它（[兼容性](../../../typescript/compatibility#experimental-declarations)） | [`/spi`](/reference/typescript/wow-client/symbols-spi)（英文） |

当一个 bundle 只构建查询，并通过它自己的客户端发送时，使用 `/dsl`。

## 生成的部分 {#the-generated-half}

六个符号索引页由包的 `scripts/api-report.mjs` 从构建出的声明生成：每个导出的名字、它的种类以及它 TSDoc 的第一句话。同一次运行把每个入口的完整签名保存在它的 API 报告 `test/api/root.api.md`、`dsl.api.md`、`errors.api.md`、`routes.api.md`、`testing.api.md` 和 `spi.api.md` 中，构建结果与提交的报告或页面不同时就会失败。因此对导出面的改动会在审查中显现，报告中的 `-` 行会给拉取请求打上 `breaking-change` 标签。

## 另见 {#see-also}

- [发送命令](../../../typescript/commands)、[读取与查询](../../../typescript/queries)和[生成客户端](../../../typescript/generate)：这个包的实际用法。
- [兼容性与版本](../../../typescript/compatibility)：peer 依赖、运行时和版本范围。
- [查询语言](../../query-language)和 [HTTP API](../../http)：它所发送内容的服务端。
