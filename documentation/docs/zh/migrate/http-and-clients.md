---
title: HTTP 与 TypeScript 客户端
description: 9.x 升级到 V10 时 HTTP 路由、请求头、RFC 9457 错误体与 TypeScript 包的全部变更，以及前端协同迁移步骤。
---

# HTTP 与 TypeScript 客户端

V10 以编译期 Manifest 统一驱动 HTTP 契约，全面更新了路由、请求头、错误体与客户端包，且不保留兼容层——所有调用方必须与服务端在同一切换窗口同步升级。改造顺序固定：先稳定服务端的 V10 Manifest，再基于该 Manifest 重新生成 TypeScript 客户端，最后按编译错误与行为清单逐项修复。`wow-migrate` Skill 依据其 `http-and-clients.md` 参考文档自动推进这一流程。

## 路由 {#routes}

| 9.x | V10 |
| --- | --- |
| `POST /<context>/[tenant/{tenantId}/][owner/{ownerId}/]<aggregate>/{id}/<action>`（含 `PUT`、`PATCH` 及自定义动作） | 统一为 `POST /<context>/<aggregate>/{id}/<command>`（kebab-case）。创建命令及 ID 即所有者的聚合（9.x `OwnerPolicy.AGGREGATE_ID`）也支持不带 `{id}` 的路由；命令体已指明聚合（`@AggregateId`）的命令**仅**提供不带 `{id}` 的路由。租户与所有者一律取自调用方，不再出现在路径中。 |
| `DELETE …/{id}`、`PUT …/{id}/recover` | `DELETE /<context>/<aggregate>/{id}`、`POST …/{id}/wow.lifecycle.restore-aggregate` |
| `PUT …/{id}/tags` | 改为调用聚合自身设置 `@Access` 访问属性的领域命令路由（[标签与基于属性的访问](./source#tags-and-attribute-based-access)） |
| `…/snapshot/{single,list,paged,cursor,count,aggregation}`、`/state` 变体、`…/event/…` | 统一为 `POST /<context>/<aggregate>/snapshot/query` 与 `…/events/query`，在请求体 `kind` 中指定查询类型 |
| `GET …/snapshot/schema` | 对同一查询路由发 `GET`：返回带 `ETag` 的能力描述符 |
| `GET …/{id}/state/{version}`、`…/state/tracing` | `GET /<context>/<aggregate>/{id}/state`（支持 `?version=`、`?at=`、`?minVersion=`）以及 `…/state/trace` |
| `PUT …/{id}/snapshot`（重建快照） | `POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot`，请求体为 `{"ids": [...]}` |
| 状态事件重发、按版本重新分发 | 10.0 暂不提供（规划于 10.x）；失败版本作为停放条目在 `/wow/ops/parked` 下重试 |
| `/wow/command/send`、`/wow/command/wait` | 改为每条命令各自的独立路由 |
| `/dataset/…` | `GET /wow/dataset`、`POST /wow/dataset/<context>/<dataset>/query` |

盘点旧路径时，请以 9.x 服务生成的 OpenAPI 文档为准，不要只看源码注解。所有引用 9.x 路径的 API 网关规则、CoSec 策略和外部接口文档都要同步修改。完整 V10 路由清单见[HTTP API](../reference/http)。

## 请求头 {#headers}

| 9.x | V10 |
| --- | --- |
| `Command-Wait-Stage`、`-Context`、`-Processor`、`-Function`、`Command-Wait-Tail-*` | `Wow-Wait`：用 `>` 连接的多跳等待计划，支持 `accepted`、`committed`、`snapshot`、`handled([context/]Processor.function)`，默认为 `snapshot` |
| `Command-Wait-Timeout` | `Wow-Wait-Timeout`：支持 `500ms`、`10s` 或 ISO-8601 时长 |
| `Command-Request-Id` | `Wow-Request-Id` |
| `Command-Aggregate-Version` | `If-Match: "<version>"`；读取响应返回 `ETag` |
| `Command-Tenant-Id`、`Command-Owner-Id`、`Command-Aggregate-Id` | 由调用方与路由自动确定；获准跨作用域操作的调用方传 `Wow-Scope`。指定空间使用 `Wow-Space`（在 CoSec 宿主上使用 `CoSec-Space-Id`，其 OpenAPI 会列出 `CoSec-Space-Id` 并拒绝 `Wow-Space`） |
| `Command-Local-First`、`Command-Type`、`Command-Header-*` | 已移除；需作为请求事实透传的请求头统一配置在 `wow.http.request-facts` 白名单中 |
| 作为别名读取的 `CoSec-Request-Id`、`CoSec-Space-Id` | 仅在 CoSec 宿主上生效：未传 `Wow-Request-Id` 时回退读取 `CoSec-Request-Id`；空间头使用 `CoSec-Space-Id` 替代 `Wow-Space`（在 CoSec 宿主传 `Wow-Space` 返回 400）。非 CoSec 宿主使用 `Wow-Request-Id` 与 `Wow-Space` |

等待阶段按语义映射：`SENT` → `accepted`、`PROCESSED` → `committed`、`SNAPSHOT` → `snapshot`，`PROJECTED` / `EVENT_HANDLED` / `SAGA_HANDLED` 映射为指定目标订阅的 `handled(...)` 跳。

## 错误 {#errors}

V10 用标准 RFC 9457 problem（`application/problem+json`）取代 9.x 的 `ErrorInfo`（`errorCode`、`errorMsg`、`bindingErrors`）：

- **响应结构：** 包含 `type`（`urn:wow:error:<code>`）、`title`、`status`、`detail`、`code`、`violations`；命令到达聚合后还会附带完整的 `result`。
- **错误码全面重命名：** 框架错误码统一以 `wow.*` 开头（如 `wow.aggregate.not-found`、`wow.aggregate.version-mismatch`、`wow.command.busy`）；领域拒绝码格式为 `<context>.<aggregate>.<code>`，未声明状态码时默认返回 HTTP 422。
- **重复创建行为：** 9.x 用 `@OnError` 覆盖框架错误提示的做法已移除；创建已存在的聚合会在决定函数运行前直接返回 `wow.aggregate.exists`（409）。

全局搜索前端和调用方中硬编码的 9.x 错误码，参照[错误码](../reference/error-codes)逐一替换。

## TypeScript 包 {#typescript-packages}

| 9.x | V10 |
| --- | --- |
| `@ahoo-wang/fetcher-wow`，或 9.x `@ahoo-wang/wow-client` | V10 `@ahoo-wang/wow-client`，peer 依赖 `@ahoo-wang/fetcher` 与 `@ahoo-wang/fetcher-eventstream` |
| `@ahoo-wang/fetcher-generator`，或读取 `/v3/api-docs` 的 9.x `wow-generator` | V10 `@ahoo-wang/wow-generator`，读取 `GET /wow/manifest` 或提交的 `manifest/baseline.json`。原 OpenAPI 转 Wow 路径、`fetcher-generator` 命令及 `fetcher-generator.config.json` 已移除 |
| `@ahoo-wang/fetcher-react` 中的 Wow hooks，或 9.x `wow-react` | V10 `@ahoo-wang/wow-react` |
| `@ahoo-wang/fetcher-viewer`（冻结于 5.x）及 `fetcher-react` 数据监视器 | `@ahoo-wang/wow-view-engine`，基于声明式视图定义与宿主重建 |
| 9.x 视图存储路由 | `@ahoo-wang/wow-view-store` 中的 `WowViewStore`，对接 V10 视图存储服务 |

所有 `@ahoo-wang/wow-*` 包应锁定在同一 V10 次版本（[兼容性与版本](../typescript/compatibility)）。原 fetcher 仓库的 `fetcher-wow-cqrs` 与 `fetcher-openapi-generator` Skill 已整合为 Wow 的 `wow-client` Skill。`@ahoo-wang/fetcher` 核心包仍保留在原仓库中，作为 Wow 各包的 peer 依赖，且不反向依赖任何 Wow 包。

## 客户端代码 {#client-code}

| 9.x | V10 |
| --- | --- |
| 带 `commandHeaders` 与 `waitStrategy({ stage: CommandStage.SNAPSHOT })` 的 `CommandClient.send(…)` | 生成的 `<Aggregate>CommandClient.<command>(id, body, { wait: WaitPlan.SNAPSHOT })`；创建命令为 `<command>(body, { id, wait })` |
| `sendAndWaitStream` | 生成的 `…Stream` 方法 |
| `QueryClientFactory`、`<aggregate>QueryClientFactory` | 生成的 `<Aggregate>SnapshotQueryClient`、`<Aggregate>EventQueryClient` 与 `<Aggregate>StateClient` |
| `pagedState`、`listState`、`singleState` | `paged`、`list`、`single` 返回完整记录：读取 `record.state`，或使用字面量 `include` 做字段投影 |
| `getStateById(id)` | `<Aggregate>StateClient.get(id)`（命令后读己所写可传入 `minVersion`） |
| `EventStreamQueryClient`（带 `bodyType` 的 `body[]`） | `EventQueryClient`：提交携带 `{ name, revision, body }` 构成的 `events[]`，其中 `name` 为 `<context>.<aggregate>.<Event>` |
| `@ahoo-wang/wow-client/legacy`（`Condition`） | 已移除：改用 `@ahoo-wang/wow-client/dsl` 的 `filter.*` |
| `urlParams.path.{ tenantId, ownerId }`、`contextAlias` | 已移除（身份取自调用方）；网关前缀改用 `basePath` |
| `toWowError`、`ErrorCodes`、`errorCode`、`bindingErrors` | `error instanceof WowProblemError`（`code`、`status`、`violations`、`retry`）；搭配 `FrameworkErrorCodes` 与生成的 `<Context>Contract.<Aggregate>.Errors` |
| 失败命令携错误码 resolve | 所有未成功的命令统一 reject：聚合拒绝抛出 `CommandRejectedError`（含 `code`、`error`、`violations`、`result`），其他失败抛出 `WowProblemError` |

完整客户端用法见[TypeScript 指南](../typescript/)。

## 不会产生类型错误的变化 {#what-changes-without-a-type-error}

以下七项行为变化不会触发 TypeScript 编译报错，务必人工逐项核查：

- **错误码字符串。** 匹配旧错误码的字符串判断仍能通过编译，请全局 grep 清理所有硬编码的 9.x 错误码。
- **精确数值改用字符串。** `Long`、`UInt`、`BigInteger`、`ULong`、`BigDecimal` 与 `Number` 在 V10 类型中均映射为 `string` 以保证精度；原有 `a + b` 等算术运算若不改造会静默变成字符串拼接。
- **相对时间过滤器。** 12 个固定日历线上操作符（`today`、`yesterday`、`tomorrow`、`this-week`、`last-week`、`next-week`、`this-month`、`last-month`、`next-month`、`this-year`、`last-year`、`next-year`）收口为统一的 `{ "op": "period", "field": ..., "unit": "day"|"week"|"month"|"year", "offset": -1000..1000, "timeZone"?: ... }`（Kotlin 与 TypeScript DSL 里的 `today()`、`thisWeek()` 等便捷方法继续保留并构造 `period`）。同时时区字段从 `zoneId` 改为 `timeZone`（继续传 `zoneId` 会因未知属性被拒绝），省略 `timeZone` 时按 UTC 计算日期边界，不再沿用服务端时区；涉及本地自然日时请显式传入 `timeZone`。
- **命令体指明聚合的命令。** 此类命令没有带 `{id}` 的路由；手写 `fetch` 若仍拼入 `{id}` 会收到 404，需改发往无 `{id}` 路由并在请求体中传 ID。
- **事件名格式。** 9.x 的 `bodyType` 类名改为 `<context>.<aggregate>.<Event>` 形式的 `name`；依赖它保存的筛选条件和事件时间线界面需同步更新。
- **跨所有者或跨空间访问。** 操作其他所有者或空间的聚合统一返回 `404 wow.aggregate.not-found`（与读操作及聚合不存在一致），不再通过 403 暴露资源存在性。仅当创建命令指定了他人聚合时返回 `403 wow.aggregate.forbidden`（[内核检查什么](../guide/ownership#what-the-kernel-checks)）。
- **快照元数据字段。** 9.x 的 `eventId` 与 `snapshotTime` 已移除；保留 `firstEventTime`、`lastEventTime`、`operator` 与 `firstOperator`，`tags` 更名为 `access`（访问属性）。

## 迁移步骤 {#steps}

1. **等上游服务契约稳定后再启动。** 对着 V10 Manifest 开发前端，并在服务群切换窗口内、服务端验证通过之后且放开流量之前发布（[前端](./cutover#front-ends)）。
2. **确认 V10 Manifest 已就绪**并通过兼容性基线检查。
3. **升级依赖并重新生成客户端**到同一输出目录，提交 `.wow-generator.json`，删除 9.x 生成器配置与脚本（[生成客户端](../typescript/generate)）。
4. **修复全部 `tsc` 错误：** 对照上表逐一改正，严禁用类型断言或 `any` 敷衍，随后跑通 lint 与应用测试。
5. **排查静默变更：** 全局搜索 9.x 错误码、`bodyType`、手写 `fetch` 中的旧路径、网关规则、CoSec 策略、遗漏的 `timeZone` / 旧 `zoneId`，以及对精确数值字符串的算术运算。
6. **在开发或预发环境端到端冒烟：** 验证带等待计划的命令、状态读取、列表/分页查询，以及领域拒绝的前端提示展示。

**JVM 调用方：** 使用 `wow-apiclient` 或 `CommandGateway` 的 Kotlin 调用方迁至 V10 的 `CommandClient` 与 `QueryApi`（[调用其他服务](../guide/calling-services)）；Java 调用方需改写为 Kotlin 并接入这两个客户端。
