---
title: 调用其他服务
description: 使用强类型 CommandClient 向任意上下文发送命令（进程内、命令主题或 HTTP）；配置对端、service 与 user 模式，以及按名称调用命令。
outline: deep
---

# 调用其他服务

在 Wow 服务内部，服务路由、自定义控制器和后台任务使用宿主提供的强类型 `CommandClient`，即可用完全相同的 Kotlin API 向任意聚合发送命令——无论目标聚合位于本服务进程内、对端 Kafka 命令主题之后还是 HTTP 远端。客户端直接根据本服务模型和类路径上的对端 `*-api` 契约自动路由，无需手写 URL 或序列化胶水。（在 Saga 中请改用声明式派生命令：[编写 Saga](./sagas)；从非 Wow 应用接入见[从其他服务调用 Wow](./calling-from-other-services)。）

## 发送命令 {#send-a-command}

注入宿主提供的 `CommandClient` Bean，用 `of(caller)` 指定调用方（在服务路由中应使用 `call.commands` 以继承路由的作用域，见[服务路由](./service-routes)），然后连同聚合 ID 发送命令对象：

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#send -->

```kotlin
val ref = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "client-alice-1")
val submitted = basket.bean<CommandClient>().of(alice).wait(SubmitOrder(items), "client-alice-1")
submitted.ref.assert().isEqualTo(ref)
```

无需指定路径或聚合类型名：客户端会根据命令类自动从本服务模型和类路径契约中解析目标聚合类型。创建命令可省略 ID，由服务端自动分配。

