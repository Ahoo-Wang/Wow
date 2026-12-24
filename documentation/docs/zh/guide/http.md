---
title: 提供和调用 HTTP API
description: 服务从 Manifest 提供的路由、调用方是谁、发送命令并选择等待多久、重试、流式结果，以及错误。
outline: deep
---

# 提供和调用 HTTP API

服务提供一个从它的 Manifest 推出的 HTTP API：每条命令一个路由、每个聚合的状态、快照查询和事件查询、服务的数据集，以及 Manifest 和它的 OpenAPI 文档。不需要写控制器。本页说明客户端怎样使用它：认证、发送命令、等待结果、安全地重试，以及读取错误。每个路由、请求头和字段，见 [HTTP API](../reference/http)。

## 路由 {#the-routes}

| 路由 | 提供 |
| --- | --- |
| `POST /<context>/<aggregate>/{id}/<command>` | 发往一个聚合的命令 |
| `POST /<context>/<aggregate>/<command>` | 由服务端分配聚合 ID 的创建命令；对 ID 即所有者 ID 的聚合，是发往调用方自己的聚合的任何命令 |
| `DELETE /<context>/<aggregate>/{id}`、`POST …/{id}/wow.lifecycle.<command>` | 生命周期命令；对 ID 即所有者 ID 的聚合，还有 `DELETE /<context>/<aggregate>` 和 `POST /<context>/<aggregate>/wow.lifecycle.<command>` |
| `GET /<context>/<aggregate>/{id}/state`、`…/state/trace` | 聚合的状态和历史（[读取状态](./reading-state)）；对 ID 即所有者 ID 的聚合，还有 `GET /<context>/<aggregate>/state` |
| `POST /<context>/<aggregate>/snapshot/query`、`…/events/query` | 查询模型（[查询快照](./queries)、[查询事件流](./event-queries)） |
| `POST /wow/dataset/<context>/<dataset>/query` | 服务的一个数据集 |
| `<METHOD> /<context>/<path>` | 服务路由（`@ServiceRoute`，[服务路由](./service-routes)）：函数的返回值以 JSON 返回；返回 `Unit` 的函数答以 `204 No Content`，返回可空值的函数在返回 `null` 时也如此，Manifest 将其标为 `responseOptional`，OpenAPI 文档在 `200` 旁列出 `204` |
| `GET /wow/manifest`、`GET /wow/openapi` | Manifest（需 `wow.http.manifest.enabled: true`，默认关闭），以及这些路由的 OpenAPI 3.1 文档 |

