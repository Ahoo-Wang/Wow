---
title: HTTP API
description: 服务公开端口上的每个路由、它的请求头、Wow-Wait 语法、响应、服务端推送事件和 problem。
outline: deep
---

# HTTP API

服务的公开端口提供这些路由，它们从服务的 Manifest 生成。怎样使用它们，见[提供和调用 HTTP API](../guide/http)；请求体和响应体的结构，见[线上协议](./protocols)。

## 路由 {#routes}

**命令**

| 方法和路径 | 发送 |
| --- | --- |
| `POST /<context>/<aggregate>/{id}/<command>` | 命令（kebab case），发往聚合 `{id}` |
| `POST /<context>/<aggregate>/<command>` | 一条创建命令，发往一个由服务端分配 ID 的新聚合；命令体指明了聚合的命令则发往那个聚合；挂载命令或 `@Unaddressed` 命令发往其转换器找到的聚合；ID 即所有者 ID 的聚合（`idSource = OWNER`）的任何命令发往调用方自己的那个聚合 |
| `DELETE /<context>/<aggregate>/{id}` | `DeleteAggregate` |
| `DELETE /<context>/<aggregate>` | 对 ID 即所有者 ID 的聚合：删除调用方自己的那个聚合（`DeleteAggregate`） |
| `POST /<context>/<aggregate>/{id}/wow.lifecycle.restore-aggregate` | `RestoreAggregate` |
| `POST /<context>/<aggregate>/{id}/wow.lifecycle.transfer-owner` | `TransferOwner`，请求体为 `{"ownerId": "…"}` |
| `POST /<context>/<aggregate>/{id}/wow.lifecycle.transfer-space` | `TransferSpace`，请求体为 `{"spaceId": "…"}` |
| `POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot` | 重建 `{"ids": [...]}` 的快照 |
| `POST /<context>/schedule/{id}/wow.schedule.<command>` | 发给 `{id}` 所指任务的任务命令：`enable-job`、`reschedule-job`、`disable-job`；发给为所有租户运行的任务时，只接受可以跨作用域行事的调用方（[涉及所有租户的动作](../operate/security#whole-service-actions)） |

内部命令（`@InternalCommand`，Manifest 中的 `"internal": true`）的路由只在内部端口上，服务间的调用在那里送达它：在这个端口上请求它的路由，得到与任何未知路径相同的 `404` problem，`GET /wow/openapi` 也不含这条命令（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）。只有聚合在 `@AggregateRoot(lifecycle)` 中列出的生命周期命令才有路由。命令的请求体是它的 JSON；空的命令体是 `{}`。命令体指明了聚合的命令（`@AggregateId`）只有不带 `{id}` 的路由，Manifest 列出它的 `idProperty`，即命令体中承载 ID 的属性：空白的 ID 是 `wow.command.malformed`（400），在命令体之外又指明另一个聚合的请求也是。快照重建和任务命令是 Wow 内置聚合的系统命令：没有命令授权器的服务在这个端口上拒绝它们（403 `wow.auth.forbidden`），默认从不放行（[授权命令](../operate/security#authorize-commands)）。

**读取**

| 方法和路径 | 返回 |
| --- | --- |
| `GET /<context>/<aggregate>/{id}/state` | 最新状态；`?version=n`、`?at=<instant>` 或 `?minVersion=n` |
| `GET /<context>/<aggregate>/{id}/state/trace` | 提交，`?from=`、`?to=`、`?limit=`（100，最多 1,000） |
| `GET /<context>/<aggregate>/state`、`…/state/trace` | 同上，对 ID 即所有者 ID 的聚合：调用方自己的那个聚合 |
| `POST /<context>/<aggregate>/snapshot/query` | 快照查询 |
| `POST /<context>/<aggregate>/events/query` | 事件查询 |
| 对任一查询路径发 `GET` | 模型的能力描述，版本作为 `ETag` |
| `POST /wow/dataset/<context>/<dataset>/query` 及它的 `GET` | 数据集查询，及它的能力描述 |
| `GET /wow/dataset` | 调用方能看到的数据集 |

**服务**

| 方法和路径 | 返回 |
| --- | --- |
| `GET /wow/manifest` | 服务合并后的 Manifest，其中包括内部命令，标注为 `internal`；公开端口只在 `wow.http.manifest.enabled: true` 时提供（默认关闭），内部端口总是提供给集群中的服务 |
| `GET /wow/openapi` | 这些路由的 OpenAPI 3.1 文档（`wow.http.openapi.enabled`）：其中没有内部命令；每个聚合的记录按它的 Manifest 给出类型，`state` 按状态的 schema，`access` 按它声明的访问属性。它列出节点提供的内容：有后端提供的查询模型，以及只在有数据集的节点上列出的数据集路由。10.x 的次版本中仍可能变化的部分标记为 `"x-wow-experimental": true`：运维路由 |

上下文自己的服务路由（它的代码声明的处理函数）按 Manifest 列出的样子提供。`wow.http.ops.enabled: true`（默认关闭）还提供运维人员的路由：`/wow/ops/parked` 下的停放条目、读取节点订阅的 `GET /wow/ops/subscriptions`、删除未计划查询索引的 `POST /wow/ops/query-indexes/drop-unplanned`，以及 `/wow/ops/schedules` 下的定时任务与定时器立即触发（`run-job` 与 `fire-timer`；[定时命令](../guide/scheduling#run-on-demand)、[运维控制台](../operate/ops-console)）。其中涉及所有租户的动作要求调用方可以跨作用域行事（[涉及所有租户的动作](../operate/security#whole-service-actions)）。

某个上下文路径下的其他任何请求，在认证调用方之后都是一个 `404` problem；没有凭据时与存在的路由一样是 `401`。为了让两者无法区分，存在的路由也只在认证调用方之后才拒绝无法解析的 `Wow-Scope` 和它不接受的查询参数；[在每个路径上都同样拒绝](#refused)的内容，例如未知的 `Wow-` 头，则先于认证。

## 请求头 {#request-headers}

| 请求头 | 用于 | 含义 |
| --- | --- | --- |
| `Wow-Request-Id` | 命令、服务路由 | 调用方给请求的 ID：它标识的是请求本身，而非请求体的摘要。修改后的命令请使用新的 ID 发送；同一命令类型沿用同一 ID 重试时，无论命令体是什么，都以第一次的结果回答（`duplicate`，不比较命令体），而用于另一种已知命令类型或同类型的另一个聚合（MongoDB 上为同一分区的聚合）时是 `409 wow.command.request-id-reused`（滚动升级 `@Alias` 改名期间若任一侧命令名未知且不同，则返回 `503 wow.command.unknown`）。对 `CommandTransformer` 接手的命令，比较的是请求指明的命令类型与聚合，而不是它变成了什么：两个都没有指明聚合的请求沿用同一 ID 就是同一个请求，不论命令体里写的是哪个目标（[在转换器中拒绝](../guide/rejections#reject-in-a-transformer)）。它从不以 `wow:` 开头：框架给自己的命令（定时器的、Saga 的）的请求 ID 以它开头；以它开头的请求 ID 是 `400 wow.command.malformed`。在服务路由上它是这次调用的 ID，处理函数发送的命令的 ID 由它推导，所以用它来重试调用（[服务路由](../guide/service-routes#parameters)）；在那里以 `wow:` 开头的是 `400 wow.request.malformed`。经 HTTP 发送时请使用两端不含空格的可打印 ASCII（`0x20..0x7E`，最多 256 个字符）：Wow 的 Kotlin（`wow.command.malformed`）和 TypeScript（`WowRequestError`）HTTP 客户端都会在发送前拒绝其余字符，以免 JDK 客户端将非 ASCII 字符写成 `?`，或 HTTP 客户端（`fetch`、JDK）裁去两端空白 |
| `Wow-Wait` | 命令 | 回答之前要等到哪里（见下文）；默认 `snapshot`，没有快照的聚合为 `committed`，在那里显式的 `snapshot` 是 `wow.wait.invalid` |
| `Wow-Wait-Timeout` | 命令 | 等待多久：`500ms`、`10s`、`1m`（单位紧跟数字）或 ISO-8601，至少 1 毫秒（`10 s` 和 `PT0.0001S` 是 `wow.wait.invalid`）；默认 `wow.wait.default-timeout`（10 秒）。更长的会被截到 `wow.wait.max-timeout`（1 分钟）：超时是客户端给自己的等待设的上限，节点的最大值再给它设上限 |
| `If-Match` | 命令 | 聚合必须所处的版本，写成强标签：`"3"`，或状态读取写出的 `"3-…"`，其中的摘要不做比较；聚合处于其他版本时返回 `412 wow.aggregate.version-mismatch`。不指版本的标签（`W/"3"`、`"03"`、`"2147483648"`）或指两个版本时返回 `400 wow.request.malformed`。它的多行是一个列表（[实体标签](./protocols#entity-tags)）。快照重建和任务命令不接受它（`400 wow.request.malformed`）：它们作用于 Wow 的内置聚合，其版本没有状态读取能看到 |
| `If-None-Match` | 状态读取、能力描述、`GET /wow/dataset` | 上一次的 `ETag`；仍然有效时返回 `304`。无法解析的会被忽略：缓存条件失败时放行（[实体标签](./protocols#entity-tags)） |
| `Accept: text/event-stream` | 命令、`list` 查询 | 服务端推送事件（见下文） |
| `Last-Event-ID` | 流式的 `list` 查询 | 从哪个位置之后续读 |
| `Wow-Scope` | 命令、状态读取、查询、数据集路由、服务路由 | 对被允许跨作用域行事的调用方：要在其中行事的租户、所有者和空间，一个 RFC 8941 字典，`tenant="t1", owner="u1", space="s1"`。只写租户时保留调用方自己的所有者与空间，`?0` 表示没有所有者或没有空间（[见下文](#wow-scope)）。无法解析的在每个路由上都是 `400 wow.request.malformed`；不读取它的路由[见下文](#refused) |
| `Wow-Space` | 每个路由 | 在调用方自己的空间中，要在其中行事的那个（在 CoSec 宿主上是 `CoSec-Space-Id`，其 OpenAPI 文档列出 `CoSec-Space-Id` 而非 `Wow-Space`，发送 `Wow-Space` 返回 `400 wow.request.malformed`） |
| `traceparent`、`tracestate`、`baggage` | 命令 | W3C 追踪上下文，保存为命令的追踪；没有 `traceparent` 时不读取另外两个 |

`wow.http.request-facts` 列出的请求头会复制进命令，并写进它的事件流。

前缀 `Wow-` 属于 Wow。除了上面这些请求头，公开端口还接收开发身份请求头（`Wow-User`、`Wow-Owner`、`Wow-Roles`、`Wow-Tenant`、`Wow-App`，只在开发 profile 下读取）。内部端口的请求头 `Wow-Service`、`Wow-Call` 和 `Wow-Reveal`，在 Wow 的每条公开路由上（包括运维路由和服务路由，但不包括应用自己的 `@RestController`）都返回 `403 wow.auth.forbidden`，无论请求带什么凭据。先升级节点，再升级客户端：客户端发送更新版本 Wow 的 `Wow-` 请求头时，旧节点会拒绝它。经公开端口以用户模式调用另一个服务的服务就是它的客户端，所以被调用的服务的节点先升级。内部端口仍然读取下一个次版本的对端发送的内容。

### Wow-Scope {#wow-scope}

`Wow-Scope` 是一个 RFC 8941 字典，成员都可省略：`tenant`、`owner` 和 `space`；`owner` 和 `space` 还接受布尔值 `?0`，表示没有。它的多行是一个字典，以逗号连接。ID（在任何成员里，也在租户列表里）有三种写法：

| 写法 | 能写的 | 示例 |
| --- | --- | --- |
| 字符串 | 可打印 ASCII，引号和反斜杠以 `\` 转义 | `owner="o\"neil x"` |
| token | ASCII：首字符是字母或 `*`，其后是字母、数字和 RFC 8941 的 token 字符（含 `:` 和 `/`） | `owner=u1` |
| Display String（RFC 9651） | 任何 ID：它的 UTF-8，引号、`%` 和每个可打印 ASCII 之外的字节写作 `%` 加两位小写十六进制；反斜杠就是它本身 | `owner=%"%e5%bc%a0%e4%b8%89"`（`张三`） |

Wow 的客户端把字符串能写的 ID 写成字符串，其他 ID（可打印 ASCII 之外的）写成 Display String；除了 TypeScript 客户端的“每个租户”（见下文），它们不写 token。拼出同一个 ID 的三种写法意思相同。ID 不含控制字符（C0、DEL 或 C1），也不含行分隔符或段分隔符（U+2028、U+2029），它们在多数查看器里像换行符一样断行：解码出这些字符的 Display String 被拒绝，客户端也拒绝写出它。格式字符（例如零宽连接符、方向标记）保留，因为某些文字的 ID 含有它们。

- `tenant` 指明要在其中行事的租户；不写时是调用方自己的。在查询路由上，它也可以是裸 token `*`（每个租户）或内层列表 `("t1" "t2")`，在 `wow.query.allow-cross-tenant` 打开时跨租户读取。只有裸 token 表示每个租户：拼成 `*` 的字符串或 Display String（`tenant="*"`），以及列表里的 `*`，都不指明任何租户，会被拒绝；只是以 `*` 开头的 token（`tenant=*t1`）是这样命名的租户。TypeScript 客户端把 `'*'` 租户写成该 token；上一个版本的 TypeScript 客户端把它写成 `tenant="*"`，本版本的节点回答 `400`。Kotlin 客户端在用户模式下拒绝租户 `*`；在服务模式下，客户端在调用的根（`Wow-Call`）里断言它的目标，其中的租户就是原样的 ID。
- `owner` 和 `space` 作为一个整体，指明要在其中行事的作用域：

| `owner` | `space` | 在哪里行事 |
| --- | --- | --- |
| 不写 | 不写 | 调用方自己的所有者与空间：只写 `tenant="t1"` 时以调用方自己的所有者与空间在 `t1` 里行事，`tenant=*` 也以它们读取每个租户。上一个版本的节点把它们读作没有所有者、没有空间 |
| 写了 | 不写 | 该所有者，没有空间 |
| 不写 | 写了 | 没有所有者，该空间 |
| 写了 | 写了 | 该所有者与该空间 |

写了的成员可以是 `?0`，即没有。没有所有者也没有空间写作 `owner=?0, space=?0`，Wow 的客户端就这样写（Kotlin 的 `Scope.NONE`，TypeScript 的 `ownerId: null, spaceId: null`）；只写 `owner=?0` 读作同样的意思，它的 `space` 未写。布尔值不是 ID，所以宿主给出的任何所有者或空间都不会被读作没有。

Kotlin 客户端按交给客户端的 `Caller` 写出请求行事所在的作用域：目标自己的作用域，否则在租户旁写出该调用方拥有的每个成员（`tenant="t2", owner="u1"`），只有没有所有者也没有空间的调用方才只写租户。只写该调用方自己租户的目标什么也没指明，不发送这个请求头；写了作用域时，两种客户端都按准入的读法保留指明的租户。在用户模式下，该调用方只用来选择客户端转发的凭据，节点从凭据解析出它自己的调用方：两者是同一个时，本版本的节点与上一个版本的节点读到同一个作用域。没有给出调用方的客户端只写租户，两种节点读得不同，与读 TypeScript 客户端写的一样。可打印 ASCII 之外的 ID 写成 Display String，上一个版本的节点拒绝它。TypeScript 客户端写出应用指明的内容：只写租户时，本版本的节点保留调用方自己的所有者与空间，上一个版本的节点把它读作没有所有者、没有空间；在可能由这样的节点回答的地方，请写明所有者和空间。

在读取它的路由上，恰好在调用方自己的租户与作用域里行事的 `Wow-Scope`（例如租户 `t1` 的调用方只写 `tenant="t1"`）不是目标：请求就是调用方自己的，任何调用方都可以发送。其他的都是目标，只有被允许跨作用域行事的调用方可以指明，否则返回 `403 wow.auth.forbidden`；服务保留的目标除外（[平台角色](../operate/security#platform-roles)）。保留目标的租户是调用方自己的时，请求头写不写这个租户都认作这个保留目标：`(platform)` 的调用方写 `owner="(system)"`，指明的就是 `tenant="(platform)", owner="(system)"`；`t1` 的调用方写 `tenant="t1", owner="(shared)"`，指明的就是保留的 `(shared)`，租户仍是指明的，所以固定在另一个租户的类型会拒绝它，正如它拒绝任何写在作用域旁的租户。调用方自己的租户与作用域没有完全按保留形式写出时，即使那个位置是保留的，仍是调用方自己的请求：例如自己的所有者就是 `(shared)` 的 `t1` 调用方写 `tenant="t1", owner="(shared)"`。完全按保留形式写出的则是目标：`owner="(shared)"`，或 `tenant="(platform)", owner="(system)"`。

在每个路由上返回 `400 wow.request.malformed` 的：这三个之外的成员；没有值的成员（`owner`，RFC 8941 的 true）、`?1`，或写在 `tenant` 上、写在列表里的 `?0`；不是这三种写法的值，例如含有 ASCII 之外字符的字符串或 token（`owner=ü`）、转义不是 `%` 加两位小写十六进制的 Display String、不是 UTF-8 的字节或空白的 ID；解码出含控制字符、行分隔符或段分隔符的 ID 的 Display String；不是裸 token 的租户 `*`（`tenant="*"`、`tenant=%"*"`），或列表里的 `*`；带参数的成员；写了两次的成员（否则由追加一行的代理来选）；没有任何成员。在命令、状态读取和服务路由上指明多个租户，也这样被拒绝。早于 `?0` 和 Display String 的节点同样拒绝它们，所以先升级节点，再升级它们的客户端。

### 公开端口拒绝什么 {#refused}

客户端在请求体之外发送的内容，不会被当作别的东西读取；端口不认识的会被拒绝，而不是丢弃。不读取查询参数的路由拒绝每一个查询参数；以后新增的路由在声明它读取哪些之前，一个也不读取。端口认识的请求头，在不读取它的路由上不起作用（例如查询上的 `Wow-Wait`、运维路由上的 `Wow-Request-Id`）；但 `Wow-Scope` 说的是请求作用于谁的数据，运维路由会拒绝它，否则答复就不是发送方要的那个。有三种路由接受能解析的 `Wow-Scope`（指明多个租户的也算），答复与没有它时一样，因为它们的答复在每个作用域里都相同：聚合的查询模型的描述符（对其查询路径的 `GET`；数据集的描述符读取这个请求头）、`GET /wow/manifest` 和 `GET /wow/openapi`。这些是公开端口的规则：内部端口的发送方是 Wow 节点，它的路由继续读取下一个次版本的节点新增的内容。

| 请求 | 回答 |
| --- | --- |
| 端口不接收的 `Wow-` 请求头（`Wow-Wiat`，`Wow-Wait` 的拼写错误） | `400 wow.request.malformed`，指出它 |
| 分两行或更多行给出的 Wow 请求头（`Wow-Request-Id: r1` 和 `Wow-Request-Id: r2`），`Wow-Scope` 除外 | `400 wow.request.malformed`，指出它：追加一行的代理不能决定取值 |
| 任何路由上的 `Wow-Call`（服务同步调用的请求头）：命令、查询、状态读取、服务路由 | `403 wow.auth.forbidden`，无论凭据如何：调用只在内部端口上接收 |
| 任何路由上的 `Wow-Reveal`（服务读取对端 `DISPLAY` 值的请求头） | `403 wow.auth.forbidden`，无论凭据如何：公共端口上的读取是调用方的读取，`DISPLAY` 值会被掩码 |
| 任何路由上（包括运维路由）的 `Wow-Service`（发往内部端口的请求指明的服务） | `403 wow.auth.forbidden`，无论凭据如何：公开端口不接受任何服务的请求 |
| 路径中的矩阵参数（`/shop/cart/c-1;x=1/add-item`），包括不带参数名的 `;`（`c-1;`、`c-1;=v`），内部端口的调用路由也一样 | `400 wow.request.malformed`：没有路由接收它们 |
| 类型不是 `application/json` 或 `application/<name>+json` 的请求体，参数不计（`*/*`、`application/*`、`image/x+json`），或者根本没有 `Content-Type` 的请求体（`Content-Length` 大于零，或带 `Transfer-Encoding`），在命令、查询、服务路由与运维路由上，内部端口的调用与读取也是 | `415`：浏览器不经预检发送的跨站请求体只能是简单类型或不带类型。没有请求体的请求不需要 `Content-Type`，发往命令或服务路由的 `POST` 除外 |
| 发往命令（聚合的命令、生命周期命令或作业命令）或服务路由、不带 `Content-Type` 的 `POST`，无论有没有请求体；内部端口的命令路由也是 | `415`，同上：浏览器会不经预检、带着用户的 cookie 跨站发送这样的 `POST`，而路由会把空请求体读作 `{}`（[跨站请求](../operate/security#cross-site-requests)）。`PUT`、`PATCH` 与 `DELETE` 总要预检，所以不带请求体时不需要类型 |
| 编码不是 UTF-8 的命令请求体：含零字节的请求体，UTF-16 或 UTF-32 的 JSON 一定含有零字节，不论其 `Content-Type` 声明什么 `charset` | `400 wow.command.malformed`，"The body is not UTF-8: …"。日志保存命令的请求体，所以端口只按 UTF-8 读取它，它对 `\u0000` 的检查（拒绝，因为 PostgreSQL 不保存它而 MongoDB 保存）读的正是存储会保存的内容。不读取 `charset` 参数：UTF-8 的请求体不论声明什么都被接受。查询和服务路由的请求体没有地方保存，按 JSON 允许的任何编码读取 |
| [ID 规则](#aggregate-ids)拒绝的聚合 ID：含控制字符（`a%00b`）、两端有空白（`%20c-1`）、`.` 或 `..`、含 `/`、`;` 或 `\`（`a%2Fb`）、长于 256 个字符，或者 UTF-8 编码后长于 512 字节 | `400 wow.command.malformed`。Unicode ID（`%E8%B4%AD`）按原样接收：客户端会编码它发送的 ID。没有任何编码能阻止代理把 `.` 或 `..` 解析掉，所以 Wow 的 JVM 客户端在发送之前就自行拒绝它们，以及在分隔符之间含有它们的 ID：命令按这里的答案拒绝，状态读取以 `wow.query.malformed` 拒绝。长到使请求行超过其上限的 ID 会先被拒绝：`414`（[路由之前](#server-refusals)） |
| 状态读取上的空白 ID（`/shop/cart/%20/state`） | `400 wow.query.malformed` |
| 状态读取或 trace 不接收的参数（`?verison=1`），或给出两次的参数（`?version=1&version=9`） | `400 wow.query.invalid`，违规项指出它 |
| 不是不带符号、不带前导零的 ASCII 数字的 `version`、`minVersion`、`from`、`to` 或 `limit`（`%2B1`、`001`、`١`） | `400 wow.query.invalid`，违规项指出它 |
| 命令路由上的查询参数（`/shop/cart/c-1/add-item?x=1`），内部端口上也一样：命令只读取请求体和请求头 | `400 wow.request.malformed`，违规项指明它；命令不会执行 |
| 服务路由没有声明的查询参数（`?limt=1`），或给了两次的已声明参数（`?limit=1&limit=2`） | `400 wow.route.malformed`，违规项指明它；处理器不会执行 |
| 查询路由、查询模型的描述符或数据集路由上的查询参数：它们都不读取查询参数，只有 `GET /wow/dataset` 读取 `tag` | `400 wow.query.invalid`，违规项指明它；查询不会执行 |
| `/wow/manifest`、`/wow/openapi` 或运维路由（`/wow/ops/…`）上的查询参数：它们都不读取查询参数 | `400 wow.request.malformed`，违规项指明它 |
| 运维路由上的 `Wow-Scope`，无论它指明什么，包括调用方自己的租户 | `400 wow.request.malformed`：这些路由都不读取它，什么也不会执行或写入。在一个租户里行事的路由，从请求体的 `tenantId` 读取租户，这时 `detail` 会指出它 |
| 请求体里有运维路由不接收的成员（把 `aggregateIds` 写成 `aggregateID`），值为 `null` 的也算 | `400 wow.command.malformed`，违规项（`unknown-property`）指出它；什么也不会执行或写入 |
| 服务路由的数字参数不是 JSON 写法的数字（`NaN`、`Infinity`、空格、`+1`、`01`；整数带小数或指数） | `400 wow.route.malformed`，违规项指出它 |

### 服务器在路由之前拒绝什么 {#server-refusals}

服务器有四个上限，在路由读取请求之前就会遇到。每个回答都是只有状态的 Problem，没有 `code`（[Problem](#problems)）；它的 `detail` 指出上限和设置它的配置项。

| 请求 | 回答 | 上限：配置项，默认值 |
| --- | --- | --- |
| 请求行（方法、带查询的路径、版本）长于上限 | `414`，连接随之关闭 | `server.netty.max-initial-line-length`，4 KB |
| 请求头块大于上限 | `431`，连接随之关闭 | `server.max-http-request-header-size`，8 KB；CoSec 的[网关模式](../operate/security#run-services-in-gateway-mode)下为 16 KB |
| 服务器无法作为 HTTP 读取的请求，例如两个不一致的 `Content-Length` 头 | `400`，连接随之关闭 | |
| 请求体大于编解码器在内存中接收的大小 | `413` | `spring.http.codecs.max-in-memory-size`，256 KB |

内部端口对前三种同样回答，按 Reactor Netty 自己的上限：4,096 和 8,192 字节，没有配置项设置它们。

超过编解码器上限的请求体，会按它的 `Content-Length` 在读取任何内容之前被拒绝：发送了 `Expect: 100-continue` 的客户端收到 `413` 而不是 `100 Continue`，于是不发送请求体。没有长度的请求体会在读取超过上限时被拒绝。当请求体还没读完就给出了回答、而连接随后关闭时（`Connection: close`、HTTP/1.0，或上面的某个拒绝），服务器先关闭自己这一端，并继续读取客户端仍在发送的内容，最多 5 秒，然后才关闭：回答会到达客户端，而不是被重置掉。

在请求体大小符合上限之后，JSON 读取器还会执行 Jackson 默认的 `StreamReadConstraints` 限制：单个数字字面量至多 1,000 位，JSON 嵌套深度至多 500 层，属性名长度至多 50,000 个字符。超出其中任一上限的请求体会返回 `400` 及对应路由的 malformed 错误码：`wow.command.malformed`、`wow.query.malformed` 或 `wow.route.malformed`。只有查询的回答会带违规码 `invalid-json`。

停顿的请求体，即连续 `wow.http.read-timeout`（30 秒）没有任何内容到达，会得到 `408` 回答：只有状态的 Problem，`detail` 指出该超时和它的配置项，连接随之关闭，与上面提前给出的回答一样：服务端关闭自己一侧，读取客户端可能仍在发送的内容，最多 5 秒，因此仍在发送的客户端读到的是 `408` 而不是重置；在 HTTP/2 上，回答之后它的流被重置。这个超时在两个端口上都生效，从请求头到请求体结束，所以它也会结束在提前给出的回答（`401`、`404`）之后仍在到达的请求体，否则服务器会为了在这个连接上接收下一个请求而继续读取它。它既不限制持续到达的请求体（无论多慢），也不限制回答：查询流或等待持续多久都可以，两次请求之间空闲的连接也会保留。它计时的是请求体没有被读取的时间，不论是谁停止了读取：Wow 自己的路由会一次读完请求体，但应用自己的路由如果以流的方式读取请求体、并在同样长的时间里不再请求任何内容（晚订阅，或在两段之间暂停），也会得到 `408`，即使客户端仍在发送。这样的路由应调高这个配置项，或者不停顿地读取请求体。

### 聚合 ID {#aggregate-ids}

一条规则决定哪些聚合 ID 可以存在，命令走的每条路径都用它：公开端口和内部端口、进程内的 `CommandClient`、对端的调用、上下文的命令主题、Saga 和定时器发出的命令、ID 生成器给出的 ID，以及测试 DSL。它拒绝这样的 ID：

| ID | 原因 |
| --- | --- |
| 长于 256 个字符，按 UTF-16 码元计（一个 emoji 记 2 个） | 网关的路径检查拒绝更长的路径段：CoSec 8 按解码后计数，至多 256。也并非每个存储的索引键都接受更长的 |
| 含控制字符（`\u0000` 到 `\u001f`、`\u007f` 到 `\u009f`） | 并非每个存储都保留它 |
| 两端有空白 | 读的人看不出来：它和去掉空白的那个是不同的聚合 |
| `.` 或 `..` | 规范化路径的代理会把它解析掉 |
| 含 `/`、`;` 或 `\` | 网关的路径检查拒绝路径中编码后的它们：CoSec 8 在服务收到请求之前就以 400 回答 `%2F`、`%3B` 和 `%5C` |
| UTF-8 编码后长于 512 字节 | 同一个检查拒绝按收到时（百分号编码后）长于 2,048 个字符的路径。按 ID 的路由给 ID 留 1,536 个字符，而客户端每个字节至多写 3 个字符（`%E8`），所以 512 字节的 ID 不论怎样编码都放得下。这相当于大多数文字的 256 个字符（`x`、`é`），中文、日文或韩文的 170 个（`购`；171 个不行），以及 128 个 emoji |

所以每个聚合都能经由每条按 ID 指明它的路由到达，在这样的网关之后也是如此。按 ID 的路由其余部分（上下文、聚合、命令和分隔符）百分号编码后至多占其余的 512 个字符，其中每一段按网关的计法至多 256 个字符：Manifest 里有更长的路由或路径段时，构建会拒绝它，并指出这条路由和要缩短的名字。一个聚合最长的按 ID 路由，通常是生命周期命令的（`…/{id}/wow.lifecycle.transfer-space`）或状态追溯的（`…/{id}/state/trace`）。

网关从 CoSec 8.0.0-beta.6 起按解码后计数路径段；更早的版本拒绝按收到时长于 256 个字符的路径段，所以在它之后，多于 28 个 `购` 这样的字符的 ID 到达不了（[更长的聚合 ID](../operate/upgrades#longer-aggregate-ids)）。路由模式按收到时读取路径、不解码的网关，只匹配写出来（编码后）至多 256 个字符的路径段。其余的都可以是 ID：ID 中间的点或空格、`%`、`?`、`#`、`+`，以及任何 Unicode 字符，由客户端在路径中编码。

| ID 的来源 | 回答 |
| --- | --- |
| 端口上的请求、进程内的 `CommandClient`、对端的调用：路径或请求体中的 ID，或者对于 ID 即其所有者的聚合，调用方的所有者 | `400 wow.command.malformed`，指明 ID 违反的规则 |
| 上下文的主题投递的命令 | 以 `wow.command.malformed` 拒绝，需要时发回拒绝回执；聚合不会被停放 |
| Saga 派生的命令、定时器的命令 | 以 `wow.command.malformed` 拒绝：由 Saga 的 `@OnRejected` 处理器接收；定时器的拒绝与其他拒绝一样被记录 |
| 聚合的 ID 生成器 | 命令失败：给出这类 ID 的生成器是服务的缺陷 |
| 测试 DSL | 规约失败，就像服务会拒绝它的命令一样 |

在这条规则生效之前已经以这类 ID 存储的聚合不会被改动：指明它的命令会被当作格式错误拒绝，前面没有网关时也一样，查询仍然会返回它。9.x 的存储在切换之前检查：`migrate-data check` 列出 ID 被这条规则拒绝的每个实例（[迁移数据](../migrate/data#_2-check-the-map)）。

## Wow-Wait {#wow-wait}

```text
plan := hop (">" hop)*
hop  := "accepted" ["(" context ")"]
      | "committed" ["(" context ")"]
      | "snapshot" ["(" context ")"]
      | "queryable" ["(" context ")"]
      | "handled(" [context "/"] subscription ")"
```

| 跳 | 何时到达 |
| --- | --- |
| `accepted` | 命令通过了准入；只有经 Kafka 路由的命令才是持久的 |
| `committed` | 它的事件已追加，或者它没有追加就有了结论 |
| `snapshot` | 快照包含这次提交 |
| `queryable` | 聚合的快照查询所读的存储包含这次提交：查询读另一个存储（`query.snapshot.store`）时是它的副本，否则与 `snapshot` 相同 |
| `handled(sub)` | 订阅 `sub`（`processor.function`）处理了这次提交 |

不带上下文的跳在命令所在的上下文中。在 Saga 的 `handled` 那一跳之后，后面的跳适用于 Saga 派生的命令，在它们各自的上下文中。一个计划至多 `wow.wait.max-hops`（16）跳。长于 4,096 个字符或多于 32 跳的 `Wow-Wait`，在读任何一跳之前就以 `wow.wait.invalid` 拒绝。节点没有其 Manifest 的上下文中的跳，会在链到达那里时检查，除非 `wow.wait.unknown-contexts: refuse` 以 `wow.wait.invalid` 拒绝它。

## 响应 {#responses}

| 状态 | 何时 |
| --- | --- |
| `200` | 等待结束时命令的结果；一个状态；一个查询的回答 |
| `202` | 等待止于 `accepted` 的命令 |
| `304` | 请求指明了其 `ETag` 的状态或能力描述 |
| `4xx`、`5xx` | 一个 RFC 9457 problem（见下文）；稍后重试可能成功时带 `Retry-After` |

| 响应头 | 用于 | 含义 |
| --- | --- | --- |
| `ETag` | 状态读取、描述符、`GET /wow/dataset` | 应答的版本，强标签（状态读取写的是 `"3-…"`），供 `If-None-Match` 使用，也供命令的 `If-Match` 使用（[实体标签](./protocols#entity-tags)） |
| `Cache-Control` | 状态读取、描述符，以及它们的 `304`；Wow 的路由或错误处理所答的、没有自己设置它的其他 `GET` 或 `HEAD`。服务路由不能自己设置它 | `private, no-cache`：谁能读到这个应答、读到的是什么（状态读取所在的租户和作用域，调用方能看到的数据集），都取决于调用方。共享缓存不存储它；私有缓存可以保留它，但每次都带 `If-None-Match` 重新询问（[实体标签](./protocols#entity-tags)） |
| `Wow-Freshness` | 快照、事件与数据集查询、描述符及其 `304`、SSE 流与 `single` `404`（`GET /wow/dataset` 及其他 problem 响应不携带）；报告了读取新鲜度的[服务路由](../guide/service-routes#answers)的 `200` 与 `204` 也携带，取它所读数据中最差的值（可选：路由没有报告时省略，拒绝响应不携带） | 应答数据的新鲜度：`current`（在 1 分钟滞后窗口内追平且无停放条目或旧形状快照）、`rebuilding`（正在重建、回填、冷启动建表，或为 Elasticsearch 新映射字段重写已有文档）、`behind`（滞后超过 1 分钟、订阅/回填/重写台账存在该聚合类型的停放条目、Elasticsearch 映射重写跳过了被拒文档并保留欠账，或存在启动及每小时后台巡检发现的旧状态形状快照——提高状态修订号完成重建后恢复），或 `unknown`（读取副本、外部表、应用自提供的查询后端、本节点未运行的 Sink，或尚无可用采样/形状巡检结果）。浏览器跨域读取时需在网关或 CORS 配置中暴露 `Access-Control-Expose-Headers: Wow-Freshness` |
| `Retry-After` | problem | 重试何时可能越过这个 problem，以整秒计 |

**服务端推送事件。** 带 `Accept: text/event-stream` 的命令在被接受后以 `200` 回答，然后计划中列出的每一跳一到达，就为每个结果发一个事件（多条派生命令到达的同一跳各发一个），`id` 是结果的序号，事件以这一跳的阶段命名，数据是结果，直到等待结束。被接受之前的拒绝则返回一个带自身状态码的 problem：准入时的拒绝、节点已满（`429 wow.command.busy`）、无效的计划、命令主题没有接收它。响应头发出之后，拒绝、超时或失败是流的最后一个结果，失败是带错误码（`wow.storage.unavailable`、`wow.command.unknown`）的 FAILED 结果；在计划之前就结束的链（`chainEnded`）也一样。最后一个结果之后还有一个事件：`end`，数据为 `{"reason":"complete","resumable":false}`，没有 `id`，表示流是完整的；它不是结果，形状与流式 `list` 的 `end` 相同。没有它就结束的流，无论结束得多干净（节点停止、连接被切断），命令的结果都是未知的：用同一个 `Wow-Request-Id` 再次发送。读取方不根据计划推断流是否结束。立即写出一条注释 `: keep-alive`，之后在流运行期间每 15 秒写一条，使网关的空闲超时不会关闭这个流；服务端推送事件的读取方会跳过它。流式的 `list` 每条记录发一个 `row` 事件，它的 `id` 是这一行位置的游标（排序无法续读的列表没有 `id`），然后是一个 `end` 事件 `{"reason", "resumable"}`：全部记录发完为 `complete`（`"resumable":false`），`wow.query.stream.max-hold` 之后为 `hold-expired`，节点停止为 `node-stopping`，存储没能及时给下一块查询许可为 `permit-reclaimed`。可续读的流中，除 `complete` 外都可以用 `Last-Event-ID` 续读。第一行之后的失败以一个携带 problem 的 `error` 事件结束流。

## Problem {#problems}

每个错误都是 `application/problem+json`：

| 成员 | 包含 |
| --- | --- |
| `type` | `urn:wow:error:<code>`；只属于 HTTP 本身的 problem（例如路由不存在）为 `about:blank` |
| `code` | 错误码，框架错误码（`wow.*`）或领域错误码；`about:blank` 的 problem 没有它 |
| `status` | HTTP 状态 |
| `title` | 给人看的错误码简短摘要，每次出现都相同：框架错误码的标题（[错误码](./error-codes)），领域错误码在上下文中声明的 `@ErrorCode(description)`，在每个路由上都一样；服务路由列出的错误码取它在上下文错误中的声明的描述。没有任何声明给出描述的错误码，以 HTTP 原因短语为标题；两个上下文以不同描述声明的错误码也是如此，但在其中一个上下文的路由上，取该上下文自己的描述 |
| `detail` | 给人看的、这次请求发生了什么：拒绝或失败的消息 |
| `violations` | 字段级的违规：`path`、`code`、`message`。命令约束的 `code` 是约束名的小写 kebab 形式：`NotBlank` 是 `not-blank`。命令体不能读作其命令时（`wow.command.malformed`），给出一条违规：属性的路径，以及 `wrong-kind`、`out-of-range`、`invalid-format`、`not-in-enumeration`、`duplicate-property` 或 `unknown-property`（[JSON 中的值](./json-values)）。这种请求体的路径只显示所读取的类型声明过的名称，以及未知属性本身的名称；其余名称一律写作 `{key}`（`tags.{key}`）。 |
| `retry` | 每个 problem 都有：重试能做什么，`none`、`same-request`（用同一个 `Wow-Request-Id` 重发）或 `new-request`；不是 `none` 时带 `Retry-After`，`wow.auth.unavailable` 除外，它的响应头是 CoSec 的（见下） |
| `result` | 命令产生了结果时，命令完整的结果 |
| `version` | problem 所回答的聚合版本：拒绝的版本，或低于 `minVersion` 的状态读取时的当前版本 |
| 其他任何成员 | 拒绝或服务路由拒绝的结构化扩展，按名字。与上面某个成员或 `instance` 同名的扩展会被略去，即使问题没有那个成员。名为 `requestId`、`traceId` 或 `errors` 的扩展也会被略去，这些名字由 Wow 留给自己的成员：CoSec 的拒绝带有 `requestId` 和 `traceId`（[CoSec 的拒绝](../operate/security#cosec-refusals)）。服务第一次略去某个名字时，会记一条警告，指明这个名字和错误码，从不记录值；拒绝的结果仍携带它 |

领域错误码的状态是它的 `@ErrorCode(status)`，默认 422，可以用 `wow.http.errors.[<code>].status` 按错误码覆盖。框架的错误码见[错误码](./error-codes)。其中框架不会回答的 `wow.` 下的错误码会拒绝启动，并列出最接近的框架错误码；服务的 Manifest 和类路径上的对等方契约都没有声明的应用错误码以一条警告启动，因为它仍可能是对的（没有 `@ErrorCode` 声明的拒绝错误码、`ProblemMapper` 的错误码、对等方的错误码）。应用自己的路由也以 problem 回答它们的失败（`wow.http.global-errors.enabled`，默认打开）。

CoSec 拒绝的请求在任何路由之前回答，用 CoSec 的状态、响应头和 problem（`https://cosec.ahoo.me/problems/<type>`，CoSec 的 `code`）。设为 `wow.cosec.problems: wow` 时，回答体是 Wow 的 problem：`wow.request.malformed`、`wow.auth.unauthenticated`、`wow.auth.forbidden`、`wow.request.rate-limited` 或 `wow.auth.unavailable`，CoSec 的内部错误是 `about:blank`，CoSec 的 `type` 与 `code` 在成员 `cosec` 里（[CoSec 的拒绝](../operate/security#cosec-refusals)）。响应头仍是 CoSec 的，所以 `wow.auth.unavailable`（503）的 `retry` 是 `new-request` 而没有 `Retry-After`：CoSec 对它不设这个头。目录给这个码的等待（一秒）是 Wow 的客户端在没有这个头时等待的默认值（[错误码](./error-codes)），不是响应里会出现的值。只有这些拒绝会带出 `wow.request.rate-limited` 与 `wow.auth.unavailable`。

### 应用自己的路由 {#application-routes}

在 Wow 的路由之外，应用自己提供的路由（注解式或函数式）上，Spring WebFlux 抛出的失败这样回答：

| 请求 | 回答 |
| --- | --- |
| 没有路由匹配 | 404 `about:blank`，detail 是方法与路径：`No route GET /orders.` |
| 用了路由不提供的方法 | 405 `about:blank`，带 `Allow` |
| 请求体的媒体类型路由不接受 | 415 `about:blank`，带 `Accept` |
| 路由给出的类型都不在 `Accept` 里 | 406 `about:blank` |
| 读不出：编解码器读不出的请求体，缺少或类型不对的参数、请求头、路径变量 | 400 `wow.request.malformed`，detail 是 Spring 给的原因，并带一条 violation 指出读不出的是什么：参数用它的名字；请求体在 Jackson 数据绑定失败时用成员路径（如 `orderItems[0].deliveryTime.deliveryCycle.end`，类型没有声明的名称写作 `{key}`），没有可用成员路径时（例如 JSON 语法损坏）回退为 `body`，code 为 `wow.request.malformed` |
| `@Valid` 请求体或方法的约束不满足 | 400 `wow.request.invalid`，每条被违反的约束一条 violation，形状与命令的相同：路径（请求体的字段 `items[0].quantity`；参数名，约束在元素上时带上下标或键 `ids[1]`；请求体本身或跨参数的约束为空），约束名的线上写法（`not-blank`；错误没有约束名时为 `invalid`），以及消息 |
| 它调用的服务抛出 `ConstraintViolationException` | 什么也不说的 500：服务方法的约束是它自己的契约，不是请求的。`ProblemMapper` 可以认领它 |
| 应用自己抛出 `ResponseStatusException` | 只有它的状态，`about:blank`，4xx 时以它的原因作 detail |

除了状态本身没有更多可说的，就回答为 `about:blank`，即 RFC 9457 所说的只有状态的 problem；Wow 自己的路由也是这样。problem 保持它自己的状态，HTTP 没有给出原因短语的状态也一样：`WowProblemException` 的、转发的对端的（520）、映射器的、`wow.http.errors` 配置的（460）。带这种状态的 `ResponseStatusException` 回答为 500。关掉 `wow.http.global-errors.enabled` 后，应用自己的路由按 Spring 的方式回答。

### 应用自己的失败 {#mapped-failures}

框架不认识的失败（例如调用另一个系统失败）回答为一个 500，不说明原因，原因写进日志。应用通过 `ProblemMapper` bean（`me.ahoo.wow.api.problem`）用自己的错误码回答自己的失败：映射器拿到失败，返回用来回答的 `WowProblemException`；失败不是它的，就返回 null。共享库也这样提供映射器，通过它自己的自动配置。运维人员的路由也会询问它们。

```kotlin
@Bean
@Order(0)
fun catalogProblems(): ProblemMapper = ProblemMapper { failure ->
    (failure as? WebClientResponseException)?.let {
        WowProblemException("shop.catalog.unreachable", 502, RetryAdvice.SAME_REQUEST, null, "The catalog did not answer.")
    }
}
```

- **在哪里。** 应用自己的路由（`wow.http.global-errors.enabled`）、服务路由的处理函数、状态读取、命令路由、查询（包括流式列表的 `error` 事件）以及运维路由。内部端口不用它；命令的失败也绝不用它：决策函数抛出的异常是命令的结果 `wow.command.failed`（[拒绝与错误码](../guide/rejections)）。saga 的同步调用和命令客户端也不用它，它们收到的是另一个服务按自己的映射给出的回答。
- **映射器看到什么。** 只看到本来会回答为不说明原因的 500 的失败（查询的 `wow.query.failed`）：绝不会看到 `WowProblemException`、命令的拒绝、认证或准入的拒绝、不可用的存储，或超过编解码器上限的请求体，作为另一个失败的 cause 时也看不到。包着它们的应用自己的异常仍可以被映射。
- **顺序。** 按 bean 的顺序（`@Order`）询问映射器，先问失败本身，再依次问它的每个 cause；第一个给出 problem 的映射器作答。抛出异常的映射器被跳过，它的异常写进日志。
- **检查。** 映射出的 problem 如果用了框架保留的错误码（`wow.*`），状态不是 4xx 或 5xx 或者是 401（只有认证能回答 401），或者带着命令的结果，就不采用：失败回答为不说明原因的 500，映射器和错误码记一次日志。映射出的错误码的状态仍由 `wow.http.errors.[<code>].status` 决定。
- **目录。** 在上下文里用 `@ErrorCode` 声明映射出的错误码，或写进服务路由的 `errors`，让客户端和 Manifest 知道它。哪里都没列出的错误码照样作答，并警告一次。
- **日志。** 映射出的 5xx 连同脱敏后的异常（保留异常类名与调用栈，不含原始异常消息文本）记为警告，映射出的 4xx 记为 debug；未预期异常与存储异常同样采用无值日志。

problem 的消息就是它的 `detail`，调用方会读到：不要在里面写调用方不该看到的东西。映射器可以把请求违反的字段列为 problem 的 `violations`（`WowProblemException(…, violations = listOf(Violation.of(path, code, message)))`），形状与命令的相同。