| 调用方式 | 返回时机 |
| --- | --- |
| `send(command, id)` | 命令通过准入后返回（发往对端时：经命令主题确认收到后，或 `service` 模式经 HTTP 提交后） |
| `wait(command, id)` | 按等待计划返回。未指定计划时，进程内与 `user` 模式 HTTP 默认等待 `snapshot`，对端命令主题与 `service` 模式 HTTP 默认等待 `committed`（[等待能跟到哪里](#how-far-a-wait-goes)） |
| `stream(command, id)` | 返回包含每一跳结果的 `Flow`（最后一项与 `wait` 结果一致）；收集该 `Flow` 时才触发发送。`service` 模式经 HTTP 时仅发出提交那一条结果 |

相关扩展函数从 `me.ahoo.wow.api.client` 导入（如 `import me.ahoo.wow.api.client.wait`）。请求定制能力如下：

- **按 `id` 或 `ref` 寻址：** 传入聚合 `id` 或 `to = ref`（携带类型、可选 ID 与租户）。两者为独立重载，同时传入无法通过编译。
- **请求配置块：** 每个调用都支持 `CommandRequest.Builder` 配置块，例如 `wait(command, id) { wait(WaitPlan.COMMITTED); requestId(key) }`，可设置 `to(ref)`、`type`（如 `DeleteAggregate` 这类通用生命周期命令必须指明）、`wait` 计划与 `timeout`、幂等 `requestId`（未设时自动生成；经 HTTP 发送时 Kotlin 客户端要求两端不含空格的可打印 ASCII `0x20..0x7E`，否则发送前即以 `CommandRejectedException` / `wow.command.malformed` 拒绝；进程内与命令主题在准入限制内也接受 ASCII 之外的文本——最多 256 个字符、不含孤立 UTF-16 代理项、不以 `wow:` 开头，而 Saga 业务键接受任意非空文本）、乐观锁 `expectedVersion`，以及跨作用域目标 `targetScope`（`TargetScope.of(tenant, scope)`）或 `targetTenant`。未显式指定时沿用调用方自身的租户与作用域（仅指定 `targetTenant` 时，进程内与 HTTP 均在目标租户下保留调用方原作用域）。
- **预构建请求：** 可通过 `command.toCommandRequest(id) { … }`（`import me.ahoo.wow.api.client.toCommandRequest`）或 `CommandRequest.builder(command)` 预先构造请求并直接传入（对已构造的 `CommandRequest` 再附加配置块会报错）。
- **强制可追责调用方：** 命令没有受信任免鉴权模式。未调用 `of(caller)` 时客户端以匿名调用方发送；系统任务应显式传入自身服务调用方。

## 返回什么 {#what-comes-back}

`send` 和 `wait` 仅在成功时返回结果；任何业务拒绝或技术故障都会抛出异常：

| 异常类型 | 触发场景 | 重试策略 |
| --- | --- | --- |
| `CommandRejectedException` | 聚合拒绝或准入拒绝（命令未知、格式错误、校验失败或无权操作）。提供 `code`、`error` 与字段 `violations` | 不可原样重试。请确认是否[失败发生在命令之后的下游步骤](#when-what-failed-came-after-the-command) |
| `WowProblemException` | 技术故障（节点繁忙或关闭、存储/Broker 不可用、等待超时等）。提供 `code`、`status` 及对端校验 `violations`（如 `wow.request.invalid`） | 按 `retry` 与 `retryAfter` 指示处理（`SAME_REQUEST`、`NEW_REQUEST` 或 `NONE`） |

- **重试与结果定论：** 需同时结合异常类型与 `retry` 字段判断。`SAME_REQUEST`（如 `wow.command.unknown`、`wow.wait.timeout`）表示命令可能已提交——自行重试前务必显式指定 `requestId` 并持续沿用，直到收到命令处理阶段的定论（`COMMITTED` 且 `retry != SAME_REQUEST`，或 `wow.command.request-voided`）；`NEW_REQUEST` 未提交任何状态；`NONE`（如 `wow.command.failed`）重试仍会同样失败。修改命令体后必须更换新 `requestId`；若 HTTP 异常携带的 `requestId` 以 `wow:` 开头（由服务路由或决定函数自动派生），请沿用外层路由或决定自身的 `Wow-Request-Id` 整体重试，切勿将该派生 ID 直接发往对端（[服务路由](./service-routes#parameters)、[重试与幂等性](../reference/retry-and-idempotency)）。
- **命令主题上的对端拒绝：** 经对端 Kafka 命令主题发送的命令在 `send` 返回 `ACCEPTED` 后才异步决定。仅对端能作出的拒绝可在 `wait(COMMITTED)` 期间收到（但若对端关闭 `wow.kafka.command-intake.enabled` 仅运行台账摄入，命令会被跳过且不发回执与信号，导致 `wait` 超时）。无论是否有等待方，对端都会按聚合与错误码递增 `wow.command.refusals` 指标（[可观测性](../operate/observability)）并记录 `WARN` 日志。若对端授权器发生瞬态故障，命令会被保留并重试，持续失败后停放至失败台账（[主题上的命令](../reference/protocols#commands-on-a-topic)）。
- **流式结果：** `stream` 会发出每一跳结果，无论成功与否；仅当该客户端先前的尝试结果未知且本次重试返回“未提交任何数据”的尝试级失败时，`stream` 会以先前尝试的问题失败。按错误码捕获拒绝的示例见[拒绝与错误码](./rejections#what-the-caller-receives)。

### 失败的是命令之后的一步 {#when-what-failed-came-after-the-command}

等待会在首个失败跳处终止，因此上述两类异常都可能反映原命令提交**之后**的失败。通过检查异常的 `result` 即可区分：

- **命令本身失败或被拒：** `hop.stage` 为 `ACCEPTED` 或 `COMMITTED`，且 `commandId == correlationId`。
- **命令已提交：** `hop.stage` 为 `HANDLED`，或 `commandId != correlationId`（表示 Saga 派生的下游命令）。此时失败的是下游处理函数或派生命令。
- **`wow.subscription.parked` 从不代表命令被拒：** 在 `HANDLED` 阶段意味着命令已提交但下游订阅已停放；在 `COMMITTED` 阶段意味着命令被同一聚合上更早的停放命令阻塞，待前者重试或跳过后会继续执行。

后两种情况下切勿更换新 `requestId` 重发（否则会导致重复执行）。沿用原 `requestId` 重发是安全的——经 HTTP 发送时异常的 `requestId` 即为该 ID，其余场景请自行保存，因为派生命令的结果里记录的是派生命令自身的 ID。

## 每条命令发往哪里 {#where-each-command-goes}

| 目标聚合位置 | `CommandClient` 采用的传输方式 |
| --- | --- |
| 本服务内部 | 进程内直调（零序列化开销） |
| 对端上下文（默认） | 发往对端 Kafka 命令主题 `wow.<context>.commands`；主题确认收到后 `send` 即返回 |
| `wow.peers` 中配置的对端 | 经 HTTP 调用对端服务 |

客户端通过类路径上的 `*-api` 契约自动识别对端——应用只需引入对端的 `*-api` 依赖即可。

命令与读取分开路由。`CommandClient` 默认把发给对端的命令写入其 Kafka 命令主题，除非 `wow.peers` 列出了该对端。`QueryApi` 则经 HTTP 读取类路径上带有 `*-api` 契约的每个对端，无需 `wow.peers` 条目；`wow.peers.<context>` 仅用于覆盖模式、URL 或超时。为读取添加的条目，也会让发给该对端的命令改走 HTTP。

### 等待能跟到哪里 {#how-far-a-wait-goes}

| 传输方式 | 未指定计划时的默认返回点 | 允许指定的等待计划 |
| --- | --- | --- |
| 进程内 | `snapshot`（未启用快照时为 `committed`） | 任意阶段及跨服务等待链 |
| 对端命令主题 | 对端 `committed` | `accepted`、`committed` |
| HTTP（`service` 模式，默认） | 对端 `committed` | `accepted`、`committed`（均在提交后返回） |
| HTTP（`user` 模式） | `snapshot`（未启用快照时为 `committed`） | 任意阶段及跨服务等待链 |

若通过命令主题或 `service` 模式 HTTP 请求超出能力范围的阶段（如 `snapshot`、`queryable`、`handled(…)` 或跨上下文跳），客户端会在发送前直接拒绝：`wait` 抛出 `CommandRejectedException`（`wow.wait.invalid`），`stream` 发出该拒绝结果。对于在 `committed` 返回的对端命令，可通过 `state(id, minVersion)` 实现写后即可查（[写后即可查](./reading-state#read-your-own-write)）；列表查询则在对端写入快照后可见。

## 配置经 HTTP 访问的对端 {#configure-a-peer-over-http}

读取对端，以及向 `wow.peers.<context>` 下配置的对端发送命令，均经 HTTP 进行，支持两种模式（由 `wow.peer.mode` 或对端专属 `mode` 指定）。服务发现只查找内部端口，因此 `user` 模式的对端必须配置 `public-url`：

| 模式 | 目标端口与地址 | 调用身份 | 等待范围 |
| --- | --- | --- | --- |
| `service`（默认） | 内部端口（`url`） | 本服务自身（`Wow-Service`），代表指定调用方行事 | 止于 `committed`（更远阶段被拒） |
| `user` | 公开端口（`public-url`） | 终端用户，透传当前请求的认证头（`wow.peer.forwarded-headers`，默认 `Authorization`、`Wow-Space`，在[网关信任模式](../operate/security#run-services-in-gateway-mode)下包含 `CoSec-Identity`） | 完整等待链 |

在 `service` 模式下，客户端通过 `Wow-Service` 请求头声明本服务名（`wow.service`）。内部端口仅对平台内 Pod 开放，对端会采信该身份并按其 `wow.callers` 白名单校验权限。Saga 的同步调用同样走该 `url`。仅 `service` 模式可调用对端的内部命令（`@InternalCommand`，[仅限内部受理的命令](./aggregates#keep-a-command-internal)）；`user` 模式访问公开路由会返回 `404`。例如 eShop 购物车服务按如下方式调用订单服务的内部端口：

<!-- sample: examples/eshop/basket/basket-server/src/main/resources/application.yaml#calls -->

```yaml
# The checkout saga submits the order to the ordering service synchronously, through its command
# gateway on its internal port (wow.internal.port there; its public port refuses a call), naming this service
# (Wow-Service), which the ordering service lists the commands of (wow.callers there).
peers:
  eshop-ordering:
    url: http://127.0.0.1:9093
```

关键的对端配置与授权规则：

- **`service` 模式下的调用方透传与授权：** 客户端通过 `Wow-Call`（[线上协议](../reference/protocols#wow-call)）声明代为发送的调用方信息（租户、所有者、空间、主体、应用、跨作用域权限）及显式目标（`targetScope`、`QueryApi.of(caller, target)` 或 `Wow-Scope`）。对端按自身规则校验作用域、固定租户、`(platform)` 及框架保留主体（`service:`、`system:`），记录该调用方但不带因果链，并沿用公开端口拒绝规则（无授权器认领的运维命令返回 `403`、内部命令返回 `404`、调用方自填 `wow:` 命名空间请求 ID 返回 `400`）。由于 `Wow-Call` 不携带角色和扩展属性，依赖角色的访问策略不会匹配，CoSec 的 `CommandAuthorizer` 也会拒绝这类调用（默认关闭 `wow.cosec.authorizer.enabled` 时，调用不经过 CoSec 边缘过滤器，对端改由准入规则、`wow.callers`、自定义 `CommandAuthorizer` 含 `CommandAuthorizer.operational`、内核守卫与访问策略裁决）。若对端必须按调用方角色或 CoSec 逐动作鉴权，请改用 `user` 模式转发调用方凭据，或在对端实现自定义 `CommandAuthorizer`。
- **受信任的服务调用与普通请求：** 仅有两类调用保留在根租户与作用域内的受信任派生命令语义：Saga 的同步调用，以及显式以本服务名（`wow.service` 或 `spring.application.name`）调用的 `commands.of(Caller.ofService(name))`。其余所有调用——其他服务身份、传入的普通调用方或未指定调用方的 `commands`（匿名）——均按公开端口请求处理（匿名调用方处于默认租户、无主体/所有者/空间，在默认或非 `(platform)` 固定租户中，对不记录所有者的聚合，除非被访问策略拒绝否则放行，在未保留目标或 `(platform)` 返回 `403`，受策略限制时返回 `404 wow.aggregate.not-found` 或 `403`）。`@InternalCommand` 仅允许以本服务自身身份发送，否则客户端在发送前直接拒绝。在 `user` 模式下，目标作用域通过 `Wow-Scope` 传递；决定函数自动派生的 `wow:` 请求 ID（[决定函数里的远程调用](./rejections#remote-calls-in-a-decide-function)）无法通过公开端口，会被 `user` 模式客户端在发送前拒绝——此时请传入确定的业务 `requestId` 或改用 `service` 模式。
- **已认证的服务根身份：** 对端仅将内部端口上通过 `Wow-Service` 认证的 `service:<名称>`（取自 `wow.service` 或 `spring.application.name`，与 Manifest 名称无关）视为调用方服务自身。订阅处理函数与 `context.queries.revealed()` 均以此身份在当前提交所属租户内读取对端。
- **对端条目命名与环境变量绑定：** YAML 中应按上下文原名书写键（如 `eshop-ordering`）。由于 Spring 宽松绑定会忽略连字符且环境变量无法书写连字符（`WOW_PEERS_ESHOPORDERING_URL` 会绑定为 `eshopordering`），若未知对端键经宽松归一化后命中某个已知上下文，节点将拒绝启动并指明冲突项。请先在 YAML 中定义该条目，再通过旧式下划线环境变量（`WOW_PEERS_ESHOP_ORDERING_URL`）或 `SPRING_APPLICATION_JSON`（Helm `settings` 的传递方式）覆盖；指向本服务自身上下文的条目请直接删除（本服务从不经 HTTP 调用自身）。
- **服务发现（`dns`、`static`、`spring-cloud`）：** 未配置 `url` 时，默认 `wow.peer.discovery: dns` 按 `wow.peer.dns.name-template` 查询 SRV 记录（`_internal._tcp.{service}-cluster.{namespace}.svc`，其中 `{service}` 取自对端 `wow { service }` 契约，`{namespace}` 取自 `wow.peer.dns.namespace` 或 Pod 服务账号命名空间）。跨命名空间的对端可在 YAML 或 `SPRING_APPLICATION_JSON` 中映射（勿用环境变量，以免丢失连字符）：

```yaml
wow:
  peer:
    dns:
      namespaces:
        eshop-payment-service: payments
```

  非 Kubernetes 环境下未配置命名空间时，调用会立即失败并提示需配置的键。请求按轮询发往各节点，同一次尝试内自动跳过无法连接、启动中、关闭中或待命的节点。SRV 记录每 30 秒刷新一次（全部连接失败时立即重查）；解析失败或超过 5 秒未响应时沿用缓存记录并合并并发刷新，无记录、解析超时与服务中断三类告警分别去重记录。接收请求但超时未答复的节点会在后续请求中被临时绕开，直到恢复或记录刷新（[不再答复的对端节点](../operate/kubernetes#a-peer-node-that-stops-answering)）。显式 `url` 可用 `wow.peer.discovery: static`，非 Kubernetes 环境可用 `wow.peer.discovery: spring-cloud`（[Spring Cloud 服务发现](../operate/spring-cloud)）或自定义 `PeerDiscovery`。Saga 同步调用复用同一套发现机制，无需额外配置。
- **超时与重试：** `wow.peer.timeout`（默认 `35s`，不含 DNS 解析耗时）限定无等待请求（查询与状态读取）的超时。命令与 Saga 调用会透传 `Wow-Wait-Timeout` 并在其基础上预留宽限期以接收对端的 `504`。Saga 调用取 `wow.wait.default-timeout` 与上游剩余等待时间的较大值（不超过 `wow.peer.timeout` 或上下文专属超时），上游等待者可延长但不会缩短 Saga 自身工作。无响应连接最多额外耗时 1 秒即故障转移至下一节点（[不再答复的对端节点](../operate/kubernetes#a-peer-node-that-stops-answering)）。瞬态传输故障按 `wow.peer.retry.*` 自动重试。对端内部端口接纳策略见[关闭内部端口](../operate/security#close-the-internal-port)。

## 按名字调用命令 {#call-a-command-by-name}

控制台、网关或通用工具可在不依赖对端 `*-api` JAR 的情况下调用对端：配置 `wow.peers.<context>.contract: manifest` 并发送 `NamedCommand`（完整命令名 `context.aggregate.Command` + JSON 请求体）。客户端会从 `GET /wow/manifest` 拉取对端 Manifest（`service` 模式从始终开放的内部端口获取；`user` 模式从公开端口获取，需对端开启 `wow.http.manifest.enabled: true`），并在发送前拦截未声明的命令。

## 在 Wow 宿主之外 {#outside-a-wow-host}

非 Wow JVM 应用可直接通过 `WowClient.service(name, endpoints, options)` 或 `WowClient.user(credential, endpoints, options)` 创建客户端，传入各上下文地址（`endpoints`）及可选的 `WowClientOptions`（超时与重试）。`client.commands` 即同一套 `CommandClient`，通过类路径上对端 `*-api` 模块的 `contract` 特性读取契约。各调用方对应的端口、身份与请求头规范见[从其他服务调用 Wow](./calling-from-other-services)。
