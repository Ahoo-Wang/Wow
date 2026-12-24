---
title: ops 服务与控制台
description: 部署 ops 服务，把每个服务的失败台账与静态拓扑接到它上面，并用它的控制台查看拓扑，以及查找、重试和跳过停放的聚合。
---

# ops 服务与控制台

订阅在某个聚合上一再失败时，会把这个聚合停放在它所在服务的失败台账里（[订阅、失败与重放](../concepts/subscriptions#failures-park-one-aggregate)）。ops 服务把所有服务的台账汇集到一处，运维人员在它的控制台里查看停放了什么、决定怎么处理。本页说明它们怎样协作、怎样部署，以及怎样使用。

## 它们怎样协作 {#how-it-fits-together}

```mermaid
sequenceDiagram
    autonumber
    participant S as 所属服务
    participant K as Kafka
    participant O as ops 服务
    actor Op as 运维人员
    S->>S: 在自己的台账里停放一个聚合
    S->>K: 记录它（wow.ops.commands）
    K->>O: 这个条目对应的停放聚合
    Op->>O: 重试、跳过、标记为可恢复、应用重试规格
    O->>K: 系统命令 wow.ledger.*（wow.<context>.commands）
    K->>S: 在它的台账上执行
    S->>K: 记录结果
    K->>O: 条目已解决，或记录下拒绝
```

- **台账及其重试都留在它的服务里。** 停放必须和它旁边的检查点一样可靠，所以每个服务把失败台账保存在自己的存储里，并自己重试停放的聚合，不论是否部署了 ops 服务。拥有条目所在分区的节点每 10 秒查找到期的重试（`wow.subscription.parked.scan-interval`）。一个条目默认重试 10 次（`max-retries`），第一次在失败 3 分钟后（`initial-backoff`），之后每次间隔是前一次的两倍。一次重试认领它的条目 2 分钟（`claim-ttl`），使别的节点（例如分区的下一个所有者）在此期间不会再次开始它；认领并不取消任何东西。某个订阅自己的取值写在 `wow.subscriptions.[<context>.<processor.function>].parked.*` 下（[停放的聚合](../guide/failures#parked-aggregates)）。ops 服务什么也不重试：它汇总每个服务的停放条目，是运维人员对它们执行操作的地方，不是失败存放的地方。
- **服务发布它们的台账。** 服务在停放时、重试用尽时、运维人员对条目执行操作之后，以及每 30 秒一次的扫描中（`wow.ops.publish.interval`），把每个条目作为命令发给 ops 上下文，所以 ops 服务在故障之后能追上来。ops 服务部署后，服务会自行开始发布：`wow.ops.publish.enabled` 取默认的 `auto` 时，只要它的主题传输（Kafka，或开发中的内存主题）上存在 ops 命令主题（由 ops 服务创建）就发布，并在启动时和每个 `wow.kafka.topics.partition-refresh-interval`（30 秒）检查一次。开始时它记录 `ops takes the failure ledger now: <service> publishes it (the ops publication).`，主题消失时记录 `ops does not take the failure ledger: <service> stops publishing it.`。没有传输时，`auto` 什么也不发布；`true` 不论检查结果都发布，没有传输时拒绝启动；`false` 从不发布。
- **ops 从不自己动手。** 运维人员的操作记录在条目上，由 ops 的 Saga 以台账的系统命令 `wow.ledger.*` 之一，发到所属服务的命令主题上。所属服务在自己的台账上执行它，并记录结果。在此之前条目显示这个操作已提出：直到服务再次发布这个条目（即操作之后的样子，无论有没有变化），或拒绝这个操作。对服务已不再持有的停放所做的操作，只对那一次停放答复为已解决，所以 ops 服务持有的更晚的停放保持未解决。发布台账的服务只要在启动时其命令主题已存在且分区数与日志一致，就会自行从命令主题接收这些命令，即使它在那里不接收任何其他命令（`wow.kafka.command-intake.enabled` 关闭）：它的订阅 `wow.ledger.commands` 只执行台账的命令，从主题末尾开始读取（若节点启动时主题缺失或分区数不符，创建或修好主题后需重启节点，并重发之前发出的操作）。它只接受来自 `wow.ops.publish.context` 所指上下文（默认为 `ops`）的 Saga 的这些命令，对其他来源会发出警告。
- **服务同步它们的静态拓扑。** 启动时，每个服务通过 ops 服务的内部 HTTP 端口（`POST /<opsContext>/topology/<contextName>/sync-topology`）把其 `Manifest` 中的每个限界上下文（聚合、命令、事件、处理器以及跨上下文协作声明）异步同步给 ops 服务，不阻塞节点就绪。瞬态失败按指数退避重试（`wow.ops.topology.initial-backoff`，默认 5 秒，最高至 `wow.ops.topology.max-backoff`，默认 60 秒；单次请求超时 `wow.ops.topology.timeout`，默认 5 秒），不可重试的 4xx 响应只记录一次日志且不再重试。`wow.ops.topology.enabled` 取默认的 `auto` 时，如果配置了 `wow.ops.topology.url` 就同步到该地址；本节点自身承载 ops 上下文（`wow.ops.topology.context`，默认为 `ops`）时同步到自身；否则通过节点的对端发现解析 ops 端点（`wow.peers.<context>.url`、类路径上的契约、配置了 `wow.ops.topology.service` 时通过 `wow.peer.discovery=dns` 进行 SRV 查找，或自定义 `EndpointResolver`）。`wow.ops.topology.service` 默认未设置，这样未部署 ops 服务的节点不会探测 `ops-service` 的 DNS；未引入 ops 契约时可设置 `wow.ops.topology.service: ops-service` 以开启 DNS 发现。没有任何目标时，`auto` 什么也不同步；`true` 要求已配置地址或存在可发现的 ops 端点（除非本节点自身承载 ops 上下文），否则拒绝启动；`false` 从不同步。

ops 服务里的每个条目，是一个订阅里的一个停放的聚合，带有它的状态：

| 状态 | 含义 |
| --- | --- |
| `scheduled` | 已停放；所属服务会自动以退避重试它。 |
| `exhausted` | 重试耗尽：自动重试已用完；等待运维人员处理。 |
| `unrecoverable` | 被标记为不值得自动重试，或者只能跳过（`skipOnly`）：它的来源已不再保留它停放时的位置，所以无论被标记成什么都不再重试，只能跳过。只能跳过的条目，错误类型为 `skip-only`。 |
| `resolved` | 不再停放：已重试成功，或已跳过。只有 ops 服务显示它；所属服务里已没有这个条目。它的 `failedAt` 是最近一次已解决的停放，可能是记录从未到达 ops 服务的那一次；那次或更早停放的记录迟到时不会重新打开它，更晚的停放会。 |

## 部署 {#deploy-it}

ops 服务是一个运行在 MongoDB 和 Kafka（或 PostgreSQL）上、位于 CoSec 之后的 Wow 服务，它以静态文件提供控制台。[`deploy/ops`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/ops) 里是它用于 Wow chart 的 values，两个节点，做法与 eShop 的服务相同（[Kubernetes](./kubernetes)）：

1. 构建包含控制台的镜像，或使用已发布的镜像。
2. 准备 MongoDB 和 Kafka；改用 PostgreSQL 时，在 `values.yaml` 之后再传 `values-postgres.yaml`。
3. 创建 ops 上下文拥有的主题：`wow.ops.commands`、`wow.ops.receipts`、`wow.ops.parked.state` 和 `wow.ops.topology.state`，每个主题的副本因子至少为 3 且 `min.insync.replicas=2`（[Kafka › 持久性](./kafka#durability)）。命令主题的分区数与 ops 上下文的日志完全相同。
4. 把 CoSec 网关放在前面，让控制台和 ops 路由都经过它：网关校验每个运维人员的访问令牌，服务读取网关转发的身份（`CoSec-Identity`），自己不持有密钥（[保护部署](./security#put-the-gateway-in-front)）。

然后，同一 Kafka 上的每个服务会在 ops 命令主题出现后的 `wow.kafka.topics.partition-refresh-interval` 之内自行开始发布台账，并补发期间停放的条目；不应出现在控制台里的服务设置 `wow.ops.publish.enabled: false`。运维人员的操作从每个所属服务自己的命令主题到达；只要节点启动前该命令主题已存在且分区数与日志相同，发布台账的服务就会自行为它们读取这个主题（若在部署 ops 后才创建某服务的命令主题，需重启该服务节点并重发先前发出的操作）。

启动时同步静态拓扑的服务还会访问 `ops-service` 的内部端口（`9098`）——经由 DNS SRV（设置 `wow.ops.topology.service: ops-service` 时为 `_internal._tcp.ops-service-cluster.<namespace>.svc`）、`wow.peers.ops.url` 或 `wow.ops.topology.url`。在启用了 `NetworkPolicy` 的 Kubernetes 集群中，除了用于失败台账的 Kafka 之外，还需要放行这些服务访问内部端口（通过 `partOf` 或 `networkPolicy.internal.from`）。不应同步静态拓扑的服务设置 `wow.ops.topology.enabled: false`。

## 谁能做什么 {#who-may-do-what}

运维人员用 CoSec 访问令牌登录控制台。服务从网关校验过的身份中读取运维人员的租户、主体标识和角色：

<!-- sample: platform/ops/ops-server/src/main/resources/application.yaml#roles -->

```yaml
wow:
  cosec:
    mode: gateway
    # The operators and viewers, tenant-level callers (their scope has no owner): an operator acts on the entries, a
    # viewer reads them, and a principal with neither role reads nothing (403 wow.auth.forbidden). An entry is its
    # tenant's, so no caller's owner restricts its reads: the roles do. The services' ledgers publish every tenant's
    # entries to the platform's tenant, (platform), CoSec's too: the two roles are platform roles, which the edge
    # refuses to a principal of any other tenant.
    tenant-level:
      roles: ops.operator, ops.viewer
```

- `ops.operator` 读取停放条目和拓扑、对停放条目执行操作，以及从拓扑中移除已下线的上下文。
- `ops.viewer` 只读取停放条目和拓扑。
- 两个角色都没有的主体什么都读不到：它的查询和状态读取都返回 403 `wow.auth.forbidden`。没有有效令牌的请求返回 401，控制台随即退出登录。

各服务的台账把每个租户的条目都发布到平台租户 `(platform)`（[平台角色](./security#platform-roles)），不论停放的聚合属于哪个租户；每个限界上下文的静态拓扑（`ops.topology`）同样位于 `(platform)`。这两个角色是平台角色：只对 `(platform)` 的主体有效，别的租户的主体持有其中之一时，它在每个路由上都被以 403 `wow.auth.forbidden` 拒绝，所以租户的角色管理员不能靠授予这个角色打开所有租户的条目或拓扑。CoSec 自己决定 ops 服务的请求、并设置 `wow.cosec.authorizer.enabled: true` 时（不是在网关之后，那里服务没有 CoSec 的决定），改由 CoSec 的文档而不是角色来决定谁是运维人员，每个操作按它命令的动作判定：`parked/<id>` 上的 `ops:Retry`、`ops:Skip`、`ops:MarkRecoverable` 与 `ops:ApplyRetrySpec`，以及 `topology/<id>` 上的 `ops:RemoveTopology`（[动作名称](./security#action-names)）。读取先由 CoSec 的文档按查询路由的路径判定，读者仍须持有 `ops.viewer` 或 `ops.operator`：对条目或拓扑的每次读取都落在保存所有租户数据的那一个租户中，只凭 CoSec 的策略，任何租户中被策略放行的主体都能读到它们。把 ops 的策略绑定在 `(platform)` 的租户文档中，而不是 CoSec 的平台文档中。自己提供运维路由的服务（`/wow/ops/parked`，见下文）按它的 `wow.ledger.*` 命令判定这些路由。为你暴露的每条路由编写策略。无论由谁决定，任何调用方都不能发送停放记录命令（`ops.parked.RecordParked`、`RecordResolved`、`RecordActionRefused`）：只有各服务的台账和 ops 的 Saga 会产生它们。它们是内部命令（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）：公开端口对它们的路由答 `404`，与任何未知路径相同；在内部端口上，ops 服务对每个调用方都拒绝它们，其他服务也不例外。`ops.topology.SyncTopology` 同样是 `@InternalCommand`（公开端口返回 `404`）：在内部端口上，ops 服务只接受来自服务自身身份（`Caller.service`）的调用，其他任何调用方都以 `403` 拒绝。

## 使用控制台 {#work-with-the-console}

- **概览。** 首页：一个时间窗口内和总共停放了多少条目，多少需要处理、计划重试、不可恢复或已解决；停放条目随时间的变化；排名靠前的失败聚类、上下文和失败的订阅。点击每个数字都会打开它所统计的队列。每 15 秒刷新一次。
- **队列。** 以记录视图展示的停放条目：_需要处理_（重试耗尽或不可恢复）、_计划重试_（有到期的重试）、_不可恢复_、_已解决_、_停放中_ 和 _全部_，以及针对全部停放条目的分析：_按上下文统计_、_失败集群_（按错误类型、上下文和订阅分组）、_失败最多的订阅_ 与 _停放趋势_。每个字段都可以过滤、排序和分组。默认情况下（`wow.console.view-store.enabled: false`），运维人员保存的视图只留在这个浏览器里：别人看不到，控制台也不提供它的链接。在 ops 服务上开启 `wow.console.view-store.enabled: true`，即可改为在 `view-store-service` 中保存视图与偏好（见下文）。
- **详情。** 一个条目：所属服务记录的错误类型和消息（它的类名，以及不含失败时的值的描述：[停放的聚合记录什么](../guide/failures#what-a-parked-aggregate-records)）、聚合及其停放时的版本、按重试规格进行的尝试、最近一次运维请求及其解决方式，然后是它的历史时间线。
- **操作。** 带原因重试、带原因跳过、标记为可恢复、应用重试规格（条目的最多重试次数、首次退避与认领租期，时长写作 `PT3M`、`3m` 或 `1h 30m`）。ops 服务把重试规格当作命令的输入来检查：负数次数，或者 Kotlin 的 `Duration.parse` 读不成有限、非负时长的文本，以 `wow.command.invalid`（400）拒绝，`violations` 里按字段逐个列出；超出 32 位整数的次数以 `wow.command.malformed` 拒绝。控制台在发送前做同样的检查；服务仍拒绝了填写的内容时，表单带着输入回来，理由写在字段下面。每个操作可以作用于一个条目或一组选中的条目，并且都先要求确认，说明条目停放在哪里——服务、上下文与订阅，一组条目则按位置列出各有多少个——因为同一个聚合可能停放在多个订阅里。ops 服务记录下请求后，控制台说明它已发送给所属服务；所属服务处理的结果随条目的下一条记录到达，即已解决的条目或新的状态，或者作为连同错误码一起显示的拒绝。已解决的条目不接受操作。每个操作都会指明控制台显示的那次停放：如果聚合在此期间已被解决并再次停放，ops 服务以 `ops.parked.stale` 拒绝它，所属服务以 `wow.ledger.stale` 拒绝它，所以操作永远不会跳过无人看过的事件，也不会标记或改动无人看过的那次停放的重试。重新读取条目，按它现在显示的内容操作。通过 ops 服务自己的路由跳过时，同样要指明那次停放，即 `reason` 旁边的 `{"failedAt": <纪元毫秒>}`，没有它的跳过以 400 `wow.command.malformed` 拒绝；重试、标记与重试规格可以不带它，作用于条目当前的停放。
- **拓扑（`/#/topology`）。** 根据同步上来的 `Manifest` 快照（`POST /ops/topology/snapshot/query`）展示静态限界上下文拓扑，提供两层可缩放视图与右侧详情面板：**L1 上下文协作地图**呈现全部限界上下文及跨上下文连线（事件流、异步命令 `derives`、同步调用 `calls`、回执与定时调度），点击卡片或连线可查看契约，点击「展开内部」可钻入 **L2 上下文内部拓扑**——按对端上下文分组展示外部流入/流出边界（支持一键跳转到对端上下文）、复合聚合卡片（命令 → `produces` → 事件）、`SAGA` / `Projection` / `Reactor` 处理器、搜索与图层筛选，并在点击任意节点时高亮处理器级别的上下游因果链。运维人员（`ops.operator`）可以从活跃拓扑视图中移除已下线的上下文（之后再次同步会重新恢复）。还支持在浏览器中导入本地 `manifest.json` 文件进行离线预览，不影响服务端数据。

重试会从聚合停下的版本开始重新读取它的事件，再次交给订阅，包括订阅还没处理到的事件。跳过则越过它们。只有当你确定订阅对这些事件的效果不再需要，或者你已用别的方式弥补时，才选择跳过。对于 `wow.transport-sink.<aggregate>` 的条目，其他服务永远收不到被跳过的版本，且大多无法察觉这个缺口（[Kafka](./kafka#topics)）；尽量避免跳过它，若必须跳过，先列出被扣下的版本，从各服务 Manifest 基线的 `sources` 中找出所有读取方，并通知每一方核查。

控制台不显示堆栈信息：服务把失败记录为它的错误类型和一段不含失败所涉及的值的描述（[停放的聚合记录什么](../guide/failures#what-a-parked-aggregate-records)），这也是运维人员分组和搜索所依据的东西。

要在不同浏览器之间通过 `view-store-service` 共享保存的视图与偏好，请在 ops 服务上设置 `wow.console.view-store.enabled: true`（浏览器从 `GET /console-config.json` 读取该配置）：既可以通过网关将 `/view-store/**`（可选地挂在同源前缀 `wow.console.view-store.base-path` 下）路由到 `view-store-service`，也可以设置 `wow.console.view-store.upstream-url` 开启服务端 `/view-store/**` 转发（超时由 `wow.console.view-store.timeout` 控制，默认 15 秒）。

## 不用 ops 服务 {#without-the-ops-service}

单个服务也可以公开它自己的停放条目：`wow.http.ops.enabled: true` 在它的公开端口上提供 `/wow/ops/parked`，带有同样的四个操作：`retry`、`skip`、`mark-recoverable` 与 `apply-retry-spec`。它默认关闭。每条路由都是路径里不含数据的 `POST`，所以无论租户和 id 有多长，网关都能转发：`/wow/ops/parked/list`（`{"subscription", "after", "limit"}`，都可省略）分页列出条目，`/wow/ops/parked/entry` 读取一条，`/wow/ops/parked/retry`、`skip`、`mark-recoverable` 与 `apply-retry-spec` 对一条执行操作。请求体用账本命令的成员指明条目，订阅用它的键 `<context>.<processor.function>`，与列表写出的一致：`{"subscription": "eshop-payment.PaymentGatewaySaga.onPaymentRequested", "context": "eshop-payment", "aggregate": "payment", "tenantId": "(0)", "id": "…"}`，旁边是各操作自己的成员（`failedAt`、`recoverable`、重试规格的成员）。路由不接收的成员（例如拼错的 `failedAt`）以 400 拒绝，`Wow-Scope` 也一样：条目的租户写在请求体的 `tenantId` 里，列表则包含调用方能到达的每个租户。读取按系统命令 `wow.ledger.Read` 授权，每个操作按它的 `wow.ledger.*` 命令授权，由应用的 `CommandAuthorizer` 决定：没有它时，读取和操作都以 403 拒绝，宿主会在启动时警告。对 `SYSTEM` 或 `SHARDED` 任务（为所有租户运行）的停放条目的动作，还要求调用方可以跨作用域行事（[涉及所有租户的动作](./security#whole-service-actions)）。

### 查询索引 {#query-indexes}

构建会把被替换的索引原样保留，因为早先版本应用的节点可能还在读它（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb)）。这些索引由运维删除：在 `wow.http.ops.enabled: true` 时，`POST /wow/ops/query-indexes/drop-unplanned` 加上 `{"aggregate": "<context>.<aggregate>"}`，会删除这个聚合类型中调用节点的计划不再提到的受管查询索引（它快照上的和日志上的），并回答 `{"dropped": [...]}`。只有这个类型每个计划的索引在该节点上都存在时它才会删除；只要还有一个不存在，它就什么都不删，回答 409 `wow.query.indexes-unsettled`，指出哪些缺失、无效或正在构建，稍后同样的调用可能成功。节点不管理其查询索引的类型回答 404。请在不再有早先版本应用的节点运行之后再调用它：什么算不再计划，由调用节点的计划决定，而这条路由无法知道别的版本还在读什么。节点在启动日志里指出它的计划不再提到的索引，就绪检查的 `queryIndexes` 详情会计数它们；它们从不让节点变为未就绪。在 PostgreSQL 上，下面的语句列出一个 schema 的所有受管索引：`SELECT tablename, indexname FROM pg_indexes WHERE schemaname = current_schema() AND indexname ~ '__wq_[0-9a-f]{16}$'`。删除按聚合类型上的系统动作 `wow.query.DropUnplannedIndexes` 授权，属于运维动作：没有决定运维命令的授权器时以 403 拒绝。这些索引属于所有租户，因此局限于一个租户的调用方无论授权器怎么说都以 403 拒绝：运维者须能跨租户操作。在 `validate` 与 `none` 下，存储什么都不删除，这条路由也不提供。

- **跳过要指明它跳过的那次停放**：请求体为 `{"failedAt": <纪元毫秒>}`，即运维人员读到的条目的 `failedAt`，没有它的跳过以 400 拒绝。跳过会丢弃停放的内容，所以它必须是有人看过的那次。因台账没有答复而失败的跳过，可能已经生效，它丢弃的事件同样不会被处理：这时再跳过一次会答 404，因为已经没有停放了。
- **重试可以不带 `failedAt`**，作用于条目现在的停放，因为它只是把停放的事件再交给订阅一次。
- **标记条目与应用重试规格也接受 `failedAt`**，与它们自己的成员放在一起（`{"recoverable": "unrecoverable", "failedAt": <epoch ms>}`）：指明时，改动只作用于那次停放，由台账在同一次写入里检查；不带时，作用于当时在那里的停放，调用方接受它可能没见过这次停放。ops 控制台总是带上它。
- **请求属于它的那次停放。** 留给条目所在分区属主的请求，如果在属主取走之前聚合以另一个时间重新停放（自动重试再次失败），就会被丢弃：它是对一次已不在那里的停放提出的。条目在没有该请求的情况下重新发布，运维人员需要再提一次。条目因分区增加而移到另一个分区、失败时间不变时，请求保留。
- **两者都会以 409 `wow.ledger.stale` 拒绝**，如果它指明的条目在此期间以另一个时间再次停放：被解决后又重新停放，或者因重试再次失败而重新停放。节点立即执行的跳过在真正动手时会再检查一次：订阅的跳过在聚合的通道里执行时检查，定时器、访问遍历或快照重写的跳过在取消或解决之前检查，所以这期间产生的停放也不会被丢弃：它保持停放，跳过返回 409。
- **在哪里执行。** 重试或跳过在本节点执行时回答 200，结果为 `resolved` 或 `parked`。在不拥有条目分区的节点上，或分区在执行途中移交给其他节点时，它把请求留在条目上并回答 202，结果为 `requested`：所有者在下一次扫描停放条目时执行它，默认每 10 秒扫描一次。订阅还没读到聚合停放的那个事件时（例如从 9.x 导入之后还有积压）要求的重试，在哪个节点上都留作请求，等订阅处理完该聚合在它之前的事件再执行。跳过从不越过所有者直接解决条目。请求一直留在条目上（`request` 照常显示），直到它要求的动作完成：所有者开始执行时以条目的 `claimTtl`（`wow.subscription.parked.claim-ttl`，默认两分钟）认领它，其间其他所有者不会执行它；节点若在完成前停止或宕机，请求留给下一个所有者，在认领过期后执行，最迟在认领后 `claimTtl` 时。标记条目与应用重试规格立即写入台账；所有者从下一次扫描起按它们重试。
- **在别处被解决的停放。** 租约过期后卡住的旧属主，可能在别的节点接手分区之后才完成一次重试或跳过：台账的写入并不受租约约束。条目不会因此丢失。节点的检查点越过一个被拦下的条目之前，节点先告诉台账，同一聚合一起等着的条目只花一次写；重试不论在哪个节点上，都要处理完台账得知的每个条目，才删掉停放；跳过则按要求丢弃它们。运行该分区的节点在拦下该聚合的下一个条目时发现停放已经不在，否则在扫描停放条目时发现：它告警，写明订阅、聚合与版本，先以新的失败时间从那里重新停放该聚合，让它拦下的条目仍然停放着、分区继续往下走，再在扫描时重放它，如同一次重试。台账不说明是谁删掉了停放，所以迟到的重试处理过的条目会再处理一次（旧属主停下之前发现停放已被新属主解决时，新属主处理过的也一样），迟到的跳过虽然答复了 `resolved` 也会被撤销：它丢弃的条目仍会被处理，或者让该聚合重新停放，需要再跳过一次。重放再次失败时重新停放该聚合，并像新的停放一样立即发布到控制台。无法再读取的（停放于其主题较早的 incarnation，或来源已不再保留）保持停放，等人跳过。本来就只能跳过的停放则改为清除，此后到来的条目照常处理。
- **不要手工删除台账条目，要跳过它。** 被删条目拦下的内容没有人处理过。运行其分区的节点会在该聚合的下一个条目到来时发现，否则在扫描停放条目时发现，至少每 30 次扫描一次（默认扫描间隔下为 5 分钟，每个拦着条目的聚合读一次台账），并像上面那样重放。节点若在此之前停下或交出分区，就不会重放，这些条目就丢失了。

线上的取值都是小写，与 Wow 的其他地方一样：结果，以及条目的 `status`、`request` 和 `recoverable`。

同一个开关还提供 `GET /wow/ops/subscriptions`，节点各订阅的只读视图：每个订阅按它的键，带有它运行的组、来源（`log` 或 `topic`）、停放数，以及每个分区的位置；在本节点运行的分区还有头部位置、滞后，以及是否暂停、限流或停滞（`stalledFor`，ISO-8601 时长且不包含聚合 ID；主题订阅也会把停滞分区与暂停、限流分区一同列出）。它还列出各组在已没有订阅的名字下保存的检查点（`orphans`），也就是改名留下的东西（[改名与回卷](#rename-and-rewind)）。组按它的各部分给出，与存储保存它们的方式一样：`service`；`group`，它在服务内的名字（上下文的日志为 `<context>`，另一个上下文的主题为 `topic:<topic>`，上下文的命令摄入为 `intake:<context>`）；`incarnation`，它所读主题的 id，不读任何主题的代时省略。停放路由和 webhook 也这样给出条目的组。这个视图属于整个服务，所以调用者必须能到达每个租户（否则 403）；再由路由授权器按保留上下文 `wow` 的路由 `ops.subscriptions` 判定（CoSec 中为 `wow:ops.subscriptions`），没有授权器时，每个这样的调用者都能读取。

## 改名与回卷 {#rename-and-rewind}

订阅的名字就是它的身份：它的上下文、处理器的名字和处理函数的名字，即 `<context>.<processor.function>`，其中处理器取它的 `@Name` 或类名，处理函数取它的 `@Name` 或函数名。它的检查点、停放条目和设置都记在这个名字下。

- **改名就是一个新订阅。** 改类名、改函数名，或把处理器移到另一个上下文，都会给处理函数一个没有检查点的新名字：它从同类新订阅开始的地方开始，Saga 或反应器从已有内容的末尾开始（错过的部分它不会读），投影从开头开始（重建它的读模型）。旧名字下的条目仍停放在那里，不会再有人读取。
- **要保留位置，就把名字钉住**：用 `@Name` 给改过名的类或函数写上旧名字。没有别名。
- **每个节点在首次启动时警告**它找到的、已没有订阅的名字下的检查点，列出每个名字的位置和其下停放的条目数：`Subscription group <group> has checkpoints of subscriptions it no longer has: …`。`GET /wow/ops/subscriptions` 把它们列为 `orphans`。如果改名不是为了让订阅重新开始，就把名字钉住；否则不必理会。
- **换一个名字是唯一的回卷。** 检查点只会前进：Wow 没有把它往回设的操作。要从更早的位置再处理一次流，就用新名字部署处理函数，并设置它从哪里开始：`wow.subscriptions.[<context>.<processor.function>].start`，取值为 `beginning`、`end` 或一个时刻（[重建与重放](./replay)）。注意它的效果：新名字下的 Saga 或反应器会对它读到的内容再次发送命令、产生效果。

## Webhook {#webhooks}

每个服务还可以在聚合停放或重试用尽时通知一个 webhook：设置 `wow.ops.webhook.url`，`wow.ops.webhook.format` 设为 `generic`（Wow 的 JSON）或 `wecom`（企业微信机器人），并用 `wow.ops.webhook.events` 在 `parked` 和 `exhausted` 之间选择。

Wow 的 JSON 是 `{"event", "service", "group", "incarnation", "at", "entry", "text"}`：`event` 是 `parked` 或 `exhausted`；`service`、`group` 与 `incarnation` 是订阅运行的组，与 `GET /wow/ops/subscriptions` 给出的一样（不读任何主题的代时省略 `incarnation`）；`at` 是事件的时间，以纪元毫秒表示，与 `entry` 中的每个时间一样；`entry` 是停放的条目，与服务的运维路由写出的一样；`text` 是 Markdown 摘要，其中的时间写给人读。

消息的 Markdown 摘要（企业微信消息的全部内容，Wow 的 JSON 中的 `text`）把聚合和停放原因写成文本。原因可能经由拒绝消息原样引用客户端发来的内容：不要把敏感值放进拒绝消息。它们写在一行里，CommonMark 在行内视为标记的字符（`` \ ` * _ ~ [ ] < ``）用反斜杠转义。`<` 之后还会加一个零宽空格，所以它也不会构成企业微信的标记，无论是提醒（`<@all>`）还是 `<font>`。所以客户端的文本不会给告警添加行、提醒、链接、强调或 HTML。其中的裸 URL 仍可能被会识别链接的渲染器变成链接，这时显示的就是这个 URL 本身。Wow 的 JSON 还在 `entry` 中原样携带这个条目：从摘要里复制的 ID 在每个 `<` 之后带着那个零宽空格。
