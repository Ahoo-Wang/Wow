---
title: ops 服务与控制台
description: 部署 ops 服务，把每个服务的失败台账与静态拓扑接到它上面，并用它的控制台查看拓扑，以及查找、重试和跳过停放的聚合。
---

# ops 服务与控制台

传统 Kafka 消费组长期受困于**队头阻塞（Head-of-Line Blocking）**：单条“毒丸”消息就能卡死整个分区，连带阻塞后面成千上万个健康实体。Wow 在订阅内核层通过**按聚合粒度停放（Per-Aggregate Parking）**彻底解决了这一问题——仅将反复失败的单个聚合隔离进本服务的持久失败台账，同分区内其余聚合照常高速消费（[订阅、失败与重放](../concepts/subscriptions#failures-park-one-aggregate)）。

**ops 服务与控制台**将全平台各服务的失败台账与静态限界上下文拓扑汇聚到统一控制面，帮助运维团队：

- **精准排障与外科手术式处置**——跨服务聚类失败、查看精确停放版本与错误摘要，对单个或批量聚合执行重试、跳过或动态调整退避策略；
- **可视化全链路服务拓扑**——实时浏览同步上来的 L1 跨上下文协作地图，并下钻至 L2 聚合/处理器级因果链；
- **高并发下安全防误操作**——每个动作都指明它针对哪一次停放（`parkingId`），绝不会误跳过运维未曾查看的新事件或修改已过期的停放记录。

## 它们怎样协作 {#how-it-fits-together}

```mermaid
sequenceDiagram
    autonumber
    participant S as 所属服务
    participant K as Kafka
    participant O as ops 服务
    actor Op as 运维人员
    S->>S: 在本地失败台账中停放单个聚合
    S->>K: 上报停放记录（wow.ops.commands）
    K->>O: 汇总展示停放聚合条目
    Op->>O: 执行重试、跳过、标为可恢复或调整重试规格
    O->>K: 下发系统命令 wow.ledger.*（wow.<context>.commands）
    K->>S: 在所属服务本地台账执行动作
    S->>K: 回报执行结果
    K->>O: 更新为已解决，或记录拒绝原因
```

- **失败台账与自动重试保留在各所属服务本地。** 停放记录必须与检查点同等可靠，因此每个服务都在自有存储中保存台账并独立调度自动重试，不依赖 ops 服务是否在线。
  - 分区属主节点每 10 秒扫描一次到期重试（`wow.subscription.parked.scan-interval`）。
  - 默认策略：最多重试 `10` 次（`max-retries`）、首次退避 `3m`（`initial-backoff`，此后每次翻倍）、认领租期 `2m`（`claim-ttl`，防止分区迁移时重复触发重试，不中断在途执行）。可按订阅覆盖 `wow.subscriptions.[<context>.<processor.function>].parked.*`（[停放的聚合](../guide/failures#parked-aggregates)）。
  - ops 服务本身不执行重试，只负责全局聚合展示与向所属服务下发运维指令。
- **服务自动向 ops 发布台账。** 服务在聚合停放、重试耗尽、重试成功解决条目、执行运维动作后以及每 30 秒一次的扫描（`wow.ops.publish.interval`）中补发新增、变更、已解决与未确认条目。未能送达的解决记录会一直重发到 ops 收下为止。仍有两种罕见情况会让已解决的条目在 ops 中继续显示为停放：告知过 ops 这次停放的节点在送出解决记录之前全部停止；或分区换属主后，新属主在自己的发布器扫描列出某次停放之前，就（因排队中的跳过或一次重试）结束了这次停放。对这样的条目执行一次运维动作即可干净关闭：所属服务会答复它已不再持有该次停放，不会重新处理任何事件。新增或变更条目会在 5 分钟后再确认一次（以修复丢失、乱序记录及宿主重试规格回滚），未变且已送达的条目按 24 小时错峰对账重发。ops 从不自发自身上下文条目，ops 自身的停放条目请直接通过其 `/wow/ops/parked` 路由查看。
  - 默认 `wow.ops.publish.enabled: auto`：只要传输层存在 ops 命令主题（启动时及每 `wow.kafka.topics.partition-refresh-interval` 即 30 秒检查一次），即自动开启发布并记录 `ops takes the failure ledger now: <service> publishes it (the ops publication).`（主题消失时记录 `ops does not take the failure ledger: <service> stops publishing it.`）。当 `auto` 发现主题缺席后重现时，存量条目会立即重发；若仅重建 ops 数据库或在两次检查间隙重建了主题，自动追平最多需 24 小时，重启所属服务可立即补发。
  - 无主题传输时 `auto` 静默不发；`true` 强制发布（无传输则拒启）；`false` 彻底关闭。
- **所属服务执行 `wow.ledger.*` 系统命令。** 运维人员在控制台下发动作后，ops Saga 通过所属服务的命令主题投递 `wow.ledger.*` 命令，由所属服务操作本地台账并回传新状态或拒绝结果。
  - 执行完成前条目显示“已请求”；若所属服务已不再持有该次停放，仅将该次停放标为已解决，绝不影响更新的停放。
  - 开启台账发布的服务，只要启动时其命令主题已存在且分区数等于 `wow.log.partitions`，即便关闭了 `wow.kafka.command-intake.enabled`，也会通过 `wow.ledger.commands`（从主题末尾起）自动消费台账命令（若启动后才建好或修正主题，请重启节点并重发先前动作）。仅接受来自 `wow.ops.publish.context`（默认 `ops`）上下文 Saga 的指令。
- **ops 主动从已列服务的 `Manifest` 拉取静态拓扑。** ops 每 5 分钟（失败时每 1 分钟重试）向 `wow.peers.<context>` 中列出的对端内部端口拉取 `GET /wow/manifest`（需配置 `contract: manifest` 与内部端口 `url`），结合自身持有的本地 `Manifest` 映射并记录到 `ops.topology`，不阻塞任何服务启动。
  - 拉取失败时保留已记录的旧拓扑，`opsTopology` 健康项报告 `DEGRADED` 并列出失败上下文（不影响就绪探针），`GET /ops/topology-reads` 同时给出本节点内存中每个上下文的最近成功读取时间与失败码（重启后首次读到前未知，多副本返回的时间可不同）。
  - 对端滚动升级期间，相邻两次拉取落在新旧副本上可能多出几条拓扑事件，待全部副本升级完成后收敛。
  - 若上下文仍在 ops 的 `wow.peers` 列表中且服务正常应答，移除后会在下一次成功读取时重新出现；下线时请先将其从 ops 的对端列表中删去。

ops 服务中每条记录对应“某订阅下的一个停放聚合”，共有四种状态：

| 状态 | 含义 |
| --- | --- |
| `scheduled` | 已停放；所属服务正按指数退避自动重试 |
| `exhausted` | 自动重试次数已耗尽，等待运维人工介入 |
| `unrecoverable` | 已被标记为不值得自动重试，或属于仅可跳过（`skipOnly`，错误类型 `skip-only`——来源已不再保留停放位置，或记录的是无命令主题、未保存命令体的 `accepted` 失败命令 `wow.commands.accepted`） |
| `resolved` | 已解除停放（重试成功或已跳过）。仅在 ops 历史中留存；条目记住最近 16 个已解决的 `parkingId`，旧停放的迟到记录不会重开它，新的停放会重新打开 |

## 部署 {#deploy-it}

ops 服务是运行在 MongoDB + Kafka（或 PostgreSQL）上、前置 CoSec 网关的标准 Wow 服务，以静态资源托管控制台。[`deploy/ops`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/ops) 提供了与 eShop 对齐的双节点 Helm 配置（[Kubernetes](./kubernetes)）：

1. 构建内置控制台的镜像（或使用官方发布镜像）。
2. 准备 MongoDB 与 Kafka（改用 PostgreSQL 时在 `values.yaml` 后追加 `values-postgres.yaml`）。
3. 预建 ops 上下文主题：`wow.ops.commands` 与 `wow.ops.receipts`，副本因子 `3` 且 `min.insync.replicas=2`（[Kafka › 持久性](./kafka#durability)）；`wow.ops.commands` 分区数必须与 ops 日志一致，`wow.ops.receipts` 分区数至少与 ops 日志一致。`ops.parked` 与 `ops.topology` 均不发布状态主题（在升级后的集群上，旧版本遗留的 `wow.ops.parked.state` 与 `wow.ops.topology.state` 不会阻塞 `wow.kafka.ddl: validate`，待全部 ops 副本完成滚动升级后可直接删除）。
4. 在控制台与 ops 路由前部署 CoSec 网关，由网关校验令牌并透传 `CoSec-Identity`，ops 服务自身不持密钥（[保护部署](./security#put-the-gateway-in-front)）。

同一 Kafka 集群下的各业务服务会在 `wow.kafka.topics.partition-refresh-interval` 内自动上报台账（不需要接入的服务设 `wow.ops.publish.enabled: false`）。确保各业务服务的命令主题在节点启动前已按日志分区数建好，以便 `wow.ledger.commands` 自动挂载（否则建好后需重启节点并重发先前动作）。

静态拓扑由 ops 通过 `wow.peers.<context>`（`contract: manifest` 与目标服务内部端口 `url`，见 [`deploy/ops/values.yaml`](https://github.com/Ahoo-Wang/Wow/blob/main/deploy/ops/values.yaml) 的 `settings.wow.peers`）主动拉取。启用 Kubernetes `NetworkPolicy` 时，请在每个被列服务的内部策略中通过 `networkPolicy.internal.from` 放行 `wow.ahoo.me/service: ops-service`（或与 ops 共用 `partOf: wow-platform`）。

- **生产内存规格：** `deploy/ops/values.yaml` 默认配置为 `requests.memory: 768Mi` / `limits.memory: 1Gi`。在承载 **10 万级及以上事件或停放台账条目**的生产集群中，请将 `wow-ops-server` 至少提升至 **`limits.memory: 2Gi`**（例如 `requests.memory: 1536Mi`、`limits.memory: 2Gi`），避免台账聚合查询或拓扑同步峰值时触发 OOM（[Kubernetes › 内存](./kubernetes#memory)）。

## 谁能做什么 {#who-may-do-what}

运维人员使用 CoSec 访问令牌登录控制台，服务从网关透传的身份中读取租户、主体与角色：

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

- **`ops.operator`：** 可读取 `ops.viewer` 能读取的一切，并可执行台账动作（重试/跳过/标记/调整规格）、移除已下线上下文；ops 服务自身[涉及所有租户的动作](./security#whole-service-actions)也只有它能执行。
- **`ops.viewer`：** 只读查看停放条目、拓扑及其读取新鲜度（`GET /ops/topology-reads`），以及 ops 服务自身的订阅（`GET /wow/ops/subscriptions`）。
- **跨作用域调用方：** 订阅视图与上述动作涉及所有租户，因此 `cosec` profile 也把这两个角色列入 `wow.cosec.cross-scope.roles`。这让 `ops.viewer` 能读取订阅，但不能执行那些动作：它们仍需 `ops.operator`。你在这里另加的跨作用域角色，单凭自身什么都读不到。
- **无角色或无效令牌：** 两者均无的主体，所有读取、查询与服务路由都返回 `403 wow.auth.forbidden`；令牌无效或过期返回 `401` 并退出登录。

**平台租户与内部命令安全边界：**

- **仅限平台角色（`(platform)`）：** 所有租户的停放条目与静态拓扑（`ops.topology`）统一汇入 `(platform)` 租户（[平台角色](./security#platform-roles)）。`ops.operator` 与 `ops.viewer` 仅对 `(platform)` 主体生效——普通业务租户主体即便拥有这两个角色，所有路由也会返回 `403 wow.auth.forbidden`，杜绝租户管理员越权查看他租户故障。
- **启用 CoSec 策略鉴权（`wow.cosec.authorizer.enabled: true`）：** 写操作由策略按动作名裁决（`parked/<id>` 上的 `ops:Retry`、`ops:Skip`、`ops:MarkRecoverable`、`ops:ApplyRetrySpec`；`topology/<id>` 上的 `ops:RemoveTopology`，见[动作名称](./security#action-names)），读操作先经路径策略再校验 `ops.viewer`/`ops.operator`。ops 策略须绑定在 `(platform)` 租户文档中（切勿绑在 CoSec 全局平台文档）。单服务直连路由 `/wow/ops/parked` 按 `wow.ledger.*` 命令授权。
- **内部上报命令严格封禁：** `ops.parked.RecordParked`、`RecordResolved` 与 `RecordActionRefused` 为 `@InternalCommand`（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)），公开端口返 `404`，内部端口对所有外部调用方拒绝（仅台账与 ops Saga 可发）。`ops.topology.SyncTopology` 同样为 `@InternalCommand`（公开 `404`；内部端口仅允许 `Caller.service` 身份，否则 `403`）。

## 使用控制台 {#work-with-the-console}

- **概览：** 每 15 秒自动刷新的全局看板——展示时间窗与累计停放总数、各状态计数（_需要处理_、_计划重试_、_不可恢复_、_已解决_）、停放趋势以及 Top 失败聚类、上下文与订阅。点击任意数字直达对应队列。
- **队列与分析：** 内置视图（_需要处理_、_计划重试_、_不可恢复_、_已解决_、_停放中_、_全部_）与多维分析（_按上下文统计_、_失败集群_、_失败最多的订阅_、_停放趋势_），支持全字段过滤、排序与分组。
- **条目详情：** 展示错误类型（`state.errorType`，含 `skip-only`）与完整脱敏原因（不含堆栈或敏感业务值：[停放的聚合记录什么](../guide/failures#what-a-parked-aggregate-records)）、目标聚合与停放版本、已尝试次数与重试规格、最近一次运维操作及完整时间线。
- **精准处置动作：** 支持单条与批量勾选操作，确认框会按服务、上下文与订阅汇总影响范围：
  - **重试**（填原因）：从停放版本起按序重放该聚合所有未处理事件（含后续新事件）。仅可跳过的条目不提供重试，ops 以 `409 ops.parked.skip-only` 拒绝。
  - **跳过**（填原因）：越过停放事件——仅在确认无需该副作用或已另行补偿时使用。对于 `wow.transport-sink.<aggregate>` 的条目，其他服务永远收不到被跳过的版本且大多无法察觉这个缺口（[Kafka](./kafka#topics)）；尽量避免跳过它，若必须跳过，先列出被扣下的版本，从各服务 Manifest 基线的 `source.context` 与 `source.aggregates`（`source.aggregates` 为空时匹配 `source.context` 的全部聚合）找出所有 Wow 读取方，连同主题 ACL 中列出的外部消费者一并通知核查。
  - **标记为可恢复** 与 **应用重试规格**（最大重试次数、首次退避与认领租期，时长支持 `PT3M`、`3m`、`1h 30m`；表单自行拒绝非法次数；服务端以 `400 wow.command.invalid` 或 `wow.command.malformed` 拒绝非法的次数与时长，表单随之带回并标出被拒绝的字段）。
  - **过期停放防护：** 控制台动作均指明当前展示的停放（`parkingId`，条目详情中可见）。每次停放各有其 `parkingId`，重试失败后的再次停放也不例外；若聚合其间再次停放，ops 返回 `ops.parked.stale`、所属服务返回 `wow.ledger.stale`。直调 ops 跳过接口**必须**传入 `{"parkingId": "<条目的 parkingId>"}`（缺失返回 `400 wow.command.malformed`）；`retry`、`mark-recoverable` 与 `apply-retry-spec` 可省略。空白的 `parkingId` 以 `400 wow.command.invalid` 拒绝。
- **拓扑（`/#/topology`）：** 基于 ops 定期拉取的 `Manifest` 快照（`POST /ops/topology/snapshot/query`）绘制交互式静态限界上下文拓扑，并通过 `GET /ops/topology-reads` 展示各上下文的读取新鲜度：
  - **L1 上下文协作地图：** 呈现全部上下文、读取状态徽标及跨上下文连线（事件流、异步命令 `derives`、同步调用 `calls`、回执、定时调度，以及按类引用的命令与系统命令（`wow.*`）对应的未指明上下文占位），右侧面板查看契约详情与上次读取时间；最近一次读取失败且当前无已加载上下文时，页面提示状态未知而非空引导。
  - **L2 上下文内部拓扑：** 点击「展开内部」查看按对端分组的流入/流出边界（含命令回执，支持一键跳转对端）、聚合卡片（命令 → `produces` → 事件）、`SAGA`/`Projection`/`Reactor` 处理器、搜索（展示前 12 项并标明其余未显示数量）、图层筛选（按钮标明关闭项数，且区分“被图层隐藏”与“确实为空”），选中任意节点即高亮处理器级因果链。
  - `ops.operator` 可移除已下线上下文——请先从 ops 的 `wow.peers` 列表中删去该上下文，否则下一次读取会重新恢复；支持在浏览器导入本地 `manifest.json` 离线预览。
- **跨浏览器共享视图（`view-store-service`）：** 默认（`wow.console.view-store.enabled: false`）保存的视图仅留在本地浏览器，并按调用者（租户与用户）隔离。在 ops 服务端开启 `wow.console.view-store.enabled: true`（前端通过 `GET /console-config.json` 读取），再经网关转发 `/view-store/**`（可选前缀 `wow.console.view-store.base-path`）或设置 `wow.console.view-store.upstream-url` 启用服务端中继（超时 `wow.console.view-store.timeout`，默认 15 秒）。服务端中继会拒绝内部 `Wow-` 请求头、为正常与拒绝应答均附带 `X-Content-Type-Options: nosniff` 与 `Referrer-Policy: no-referrer`，并将致命 JVM 错误直接传播而非转为 `502`。控制台前方的网关须允许匿名访问 `GET /console-config.json`：除 `404` 外的任何读取失败都会阻止控制台启动。

## 不用 ops 服务 {#without-the-ops-service}

单个服务开启 `wow.http.ops.enabled: true`（默认关闭）即可在公开端口直接提供本服务的运维接口：

- **停放条目路由（全部为 `POST` 且参数置入请求体，避免超长租户/聚合 ID 触发网关路径限制）：**
  - `POST /wow/ops/parked/list`（`{"subscription", "after", "limit"}`，均可选）
  - `POST /wow/ops/parked/entry`
  - `POST /wow/ops/parked/retry`、`/skip`、`/mark-recoverable`、`/apply-retry-spec`
  - 请求体以 `{"subscription": "<context>.<processor.function>", "context": "…", "aggregate": "…", "tenantId": "…", "id": "…"}` 定位条目并附带动作参数（`parkingId`，返回的每个条目都带有它；`recoverable`；重试规格）。未知字段及 `Wow-Scope` 均以 `400` 拒绝（租户写在 `tenantId` 中，列表返回调用方可达的全部租户）。
  - 由 `CommandAuthorizer` 按 `wow.ledger.Read` 与 `wow.ledger.*` 授权（未配置授权器时全部返回 `403` 并启动告警），并在询问授权器前先受限于该聚合自身的所有者、空间与 `AccessPolicy` 边界（[授权命令](./security#authorize-commands)）。涉及 `SYSTEM`/`SHARDED` 全租户任务的条目需具备跨作用域权限（[涉及所有租户的动作](./security#whole-service-actions)）。本节点未承载的其他上下文聚合条目无法在此处执行动作，受 `AccessPolicy` 约束但尚无可读状态的条目也不会在此处显示——此类条目请通过 Ops 服务处理。
- **订阅状态视图（`GET /wow/ops/subscriptions`）：** 只读展示服务全部订阅——键、组信息（`service`、`group` 为 `<context>` / `topic:<topic>` / `intake:<context>` 及可选 `incarnation`）、来源（`log`/`topic`）、停放数、各分区位点/头部/积压、`paused`/`throttled`/`stalled`（`stalledFor` 为 ISO-8601 时长，不含聚合 ID）及孤儿检查点（`orphans`）。需跨租户调用方（否则 `403`），按路由 `wow:ops.subscriptions` 授权。
- **按需立即触发定时任务与定时器（`POST /wow/ops/schedules/run-job`、`POST /wow/ops/schedules/fire-timer`）：**
  - `POST /wow/ops/schedules/run-job`（请求体 `{"context", "job"}`，可选携带 `"tenantId"`、`"aggregateIds"`、`SHARDED` 任务的 `"partition"` 以及单次 ISO-8601 时刻 `"now"`）立即触发一次 `@OnSchedule` 任务：不带过滤且存在到期未发 tick 定时器时提交该时间槽的 `wow.schedule.TickJob` 并推进定时器（返回 `dispatched`），其余情况在进程内直接运行处理函数且不移动 tick 定时器（返回 `executed` 或 `no-work`）。
  - `POST /wow/ops/schedules/fire-timer`（请求体 `{"context", "aggregate", "id", "key"}`，可选携带 `"tenantId"` 与 `"now"`）立即认领、发送并结算某个聚合的待发定时器。
  - 由 `CommandAuthorizer`（`decidesOperational`）按 `wow.schedule.RunJob` 与 `wow.schedule.FireTimer` 授权；不带 `tenantId` 运行 `SYSTEM`/`SHARDED` 任务或触发其实例 tick 定时器需跨作用域权限（[涉及所有租户的动作](./security#whole-service-actions)）。

### 查询索引 {#query-indexes}

版本升级会保留被替换的旧查询索引，避免旧节点混跑时查询报错（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb)）。待旧节点全部下线后，在 `wow.http.ops.enabled: true` 下由运维显式清理：

- **清理接口：** `POST /wow/ops/query-indexes/drop-unplanned`，请求体 `{"aggregate": "<context>.<aggregate>"}`，删除调用节点计划中已不再包含的快照与日志受管索引并返回 `{"dropped": [...]}`。
- **安全保护：** 仅当该聚合类型的全部计划索引均已就绪时才执行删除，否则什么都不删并返回 `409 wow.query.indexes-unsettled`（列出缺失/无效/构建中索引；无受管索引返回 `404`）。节点启动日志会列出废弃索引，就绪探针 `queryIndexes` 仅计数不阻塞就绪。PostgreSQL 可查 `SELECT tablename, indexname FROM pg_indexes WHERE schemaname = current_schema() AND indexname ~ '__wq_[0-9a-f]{16}$'` 查看全部受管索引。
- **权限与 DDL 模式：** 按跨租户运维动作 `wow.query.DropUnplannedIndexes` 授权（无运维授权器或单租户调用方均返 `403`）。在 `ddl: validate` 与 `ddl: none` 下不提供此路由。

**本地台账动作的语义与并发规则：**

- **`parkingId` 校验：** `skip` **必填** `{"parkingId": "<条目的 parkingId>"}`（缺失返 `400`）；`retry`、`mark-recoverable` 与 `apply-retry-spec` 可选携带（ops 控制台始终携带）；空白或为 `null` 的一律返 `400`。它从条目读得（`/list` 与 `/entry` 均返回）。若条目已重新停放则返回 `409 wow.ledger.stale`，执行前原子复检确保绝不误丢新停放。等待分区属主处理的挂起请求会在聚合以新的 `parkingId` 重新停放时自动作废（同一次停放仅换分区时保留）。
- **同步执行与异步排队：** 由分区属主节点直接执行时返回 `200`（`resolved`/`parked`）；落在非属主节点或分区迁移途中时，或属主尚未消费到停放版本（且条目并非仅可跳过、主题仍保留该偏移量）时，返回 `202`（`requested`）排队等待属主下次扫描（默认 10 秒）执行。属主执行前以 `claimTtl`（默认 2 分钟）认领，宕机过期后由新属主接手。`mark-recoverable` 与 `apply-retry-spec` 立即落盘。
- **租约过期竞态下不丢事件：** 即使卡顿的旧属主在分区易主后完成了重试或跳过，被拦下的事件也不会丢失——节点在推进检查点前已把拦下区间写入台账，新属主在下一事件到来或扫描时会察觉停放消失，告警后重新停放并重放（至少一次语义；迟到的跳过可能被撤销并重放；源已丢失的保持停放待跳过；仅可跳过条目直接清除）。
- **严禁手工删除台账行——务必使用跳过：** 手工删行会导致被拦事件无人处理，只能等到下一事件或至多 30 次扫描（约 5 分钟）才被察觉补救；若节点在此之前停机或移交分区，事件将永久丢失。
- **线上字段统一小写：** `outcome`、`status`、`request`、`recoverable` 均为小写值。

## 改名与回卷 {#rename-and-rewind}

订阅以 `<context>.<processor.function>` 为唯一身份（优先取 `@Name`，否则取类名/函数名），决定其检查点、停放条目与配置归属：

- **改名等同于全新订阅：** 修改类名、函数名或跨上下文移动处理器都会产生无检查点的新名字——Saga/Reactor 从末尾开始（跳过未处理事件），投影从头重建读模型；旧名字下的停放条目滞留无人消费。
- **用 `@Name` 保留消费位点：** 在改名后的类或函数上标注 `@Name` 钉住原名（不支持别名）。
- **留意孤儿检查点告警：** 节点启动时打印 `Subscription group <group> has checkpoints of subscriptions it no longer has: …`，`GET /wow/ops/subscriptions` 在 `orphans` 中列出。若非有意重置，请立即用 `@Name` 钉回原名。
- **换名是唯一的回卷方式：** 检查点永不回退。需要从更早位点重跑流时，以新名称部署并设置 `wow.subscriptions.[<context>.<processor.function>].start` 为 `beginning`、`end` 或具体时刻（[重建与重放](./replay)）——注意 Saga/Reactor 换名重放会再次触发命令与副作用。

## Webhook {#webhooks}

各服务可在聚合停放或重试耗尽时主动推送实时告警：

- **配置项：** 设置 `wow.ops.webhook.url`、`wow.ops.webhook.format`（`generic` 为 Wow JSON，或 `wecom` 为企业微信机器人）以及 `wow.ops.webhook.events`（`parked` 与/或 `exhausted`）。默认通知器直连目标 URL 并忽略 JVM 代理配置（`NO_PROXY`）；位于出口代理后的服务请自行声明 `WebhookNotifier` Bean，把 Webhook 的 URL 和配置了该代理的 `HttpClient` 交给它，并且不要设置 `wow.ops.webhook.url`：一旦设置，默认通知器会与这个 Bean 同时运行，仍然直连目标。
- **JSON 结构（`generic`）：** `{"event", "service", "group", "incarnation", "at", "entry", "text"}`——`service`/`group`/`incarnation` 与 `GET /wow/ops/subscriptions` 一致（日志组省略 `incarnation`），`at` 及 `entry` 内时间均为纪元毫秒，`text` 为面向人的 Markdown 摘要。
- **Markdown 安全转义与投递诊断：** 拒绝消息可能包含客户端输入（切勿在拒绝消息中放入敏感值）。Markdown 摘要（`text` 与企业微信正文）会将内容压缩为单行、反斜杠转义 CommonMark 行内标记符（`` \ ` * _ ~ [ ] < ``），并在每个 `<` 后插入零宽空格以阻断企业微信 `<@all>` 或 `<font>` 注入（原始未转义 ID 见 `entry`；裸 URL 仍可能被聊天客户端自动识别为链接）。Webhook 投递失败仅记录 HTTP 状态码与响应体长度（或企业微信 `errcode`），绝不回显接收方响应正文。
