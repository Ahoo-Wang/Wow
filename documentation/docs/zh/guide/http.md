---
title: 提供和调用 HTTP API
description: 服务从 Manifest 提供的路由、调用方身份、发送命令与选择等待时机、安全重试、流式结果及错误格式。
outline: deep
---

# 提供和调用 HTTP API

无需手写控制器、DTO 映射或 OpenAPI 文档：Wow 直接从服务的 Manifest 派生出完整的 HTTP API——涵盖命令路由、状态读取、快照与事件查询、数据集、服务路由以及 OpenAPI 3.1 文档，并开箱自带调用方认证、跨服务因果等待、幂等重试、SSE 进度流与 RFC 9457 错误响应。本页介绍线上 HTTP 调用行为；Kotlin 服务间强类型调用见[调用其他服务](./calling-services)，完整的路由、请求头与字段定义见 [HTTP API 参考](../reference/http)。

## 路由 {#the-routes}

| 路由 | 提供能力 |
| --- | --- |
| `POST /<context>/<aggregate>/{id}/<command>` | 向指定聚合发送命令 |
| `POST /<context>/<aggregate>/<command>` | 由服务端分配聚合 ID 的创建命令；对于以所有者 ID 为聚合 ID 的聚合，指向调用方自身聚合的任意命令 |
| `DELETE /<context>/<aggregate>/{id}`、`POST …/{id}/wow.lifecycle.<command>` | 生命周期命令；对于以所有者 ID 为聚合 ID 的聚合，同时提供 `DELETE /<context>/<aggregate>` 与 `POST /<context>/<aggregate>/wow.lifecycle.<command>` |
| `GET /<context>/<aggregate>/{id}/state`、`…/state/trace` | 聚合状态与提交历史（[读取状态](./reading-state)）；对于以所有者 ID 为聚合 ID 的聚合，同时提供 `GET /<context>/<aggregate>/state` |
| `POST /<context>/<aggregate>/snapshot/query`、`…/events/query` | 快照与事件流查询模型（[查询快照](./queries)、[查询事件流](./event-queries)） |
| `POST /wow/dataset/<context>/<dataset>/query` | 服务发布的数据集查询（[从服务发布数据集](./datasets)） |
| `<METHOD> /<context>/<path>` | 服务路由（`@ServiceRoute`，[服务路由](./service-routes)）：返回 JSON（`200`）；返回 `Unit` 或可空类型返回 `null` 时返回 `204 No Content`（Manifest 标记为 `responseOptional`，OpenAPI 在 `200` 旁列出 `204`） |
| `GET /wow/manifest`、`GET /wow/openapi` | 服务 Manifest（需开启 `wow.http.manifest.enabled: true`，默认关闭）与 OpenAPI 3.1 文档 |