ID 即所有者 ID 的聚合，例如 eShop 的购物车，每个所有者一个：它不带 ID 的路由指调用方自己的聚合，没有路由会生成它的 ID（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。这些路由在公开端口上。内部端口为集群和其他服务提供服务，从不为客户端提供。内部命令（`@InternalCommand`，[只在内部受理的命令](./aggregates#keep-a-command-internal)）的路由只在内部端口上：公开端口把它们当作未知路径应答，公开端口的 OpenAPI 文档与生成的客户端都不含这条命令。

## 调用方是谁 {#who-the-caller-is}

每个路由都通过应用的 `CallerResolver` Bean 认证它的请求，把请求的凭据变成一个调用方：它的租户、所有者和空间、主体标识和属性。在开发 profile 中（`wow.dev-profiles` 中的某个 profile 生效），CoSec 关闭且应用没有自己的解析器时，宿主从请求头读取调用方，代替身份提供方：`Wow-User` 是主体标识，`Wow-Owner` 是它作用域的所有者，`Wow-Roles` 是它的角色（逗号分隔），`Wow-Tenant` 是它的租户（缺省为 `wow.tenant.default`），`Wow-App` 是它所在的应用（请求事实 `app_id`）。任何客户端都能设置这些请求头，所以不在这种 profile 中、又没有解析器的节点拒绝启动，不论它绑定什么地址：回环的 `wow.internal.host` 并不表示开发模式：

```bash
BUYER=(-H 'Wow-User: alice' -H 'Wow-Owner: alice')
EMPLOYEE=(-H 'Wow-User: erin' -H 'Wow-Roles: employee')
curl localhost:8083/eshop-ordering/order/order-1/state "${BUYER[@]}"
```

- 买家是**所有者级**调用方：它的作用域有所有者，所以只能接触它自己的聚合。
- 员工是**租户级**调用方：没有所有者，所以能接触它租户的每个聚合，由动作级授权决定它能做什么。
- 没有 `Wow-User` 的请求是默认租户的匿名调用方。返回 `null` 的解析器对应 `401 wow.auth.unauthenticated`。有意匿名的服务声明一个返回 `CallerResolver.ANONYMOUS` 的解析器 Bean。

有 `wow-cosec` 时，CoSec 的解析器从已认证的主体及其角色完成这件事（[保护部署](../operate/security#authenticate-callers)）。eShop 的服务在 CoSec 网关之后就是这样运行的：它们的 `cosec` profile 读取网关转发的身份（`wow.cosec.mode: gateway`），上面的开发请求头让开，员工是带 `employee` 角色的主体（`wow.cosec.tenant-level.roles`）。租户、所有者和空间来自调用方，从不来自路径或请求体（在 CoSec 宿主上，空间是 CoSec 从 `CoSec-Space-Id` 接受的那个），但 ID 就是所有者的聚合例外：没有所有者的调用方，由路径里的 ID 指明它的所有者（[谁指明 ID](./ownership#who-names-the-id)）；被允许跨作用域行事的调用方，在 `Wow-Scope` 中指明另一个作用域。

自定义的 Spring WebFlux `@RestController` 方法可以直接声明 `Caller` 参数（`caller: Caller`、`caller: Caller?` 或 `Optional<Caller>`）：宿主会通过同一个 `CallerResolver` Bean 解析调用方，并执行与公开端口一致的身份守卫规则；必需的 `Caller` 缺失时返回 `401 wow.auth.unauthenticated`，可选参数则传入 `null`（或 `Optional.empty()`）。公开端口的其他检查不作用于控制器：它的 `POST` 不带 JSON 类型也会被接受，内部端口的请求头也不会被拒绝（[跨站请求](../operate/security#cross-site-requests)）。自定义 `WebFilter` 与 WebFlux 集成也可以直接调用 `callerResolver.resolve(exchange)`，无需手动将 `ServerWebExchange` 包装成 `ServerRequest`。

## 发送命令 {#send-a-command}

```bash
curl -X POST localhost:8083/eshop-ordering/order/order-1/cancel-order \
  -H 'Content-Type: application/json' -H 'Wow-User: alice' -H 'Wow-Owner: alice' \
  -H 'Wow-Request-Id: 01JB2T6Q0Z' \
  -d '{"reason":"Ordered twice"}'
```

请求体是命令的 JSON。成功时以 `200` 返回命令的结果：它的 `status`（`succeeded`）、提交之后聚合的 `ref` 和 `version`，以及决定附加的 `results`。`If-Match: "n"` 只在聚合处于版本 `n` 时发送命令，否则返回 `412`。

## 选择等待多久 {#choose-how-long-to-wait}

默认情况下，命令在它的快照包含这次提交后才回答，所以紧接着的读取能看到它。`Wow-Wait` 以一条由跳组成的链要求另一个时点：

| `Wow-Wait` | 何时回答 |
| --- | --- |
| `accepted` | 命令通过了准入（`202`） |
| `committed` | 它的事件已追加 |
| `snapshot` | 它的快照包含这次提交（默认） |
| `committed > handled(OrderProcessSaga.onOrderAwaitingValidation) > committed(eshop-inventory)` | Saga 派生出它的命令，并且库存提交了这些命令 |

等待会跨服务跟随 Saga：在 Saga 的 `handled` 那一跳之后，后面的跳适用于它派生的命令。`Wow-Wait-Timeout` 限制等待的时长（默认 `10s`，最长 `wow.wait.max-timeout`）。模型见[等待结果](../concepts/waits)。

## 安全地重试 {#retry-safely}

给每条命令一个 `Wow-Request-Id`。用同一个 ID 重试，会被当作已经完成来回答，带上 `duplicate: true` 和原来的版本，绝不会决定两次。所以：

- `504 wow.wait.timeout`：命令**可能已经提交**。用同一个请求 ID 重试。Wow 的 Kotlin 客户端把这一次重试留给调用方，因为只有调用方知道是否还要再等；下面的 503 和 429，它会自己再次发送。
- `504 wow.command.decide-timeout`：命令的决策没有按时完成，命令**什么都没有提交**。用同一个请求 ID 重试；Wow 的 Kotlin 客户端把它留给调用方，因为挂起的决策会再次挂起。
- `503 wow.command.unknown`、`wow.storage.unavailable`、`wow.node.closing`：用同一个请求 ID 重试。
- `429 wow.command.busy`：在 `Retry-After` 之后重试。
- 网关自己的 5xx，其正文不是 Wow 的问题（Ingress、负载均衡器或 CDN 的页面），例如 500、502、504 或 524，或者带有网关自己的 `code`、却既没有每个 Wow 问题都带的 `retry`、也没有 `urn:wow:error:` 类型的 JSON：网关并不说明它背后的节点是否收下了命令，所以命令的结果未知。用同一个 `Wow-Request-Id` 再次发送是安全的，已经提交的命令会被当作重复请求来回答。Wow 的客户端把这一次重试留给调用方，和 `wow.wait.timeout` 一样；只有 503，Kotlin 客户端会自己再次发送。CoSec 自己的 5xx 和 429 问题同样不带 `retry`，无论由前面的网关回答，还是由服务自己回答（默认的 [`wow.cosec.problems: cosec`](../operate/security)）。Wow 的客户端按同样的方式读取，在任何路由之前的拒绝也不例外：当作要用同一个请求 ID 再次发送的回答，尽管什么都没有执行。
- 重试得到的答复在准入时就给出了：一次拒绝，它的 `result` 停在 `accepted`，无论状态码是什么；或者没有 `result` 的答复，如 401、无法解析的请求体、网关自己的 4xx。要求用同一个请求 ID 再发的答复也一样：`429 wow.command.busy`、`503 wow.storage.unavailable` 说这一次什么都没有提交，`504 wow.wait.timeout`、`503 wow.command.unknown` 说这一次也未知。它们对前一次尝试什么也没说，结果未知的命令仍然未知。停在 `accepted` 的 `wow.command.invalid` 也一样，尽管服务在这样回答之前会先查请求 ID（转给对端上下文的命令与分片定时作业除外）：已经提交、如今通不过校验的命令，会作为重复被答复；但前一次尝试可能还在执行。保留它的请求 ID，直到答复来自命令处理之处，也就是 `result` 停在 `committed`、又不要求用同一个请求 ID 再发（403 也算），或者是 `409 wow.command.request-voided`。有两种这样的结果说明命令已经执行，或以后还会执行，绝不要换新 ID 再发：`wow.subscription.parked`，以及 `commandId` 不等于 `correlationId` 的结果（[失败的是命令之后的一步](./calling-services#when-what-failed-came-after-the-command)）。以你不认识的 `wow.` 错误码报的失败，或者状态、阶段、格式是你不认识的结果（来自更新的服务），也什么都不了结。还有一种可能遮住一次提交：在访问策略下，调用方的声明此后变了、不该再知道它时，得到的是 `wow.aggregate.not-found`。这时 Wow 的 Kotlin 客户端以前一次尝试的问题失败；在 TypeScript 中，[`mayHaveCommitted(error)`](../typescript/commands#when-a-command-fails) 说明结果何时未知，`settlesCommand(error)` 说明它的 ID 何时用完了。
- 拒绝（带领域错误码的 `4xx`）：不要重试；同一个请求会再次被拒绝。等待越过了提交时，先看 `result`：[被拒绝的可能是命令之后的一步](./calling-services#when-what-failed-came-after-the-command)，这时命令已经提交。

请求 ID 标识的是这次请求：修改后的命令请使用新的请求 ID 发送。服务端只按命令类型识别复用的请求 ID，不比较命令体，因此同一命令类型沿用同一请求 ID 重试时，无论命令体是什么，都以第一次的结果回答；同一请求 ID 用于另一种命令类型或同类型的另一个聚合时会被拒绝（`409 wow.command.request-id-reused`；MongoDB 上限于同一分区）。`CommandTransformer` 接手的命令按请求指明的命令类型与聚合识别：两个都没有指明聚合的请求沿用同一 ID 就是同一个请求，即使命令体里写的目标不同，第二个也以重复回答，而不是 `409`（[在转换器中拒绝](./rejections#reject-in-a-transformer)）。

不带 ID 发送的创建命令会得到一个 ID；用同一个请求 ID 重试，得到的是同一个 ID。

## 流式获取结果 {#stream-the-outcome}

带 `Accept: text/event-stream` 时，命令每到达一跳就以一个服务端推送事件回答，事件以这一跳的阶段命名，数据是这一跳的结果，直到等待结束。客户端不用轮询就能显示进度：已接收、已提交，然后是链经过的每个服务，只要列出想看到的跳（`Wow-Wait: accepted > committed > …`）。命令被接受后流即以 `200` 回答，流运行期间每 15 秒写一条 `: keep-alive` 注释，最后一个结果之后以一个 `end` 事件结束，表示流是完整的。没有 `end` 就结束的流，命令的结果未知：用同一个请求 ID 重试。Wow 的客户端读取结果直到 `end`，把这样的流作为 `wow.command.unknown` 失败。重试的流，最后一个结果也是对重试的答复，按上面的规则判断：停在 `accepted` 的拒绝，或以要求用同一个请求再发的错误码失败，都让前一次尝试仍然未知。前一次尝试若是 Kotlin 客户端自己在流开始之前发出的，它的 `stream` 不发出这个结果，而以前一次尝试的问题失败；只有结果说这一次也未知时（`wow.wait.timeout`、`wow.command.unknown`）才照常发出；你的代码此前用同一个请求 ID 发过的，它无从知道。`Accept` 按质量值权衡：明确写出 `text/event-stream`、质量大于零且不低于 `application/json` 时才回答事件流；只有通配符时回答 JSON；`q=0` 拒绝该类型；路由能回答的每种类型都被拒绝时回答 406。

快照 `list` 以同样的方式流式返回它的行，可以用 `Last-Event-ID` 续读（[查询快照](./queries#over-http)）。

## 读取错误 {#read-an-error}

每个错误都是一个 RFC 9457 problem，即 `application/problem+json`：它的 `type` 是 `urn:wow:error:<code>`，`code` 和 `status` 重复给出错误码和状态，`violations` 逐个字段列出请求违反了什么，命令的 problem 还在 `result` 下带着它完整的结果。客户端依据 `code` 分支。领域错误码的状态是它的 `@ErrorCode(status)`（[拒绝与错误码](./rejections)）；框架的错误码见[错误码](../reference/error-codes)。在应用自己的路由上，读不出的请求是 `wow.request.malformed`，它的 violation 指出参数、请求体的 Jackson 成员路径（如 `orderItems[0].deliveryTime.deliveryCycle.end`，Map 条目用 `{key}`），或在没有可用成员路径时（例如 JSON 语法损坏）回退为 `body`；`@Valid` 或方法约束不满足的请求是 `wow.request.invalid`，violations 与命令的形状相同；没有路由、方法或媒体类型不被支持，则是只有状态的 problem（[HTTP API](../reference/http#application-routes)）。应用自己的失败（例如调用另一个系统失败），如果它的某个 problem 映射器认识，就用应用的错误码回答（[HTTP API](../reference/http#mapped-failures)），否则回答为不说明原因的 500。

## 生成的客户端 {#generated-clients}

客户端很少手写这些请求：TypeScript 客户端从 Manifest 生成，Kotlin 服务之间通过类型化的命令客户端互相调用（[调用其他服务](./calling-services)）。
