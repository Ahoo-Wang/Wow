---
title: OpenAPI 与 springdoc
description: 服务路由的 OpenAPI 3.1 文档：运行时提供、构建时生成，并与应用自己的控制器一起合并进 springdoc 的文档和 Swagger UI。
outline: deep
---

# OpenAPI 与 springdoc

服务的路由来自它的 Manifest，它们的 OpenAPI 文档也是：每个命令、状态读取、查询和数据集路由，以及 Manifest 中类型的请求和响应 schema。本页说明在哪里获取这份文档，以及它怎样并入 springdoc 的文档。

## 获取文档 {#get-the-document}

| 在哪里 | 何时 |
| --- | --- |
| `GET /wow/openapi` | 运行时，从服务合并后的 Manifest 生成（`wow.http.openapi.enabled`，默认打开） |
| `build/wow/openapi.json` | 构建时，由 Gradle 插件的 `generateWowOpenApi` 生成，供需要在服务运行之前就拿到它的工具使用 |

文档遵循 OpenAPI 3.1 与 JSON Schema 2020-12（省略 `jsonSchemaDialect` 以兼容 Swagger UI 在 OpenAPI 3.1 默认方言下的解析）。文档**仅描述公开端口**：内部端口调用、集群通道、信号、`@InternalCommand` 内部命令以及仅供内部命令使用的 schema 均不包含在内（[仅限内部受理的命令](./aggregates#keep-a-command-internal)）。

请求 schema 按服务实际读入的结构描述。当请求携带的类型（命令体、生命周期命令体、服务路由参数或请求体）在任意嵌套层级含有无支撑字段的计算属性（`val searchCode: String get() = …`）时，该属性在输出中标记为 `readOnly` 且必填，因此 OpenAPI 会额外生成配套的 `<组件名>Input` schema（如 `shop.ProductRefInput`，若与已有类型重名则递增后缀 `_2`；TypeScript 客户端对应 `ProductRefInput` / `ProductRefInput2`）。`*Input` schema 保留计算属性的 `readOnly` 定义但将其移出 `required`，并将嵌套引用一并指向对应的 `*Input`——调用方既可省略计算属性，也可直接原样回传从服务读到的对象。可能返回部分投影的快照查询同样会生成配套的 `<组件名>Projection` schema（移除存在性与基数约束，同时保留已声明字段的类型与嵌套 schema）。请求引用 `*Input`，快照查询响应按需引用 `*Projection`，而完整状态读取、轨迹、事件与其他响应引用原类型。

## 配合 springdoc {#with-springdoc}

应用的类路径上有 springdoc 时，Wow 的文档会并入 springdoc 的文档，所以 `/v3/api-docs` 和 Swagger UI 会同时列出应用自己的控制器和 Wow 的路由：

- Wow 的路由合并进 springdoc 的默认文档。两者都定义了的路由（按路径和方法），或者两者以不同定义使用的同一个组件名，会让启动失败；启动时会渲染一次文档来检查。
- 分组 `wow.http.openapi.springdoc.group`（`wow`）单独提供 Wow 的路由，位于 `/v3/api-docs/wow`。
- 设置 `wow.http.openapi.springdoc.application-group` 会额外注册一个分组（`/v3/api-docs/<application-group>`），单独提供应用自己的路由而不合并 Wow 路由——适合 Wow 路由由 Manifest 生成 TypeScript 客户端、自定义控制器由 OpenAPI 生成客户端且避免重复生成的场景。
- Swagger UI 先列出默认文档，再列出各个分组。
- `/v3/api-docs` 和 Swagger UI 属于 springdoc，由应用的安全配置保护。`GET /wow/openapi` 不变。

`wow.http.openapi.springdoc.enabled: false` 关闭这个桥接。

如果受信代理把服务挂在一个路径前缀下、转发时去掉这个前缀，并用 `X-Forwarded-Prefix` 送出它，请设置 `server.request.header.forwarded.strategy: web-server`（宿主默认为 `none`）以及 `server.request.header.forwarded.use-prefix: true`（Spring Boot 4.2 未开启时忽略 `X-Forwarded-Prefix`）：缺少任一项时，Swagger UI 的 URL 都缺少这个前缀。按上下文前缀路由并保留前缀的网关（Wow 的路由正是这样设计的）无需设置。

## 安全方案 {#security-schemes}

springdoc 的文档（`/v3/api-docs`、`/v3/api-docs/wow`）声明调用方怎样出示它的身份，这样 Swagger UI 的 “Try it out” 就会发送它；`GET /wow/openapi` 和构建产出的文档不声明。宿主根据它的调用方解析器填写这部分：CoSec 的解析器接收 bearer 令牌，开发调用方接收 `Wow-*` 身份请求头，每个请求头一个方案。它们的全局 `security` 是一条列出它们全部的要求：它们是同一个身份的各个部分，由请求一起发送，而不是几选一。使用自己的解析器的应用，用一个 `WowOpenApiSecurity` Bean 声明它的方案，这个 Bean 会替换宿主的。

## 宿主添加的内容 {#what-the-host-adds}

运行中的服务提供的文档（`GET /wow/openapi`，以及 springdoc 的）还会列出宿主给路由添加的、Manifest 里没有的内容。构建生成的 `openapi.json` 不包含这些：构建写出它时没有配置宿主。

- **请求事实：** `wow.http.request-facts` 列出的请求头，每个都是每条命令的请求头参数，命令会把它拷进自己的头部。
- **请求 id 头：** 集成在 `Wow-Request-Id` 之外读取的请求头，是每条命令的参数；开着 CoSec 时是 `CoSec-Request-Id`。
- **过滤器在路由之前的回答：** 读取操作（状态读取、轨迹、查询、描述符与数据集路由）在每份文档（包括构建生成的 `openapi.json`）中都已列出 429 `wow.request.rate-limited`、503 `wow.auth.unavailable` 与 503 `wow.peer.unavailable`；开着 CoSec 时，其过滤器还会把 429 `wow.request.rate-limited` 和 503 `wow.auth.unavailable` 补充到其余操作（如命令和服务路由）上。
- **空间请求头、错误状态码与 Wow 自身路由：** 宿主读取的空间请求头（构建生成的文档列出 `Wow-Space`，而启用 CoSec 的宿主读取 `CoSec-Space-Id`，并对 `Wow-Space` 回答 400）、`wow.http.errors` 配置的 HTTP 状态码，以及宿主提供哪些 Wow 自身路由（`GET /wow/manifest`、数据集路由和运维路由）。

## 基于文档的客户端 {#clients-from-the-document}

TypeScript 客户端从 Manifest 而不是 OpenAPI 文档生成，这样它们能保留 OpenAPI 表达不了的东西，例如等待计划和查询字段；与文档一样，它们不含内部命令。OpenAPI 文档服务于其他所有语言和工具。
