---
title: 从其他服务调用 Wow
description: 非 Wow 应用接入 Wow 服务的四种方式：经网关调用 HTTP、JVM 使用 WowClient、其他语言生成 OpenAPI 客户端，以及异步消费发布的事件流；涵盖请求头、错误码与为何不应直接写命令主题。
outline: deep
---

# 从其他服务调用 Wow

无需迁移到 Wow 运行时，外部或存量应用也能顺畅集成 Wow 服务。无论是 BFF、存量后端、多语言任务还是合作方系统，都可在四种清晰的接入路径中按需选择——每种路径对应单一端口与明确的信任边界。（Wow 服务之间互调请直接使用宿主的 `CommandClient`，见[调用其他服务](./calling-services)。）

## 选择入口 {#choose-the-way-in}

| 调用方 | 接入路径 | 调用身份 |
| --- | --- | --- |
| 外部客户端（浏览器、移动 App、合作方） | API 网关 → 公开路由 | 终端用户（由网关认证，服务将断言身份映射为 `Caller`） |
| 平台内 JVM 应用 | `WowClient`（`user` 模式 → 公开路由；`service` 模式 → 内部端口） | `user` 模式：凭转发凭据作为终端用户；`service` 模式：声明的服务名，代指定调用方行事 |
| 非 JVM 应用 | 基于 `GET /wow/openapi` 生成客户端（TypeScript 推荐 `wow-generator`），经网关调用 | 终端用户或网关认证的服务账号 |
| 响应式 / 下游消费者 | 消费上下文在 Kafka 上发布的事件流 | 无调用身份——作为独立消费组只读消费，不发送命令 |

请严格守住端口信任边界：公开端口仅接受网关流量（除非服务内置 CoSec 认证），内部端口仅对平台内受信任服务开放（[保护部署](../operate/security)）。由于内部端口会直接采信调用方声明的服务名，`service` 模式仅限经过审查的平台内部应用使用；其余应用一律经网关以终端用户身份调用。

## 在 JVM 中 {#from-the-jvm}

`WowClient` 让非 Wow JVM 应用也能享有与 Wow 服务一致的强类型 `CommandClient` 与 `QueryApi`。在依赖中引入对端 `*-api` 模块的 `contract` 特性——Gradle 写 `implementation("com.example:ordering-api:1.0.0") { capabilities { requireFeature("contract") } }`，Maven 则在旁引入分类器为 `contract` 的 JAR——然后按模式构建客户端：

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import java.net.URI

// In user mode, through the gateway, as the end user whose credential it forwards.
val asUser = WowClient.user(
    credential,
    EndpointResolver.of(mapOf("eshop-catalog" to URI.create("https://gateway.internal"))),
)

// In service mode, at the internal port, as the service it names.
val asService = WowClient.service(
    "storefront-app",
    EndpointResolver.of(emptyMap(), mapOf("eshop-catalog" to URI.create("http://catalog.internal:9092"))),
)
```

- **`client.commands` 与 `client.queries`：** 与 Wow 服务内 Bean 接口完全一致。在 `service` 模式下，每次请求都会携带 `Wow-Service`，受对端 `wow.callers.<service>` 白名单约束。
- **动态服务发现：** 在 Spring Cloud 环境中，可直接使用 `lb://<service>` 由 Spring Cloud LoadBalancer 解析实例（[解析 `lb://`](../operate/spring-cloud#load-balancer)）。若实现自定义 `EndpointResolver`（对接注册中心、DNS 或 Sidecar），请同时重写 `reaches` 声明其负责的上下文：这样当某上下文暂时无可用实例时，调用会以可重试的 `wow.peer.unavailable` 失败，而不会被误判为不可重试的“缺少 URL”配置错误。

## 在其他语言中 {#from-other-languages}