- **以所有者 ID 为聚合 ID 的聚合：** 例如 eShop 的购物车，每个所有者仅有一个实例。不带 ID 的路由直接指向调用方自己的聚合，服务端不会为其生成 ID（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。
- **公开端口与内部端口：** 客户端流量走公开端口；内部端口仅供集群协作与内部服务间调用。标记 `@InternalCommand` 的内部命令（[仅限内部受理的命令](./aggregates#keep-a-command-internal)）仅挂载在内部端口——公开端口对其返回 `404`，且 OpenAPI 文档与生成的客户端均不包含该命令。

## 调用方是谁 {#who-the-caller-is}

每个路由都会通过应用的 `CallerResolver` Bean 认证请求，将凭据解析为 `Caller`（包含租户、所有者、空间、主体标识与属性）。

- **开发期请求头（仅限开发 profile）：** 当 `wow.dev-profiles` 中的某个 profile 生效、CoSec 关闭且应用未声明自定义 `CallerResolver` Bean 时，宿主会从请求头读取调用方身份：`Wow-User`（主体标识）、`Wow-Owner`（作用域所有者）、`Wow-Roles`（逗号分隔的角色列表）、`Wow-Tenant`（租户，缺省为 `wow.tenant.default`）以及 `Wow-App`（请求事实 `app_id`）。由于任意客户端都可伪造这些请求头，只要不在开发 profile 中且未提供解析器，节点就会拒绝启动——即使 `wow.internal.host` 绑定在回环地址也不例外；在请求不由 CoSec 决定时，节点同样要求服务说明命令、读取与 `@ServiceRoute` 路由各自由谁授权（[说明由谁授权](../operate/security#say-who-authorizes)）：

```bash
BUYER=(-H 'Wow-User: alice' -H 'Wow-Owner: alice')
EMPLOYEE=(-H 'Wow-User: erin' -H 'Wow-Roles: employee')
curl localhost:8083/eshop-ordering/order/order-1/state "${BUYER[@]}"
```

- **调用方级别：**
  - **所有者级**（如买家）：作用域带有所有者，只能访问自己的聚合。
  - **租户级**（如员工）：作用域无所有者，且解析器给出 `tenantLevel = true`，可访问所属租户内的所有聚合，具体操作由动作级授权控制。开发请求头对没有 `Wow-Owner` 的具名用户给出这一说明。
  - **两者都不是**（如匿名调用方）：作用域无所有者，解析器也没有这样说明，只够得着不记录所有者的聚合。
  - **匿名调用方：** 未携带 `Wow-User` 的请求会被映射为默认租户的匿名调用方。若解析器返回 `null`，服务端返回 `401 wow.auth.unauthenticated`；有意对外公开的匿名服务可声明返回 `CallerResolver.ANONYMOUS` 的解析器 Bean。
- **生产环境集成 CoSec：** 引入 `wow-cosec` 后，CoSec 解析器会从已认证的主体和角色构建调用方（[保护部署](../operate/security#authenticate-callers)）。例如 eShop 在 `cosec` profile 下以网关模式运行（`wow.cosec.mode: gateway`），读取网关转发的身份并禁用开发请求头，持有 `employee` 角色的主体（`wow.cosec.tenant-level.roles`）即成为租户级调用方。租户、所有者和空间始终取自调用方（在 CoSec 宿主上，空间取自 CoSec 采信的 `CoSec-Space-Id`），绝不取自路径或请求体——仅有两种例外：对以所有者 ID 为聚合 ID 的聚合，租户级调用方可通过路径 ID 指定目标所有者（[谁指明 ID](./ownership#who-names-the-id)）；拥有跨作用域权限的调用方可通过 `Wow-Scope` 指定目标作用域。
- **自定义 WebFlux 控制器、过滤器与路由：** 自定义 `@RestController` 方法可直接声明 `caller: Caller`、`caller: Caller?` 或 `Optional<Caller>` 参数；自定义 `WebFilter` 与函数式路由（`coRouter`）应注入宿主提供的 `PublicCallers` Bean，调用 `publicCallers.callerOf(exchange)` / `publicCallers.callerOrNull(exchange)` 或 `publicCallers.callerOf(request)`。三者共用同一套实现：通过宿主的 `CallerResolver`（含装饰器）解析身份，并执行与 Wow 路由一致的公开端口身份守卫（缺少有效凭据时返回 `401 wow.auth.unauthenticated`，可选参数与 `callerOrNull` 返回 `null` / `Optional.empty()`；服务身份、保留前缀主体、非 `(platform)` 租户持有平台角色或空间头不匹配均返回 `403 wow.auth.forbidden`），在 `GlobalErrors`（`wow.http.global-errors.enabled`，默认开启）下按 RFC 9457 `application/problem+json` 输出。应用代码不要直接调用 `CallerResolver.resolve`。公开端口的其他检查不作用于自定义路由（例如接受非 JSON 的 `POST`，也不会拦截内部端口请求头，见[跨站请求](../operate/security#cross-site-requests)）。

## 发送命令 {#send-a-command}

```bash
curl -X POST localhost:8083/eshop-ordering/order/order-1/cancel-order \
  -H 'Content-Type: application/json' -H 'Wow-User: alice' -H 'Wow-Owner: alice' \
  -H 'Wow-Request-Id: 01JB2T6Q0Z' \
  -d '{"reason":"Ordered twice"}'
```

请求体为命令的 JSON 数据。执行成功返回 `200` 及命令结果，包含 `status`（`succeeded`）、提交后的聚合 `ref` 与 `version`，以及决定附加的 `results`。携带 `If-Match: "n"` 可启用乐观锁控制：若聚合当前版本不是 `n`，服务端返回 `412`。

## 选择等待多久 {#choose-how-long-to-wait}

默认情况下，命令会等到快照包含本次提交后才返回，开箱即得“写后即可查”体验。可通过 `Wow-Wait` 指定由多个跳（hop）组成的等待链：

| `Wow-Wait` | 返回时机 |
| --- | --- |
| `accepted` | 命令通过准入检查（返回 `202`） |
| `committed` | 事件已追加到事件日志 |
| `snapshot` | 快照已更新至本次提交（默认） |
| `committed > handled(OrderProcessSaga.onOrderAwaitingValidation) > committed(eshop-inventory)` | Saga 已派生下游命令，且库存服务已提交这些命令 |

等待链可沿 Saga 跨服务追踪：在 Saga 的 `handled` 跳之后，后续各跳自动作用于它派生的命令。`Wow-Wait-Timeout` 用于限定等待上限（默认 `10s`，最高不超过 `wow.wait.max-timeout`）。完整模型见[等待结果](../concepts/waits)。

## 安全地重试 {#retry-safely}

为每条命令分配唯一的 `Wow-Request-Id`（请使用两端不含空格的可打印 ASCII `0x20..0x7E`，最多 256 个字符，且不以 `wow:` 开头）。使用同一请求 ID 重试具备幂等性：若命令已提交，服务端直接返回原始结果并标记 `duplicate: true` 及原版本号，绝不会重复决定。

| 响应 | 含义与处理方式 |
| --- | --- |
| `504 wow.wait.timeout` | 命令**可能已经提交**。使用同一 `Wow-Request-Id` 重试。（Wow 的 Kotlin 客户端将此次重试交由调用方决定。） |
| `504 wow.command.decide-timeout` | 决定超时且**未提交任何数据**。使用同一 `Wow-Request-Id` 重试（Kotlin 客户端交由调用方决定）。 |
| `503 wow.command.unknown`、`wow.storage.unavailable`、`wow.node.closing` | 瞬态故障。使用同一 `Wow-Request-Id` 重试（Kotlin 客户端会自动重试）。 |
| `429 wow.command.busy` | 节点背压限流。等待 `Retry-After` 后使用同一 `Wow-Request-Id` 重试（Kotlin 客户端会自动重试）。 |
| 网关 5xx / CoSec 5xx 或 429（无 `retry` 且无 `urn:wow:error:`） | 结果未知（包括非 Wow 返回的 500/502/504/524 页面，以及默认 [`wow.cosec.problems: cosec`](../operate/security) 下的 CoSec 错误）。可安全使用同一 `Wow-Request-Id` 重试（Kotlin 客户端仅自动重试 503）。 |
| 带领域错误码的 `4xx` | 业务拒绝——不要原样重试。若等待链跨越了提交阶段，请先检查 `result`：[被拒绝的可能是下游步骤](./calling-services#when-what-failed-came-after-the-command)。 |

核心幂等规则：

- **在结果尘埃落定前，始终沿用原 `Wow-Request-Id`：** 准入阶段拒绝（`result` 停在 `accepted`，或无 `result` 的 `401`/网关 `4xx`）、可重试故障（`429`/`503`/`504`）、无法识别的 `wow.` 错误码，以及无法读取或更新版本的 JSON 对象 `result`（会使 `mayHaveCommitted` 为 `true`），都无法判定先前未知尝试的最终状态。请继续保留原 `Wow-Request-Id`，直到收到来自命令处理阶段的明确答复（`result` 处于 `committed` 且未要求 `same-request`，或返回 `409 wow.command.request-voided`——即便伴随不可读 `result` 也可单独结案）。遇到 `wow.subscription.parked` 或下游失败（`commandId != correlationId`）时，切勿更换新 ID 重发。在 TypeScript 中可使用 [`mayHaveCommitted(error)` 与 `settlesCommand(error)`](../typescript/commands#when-a-command-fails) 进行判断。完整的重试定论矩阵与准入查重细节（含校验器查重及访问策略导致的 `wow.aggregate.not-found` 边界情况）见[重试与幂等性](../reference/retry-and-idempotency)。
- **一个逻辑命令对应一个请求 ID：** 修改命令内容后必须更换新的请求 ID。服务端仅按命令类型识别复用的请求 ID，不会比对请求体——将同一 ID 用于不同已知命令类型或同类型的其他聚合，会被拒绝并返回 `409 wow.command.request-id-reused`（在 MongoDB 上限于同一分区内；滚动升级 `@Alias` 改名期间若任一侧命令名未知且不同，则返回 `503 wow.command.unknown`）。由 `CommandTransformer` 接收的命令则按命令类型与请求中指定的聚合识别：两条均未指定聚合的请求在同一 ID 下视为同一请求，即使请求体指向不同目标，第二次也会作为重复请求返回而非 `409`（[在转换器中拒绝](./rejections#reject-in-a-transformer)）。
- **无 ID 创建命令的重试：** 不指定聚合 ID 发送创建命令时，服务端会自动分配 ID；使用同一 `Wow-Request-Id` 重试会返回完全相同的聚合 ID。

## 流式获取结果 {#stream-the-outcome}

发送 `Accept: text/event-stream` 后，服务端会以 SSE（Server-Sent Events）方式在每个等待阶段推送一条事件（事件名为阶段名，数据为该跳结果的 JSON），无需轮询即可实时展示跨服务进度（`Wow-Wait: accepted > committed > …`）：

- **流生命周期：** 命令通过准入后立即返回 `200`，流运行期间每 15 秒发送一条 `: keep-alive` 心跳注释，最终结果之后发送 `end` 事件标志流完整结束。若流在未收到 `end` 时断开，则命令结果未知——请使用同一 `Wow-Request-Id` 重试（Wow 客户端会将其报告为 `wow.command.unknown`）。
- **流式重试定论：** 重试流的最后一个结果遵循与普通重试相同的定论规则（见[重试与幂等性](../reference/retry-and-idempotency)）。若先前的未知尝试是由 Kotlin 客户端自身在开流前发出的，其 `stream` 会直接以先前尝试的问题失败，而不会发出仅停留在准入阶段的拒绝结果（若本次结果同样未知，如 `wow.wait.timeout` 或 `wow.command.unknown`，则照常发出）。
- **内容协商：** `Accept` 按质量值（`q`）协商：仅当显式声明 `text/event-stream` 且质量值大于 0 且不低于 `application/json` 时返回事件流；仅通配符 `*/*` 时返回 JSON；`q=0` 表示拒绝对应媒体类型；若所有支持的媒体类型均被拒绝，则返回 `406`。

快照 `list` 查询支持同样的 SSE 流式返回，并可通过 `Last-Event-ID` 断点续读（[查询快照](./queries#over-http)）。

## 读取错误 {#read-an-error}

所有错误均以 RFC 9457 Problem（`application/problem+json`）格式返回：

- **标准字段：** `type` 为 `urn:wow:error:<code>`，`code` 与 `status` 给出错误码和 HTTP 状态码，`violations` 按字段列出校验违规项，命令错误还会在 `result` 中附带完整命令结果。客户端应始终依据 `code` 分支处理，切勿解析面向人类的消息文本。
- **状态码映射：** 领域拒绝使用 `@ErrorCode(status)` 声明的状态码（[拒绝与错误码](./rejections)）；框架内置错误码见[错误码参考](../reference/error-codes)。
- **应用自定义路由：** 无法解析的请求返回 `wow.request.malformed`（`violations` 标明参数名、Jackson 成员路径如 `orderItems[0].deliveryTime.deliveryCycle.end` 且 Map 条目记为 `{key}`，JSON 语法损坏等无可用路径时回退为 `body`）；未通过 `@Valid` 或方法约束的请求返回 `wow.request.invalid`；未知路由、不支持的方法或媒体类型返回仅含状态码的 Problem（[HTTP API](../reference/http#application-routes)）。应用自身抛出的异常若命中 Problem 映射器则返回对应应用错误码（[HTTP API](../reference/http#mapped-failures)），否则返回不暴露内部原因的 `500`。

## 生成的客户端 {#generated-clients}

实际开发中很少需要手写这些 HTTP 请求：前端可通过 `wow-generator` 直接从 Manifest 生成强类型 TypeScript 客户端，Kotlin 服务之间则通过类型化的 `CommandClient` 互相调用（[调用其他服务](./calling-services)）。