`GET /wow/openapi` 提供所有公开路由的 OpenAPI 3.1 规范（不含内部命令，见[OpenAPI 与 springdoc](./openapi)）。使用对应语言的 OpenAPI 工具生成客户端并指向网关即可。TypeScript 应用推荐改用 `wow-generator` 直接基于 Manifest 生成客户端，从而保留 OpenAPI 无法表达的强类型等待计划与查询字段（[生成的客户端](./http#generated-clients)）。

## 带上请求头 {#send-the-headers}

发送命令即向 `/<context>/<aggregate>/{id}/<command>` 发起 JSON `POST` 请求。通过以下请求头确保幂等重试、等待控制与乐观锁：

| 请求头 | 何时携带 | 作用 |
| --- | --- | --- |
| `Wow-Request-Id` | 每条命令必填（每个逻辑命令生成新 UUID，重试时复用同一 UUID） | 保障幂等性：重试返回原结果并标记 `duplicate`，绝不重复决策 |
| `Wow-Wait` | 默认 `snapshot` 不满足需求时 | 指定等待目标：`accepted`、`committed`、`snapshot`、`queryable` 或 `handled(<processor>.<function>)` |
| `Wow-Wait-Timeout` | 默认 `10s` 不满足需求时 | 限定最长等待时间（上限为 `wow.wait.max-timeout`） |
| `If-Match` | 需要乐观锁版本校验时 | 聚合版本不匹配时返回 `412` |
| `Authorization` | 按网关认证要求 | 网关校验凭据并向服务转发调用方身份 |

<!-- sample: fragment -->

```bash
curl -X POST https://gateway.example.com/bank/account/alice/deposit \
  -H 'Authorization: Bearer <token>' \
  -H 'Content-Type: application/json' \
  -H 'Wow-Request-Id: 01937c2e-7b1a-7c4e-9f0e-2d1b8a6c5e3f' \
  -H 'Wow-Wait: committed' \
  -H 'Wow-Wait-Timeout: 5s' \
  -d '{"amount": 100}'
```

响应丢失后务必沿用同一 `Wow-Request-Id` 重发；修改命令体后则必须更换新 ID（服务端仅按命令类型识别复用的 ID，不会比对请求体）。完整请求头见 [HTTP API](../reference/http#request-headers)，完整幂等规则见[重试与幂等性](../reference/retry-and-idempotency)；使用 `WowClient` 时这些请求头均由客户端自动处理。

## 读取答复 {#read-the-answer}

命令执行成功返回 `200` 及结果（仅等待 `accepted` 时返回 `202`）。其他情况均返回 `application/problem+json` 格式的 Problem，其中的 `code` 和 `retry` 指导后续处理：

| `retry` | 处理方式 |
| --- | --- |
| `none` | 不要原样重发。在修正请求并换新 ID 重发前，务必确认命令在提交前即被拒：`wow.subscription.parked` 同样返回 `none`，但此时命令可能已提交（`HANDLED`）或正排在更早命令之后等待执行（`COMMITTED`）（[失败的是命令之后的一步](./calling-services#when-what-failed-came-after-the-command)） |
| `same-request` | 等待 `Retry-After` 后沿用同一 `Wow-Request-Id` 重试 |
| `new-request` | 等待 `Retry-After` 后作为新请求重试 |

在丢失过一次响应之后，请持续沿用原 `Wow-Request-Id`，直到收到来自命令处理阶段的明确答复（`result` 停在 `committed` 且 `retry != same-request`，或返回 `wow.command.request-voided`）——在首次尝试可能已提交之前切勿换新 ID 重发（可先查询聚合状态，并留意 `wow.subscription.parked` 与 `commandId != correlationId`）。完整定论规则见[重试与幂等性](../reference/retry-and-idempotency)。

最常见的状态码与错误码：

| 错误码 | HTTP 状态 | 含义 |
| --- | --- | --- |
| `wow.command.invalid` | 400 | 命令未通过校验；`violations` 列出各违规字段 |
| `wow.auth.unauthenticated`、`wow.auth.forbidden` | 401、403 | 缺少有效身份，或调用方无权执行该命令 |
| `wow.aggregate.not-found` | 404 | 聚合不存在（或被作用域/访问策略隐藏） |
| 领域错误码（如 `bank.account.insufficient-balance`） | 422（默认） | 领域契约声明的业务拒绝 |
| `wow.aggregate.version-mismatch` | 409（带 `If-Match` 时为 `412`） | 聚合当前版本与期望版本不一致 |
| `wow.command.busy` | 429 | 节点背压；等待 `Retry-After` 后沿用同一 `Wow-Request-Id` 重试 |
| `wow.node.closing`、`wow.storage.unavailable` | 503 | 节点关闭中或存储不可达；沿用同一 `Wow-Request-Id` 重试 |
| `wow.wait.timeout` | 504 | 等待超时；命令可能已提交，沿用同一 `Wow-Request-Id` 重试 |

框架全部错误码见[错误码参考](../reference/error-codes)，领域自定义错误码见[拒绝与错误码](./rejections)。

## 消费发布的事件流 {#consume-the-published-streams}

需要响应领域变更的下游应用应消费上下文发布的 Kafka 事件流：`wow.<context>.<aggregate>.state` 每次提交产出一条记录，包含本次事件与提交后的状态（[外部消费者](./published-streams#external-consumers)）。发布的事件流属于上下文契约，与命令一样受 Manifest 兼容性检查保护。

若需修改 Wow 上下文中的数据，请始终调用其 HTTP API，切勿直接写入命令主题 `wow.<context>.commands`：

- **无调用方认证：** 服务不会对命令主题中的记录做身份认证，任何能写入该主题的方都可伪造任意操作人、租户与作用域。命令主题仅应对平台内服务开放（[限制命令主题](../operate/security#restrict-the-command-topics)）。
- **无结果反馈：** 写入主题无法获取命令结果、拒绝错误码或等待信号。
- **仅为内部传输：** 命令主题是 Wow 平台内部服务间通信机制，并非对外集成契约。
