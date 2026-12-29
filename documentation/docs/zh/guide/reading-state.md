---
title: 读取状态
description: 通过 HTTP 或 Kotlin 读取聚合最新状态、历史版本与时刻状态、提交轨迹、ETag 缓存以及写后即可查。
outline: deep
---

# 读取状态

无需编写任何查询处理器或仓储代码，每个聚合开箱即支持通过 HTTP 与 Kotlin `QueryApi` 读取最新状态、回溯任意历史版本或时刻、查看完整提交轨迹、使用 ETag 缓存，并保证“写后即可查”一致性。（按字段条件检索多个聚合见[查询快照](./queries)。）

## 经 HTTP {#over-http}

| 请求 | 返回内容 |
| --- | --- |
| `GET /<context>/<aggregate>/{id}/state` | 最新状态 |
| `GET /<context>/<aggregate>/state` | 调用方自己的聚合最新状态（适用于以所有者 ID 为聚合 ID 的聚合） |
| `GET …/state?version=n` | 版本 `n` 的历史状态 |
| `GET …/state?at=<instant>` | 截至指定 ISO-8601 时刻最后一次提交后的状态（`+` 须编码为 `%2B`） |
| `GET …/state?minVersion=n` | 达到版本 `n` 或更新的最新状态（写后即可查） |
| `GET …/state/trace?from=&to=&limit=` | 从版本 `from`（默认 `1`）到 `to`（最新）的提交列表，最多 `limit` 条，每条包含事件与提交后状态 |

- **以所有者 ID 为聚合 ID 的聚合：** 所有读取端点（含 `?version=`、`?at=`、`?minVersion=` 与 `/state/trace`）均可省略 `{id}`，默认取调用方作用域的所有者作为聚合 ID。无所有者的调用方必须显式提供 `{id}`（否则返回 `400 wow.query.malformed`），未认证请求返回 `401 wow.auth.unauthenticated`（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。
- **状态响应结构：** 与快照查询记录一致，包含 `tenantId`、`aggregateId`、`version`、`ownerId`/`spaceId`（无时为 `null`）、`deleted`、本次读取校验所依据的声明式 `access` 属性（[见下文](#who-sees-a-state)；快照查询需待访问遍历完成后才持有）、`firstEventTime`、`lastEventTime`、`operator`、`firstOperator`、`schedules` 以及 `state`（[查询语言](../reference/query-language#field-paths)）。
- **轨迹响应结构：** 返回 `{"ref", "commits", "next"}`。每条提交与事件查询记录一致（`aggregateId`、`tenantId`、`version`、`commitTime`、`commandId`、`requestId`、`commandType`、`ownerId`、`spaceId`、`operator`、含提交时刻内置 `owner`/`space` 的 `access` 及 `events`），外加提交后的 `deleted` 与 `state`；`next` 为下一页起始 `from` 版本，到达末尾（聚合头部或更早的 `to`）时为 `null`。对可见聚合，`from` 超出头部返回 `200`、`commits: []` 与 `next: null`，以区分历史末尾与不存在/被隐藏的聚合（`404 wow.aggregate.not-found`）。
- **快照与日志重放：** 最新状态优先读快照；在首个快照生成前、关闭快照时，或快照由旧节点写入且略过了本节点认识的事件字段时（[旧节点怎样对待新字段](./event-evolution#what-an-older-node-does-with-a-new-field)），则重放日志并触发后台重写快照。若某类型的快照存储与事件日志分开，最新状态会先用日志核对快照（因此日志不可用时读取失败）；快照与日志不一致、超前于日志（例如只恢复了两者之一）或无法解码时，改为重放日志，并触发后台刷新。已删除聚合仍可读出，且 `deleted` 为 `true`。

## 谁能看到状态 {#who-sees-a-state}

每次状态读取都严格按调用方视角判定可见性：

- **租户与作用域：** 使用调用方租户（具备跨作用域权限时取 `Wow-Scope`）。超出作用域或被访问策略隐藏的状态统一返回 `404 wow.aggregate.not-found` 且不泄露任何内容（仅审计日志记录原因）。需注意，该 `404` 旨在防止内容泄露而非防御时序或容量侧信道：响应耗时（如 `?minVersion=` 对隐藏聚合立即返回而对不存在聚合等待 `wow.query.state.min-version-wait`，且追赶耗时随滞后量变化）或容量/重放/历史错误（`429 wow.query.busy`、`400 wow.query.invalid` / `replay-too-long`，或无快照且日志缺失版本或同一版本存在多条时的 `500 wow.aggregate.history-incomplete`）仍可能区分隐藏与不存在的聚合。常规作用域对 `Ownership.OWNER` 校验所有者+空间，对租户级聚合仅校验空间（[谁能读取它](./ownership#who-reads-it)）；配置了访问策略时由策略接管判定（[策略在哪里生效](./ownership#where-a-policy-applies)）。直接拒绝调用方的读取授权器（如角色校验）返回 `403 wow.auth.forbidden`。
- **历史读取按当前头部鉴权：** `?version=`、`?at=` 与 `/state/trace` 始终基于聚合**此刻**的状态鉴权——将最新状态用日志追赶一次（不等待）后校验调用方。当前有权读取者可见完整历史，无权者任何历史版本均不可见；超出该头部的提交绝不返回。若追赶需重放超过 `wow.query.state.max-replay` 次提交，则退回检查已存储快照：隐藏的调用方返回 `404 wow.aggregate.not-found`，可见调用方返回 `400 wow.query.invalid`（`replay-too-long`，不绑定参数）直至快照追上或重建（遇到状态 schema 不匹配的快照会触发后台重建，不认识新事件字段的旧节点除外）。无快照且日志超过重放上限的聚合，会在鉴权前对所有调用方返回该 `400`。
- **访问属性实时派生：** 访问策略依据最新状态实时派生的属性判定（与命令一致），因此派生逻辑变更在状态读取上立即生效，而快照查询需待访问遍历重新盖章后生效（[重建与重放](../operate/replay#access-attributes)）。对声明了访问属性的类型，以下三种快照绝不按其已存属性判定，最新状态及已达标的 `?minVersion=` 读取会改为重放日志（受 `wow.query.state.max-replay` 限制）：（1）另一状态修订号的快照（待重建或重试停放后更新）；（2）滚动升级期间同修订号但不同 schema 的快照（待下次提交、重建或在认识全部字段的节点重放后更新）；（3）无法解码的快照（重放时计入 [`wow.snapshot.rejections`](../reference/observability#metrics) 并触发后台重写；若重放得到的状态仍无法解码，则该行保持原样，在其变化之前不再重试）。若派生逻辑抛出异常，读取以 `500` 失败。历史读取始终重放至头部并实时派生，因此提升状态修订号并收窄权限时对历史读取立即生效。
- **脱敏与日志完整性：** 状态与轨迹中的所有事件均遵循与快照查询一致的 `@Sensitive` 脱敏规则（[脱敏与可见性](../reference/masking-and-visibility)）。若状态或轨迹读取在事件日志中遇到缺失或重复提交，一律返回 `500 wow.aggregate.history-incomplete` 并写明聚合与版本，绝不伪装为 `404` 或空轨迹（[故障排查](../operate/troubleshooting#queries-are-refused-or-slow)）。

## 用 ETag 缓存 {#cache-with-etags}

状态响应携带 `ETag: "<version>-<digest>"`，其中 `<digest>` 是当前调用方所见响应体的哈希。请求携带匹配的 `If-None-Match` 时返回 `304 Not Modified`。即使版本号相同，只要调用方所见内容发生变化（如快照重建、升级或脱敏规则调整），标签也会随之更新。

## 写后即可查 {#read-your-own-write}

将命令结果返回的版本号传入 `GET …/state?minVersion=7`，节点会等待最新状态达到该版本（必要时用日志追赶落后快照）。可见性按以下严格顺序判定：

1. **先校验最新状态：** 调用方可见且版本已不低于 `minVersion` 时立即返回。
2. **隐藏且落后于 `minVersion`：** 若最新状态为落后快照且对调用方隐藏，节点不等待并立即用日志追赶一次后重检（使转让归属等授权变更立刻生效）。若仍隐藏——或已达 `minVersion`、无快照、或追赶超 `wow.query.state.max-replay`——立即返回 `404 wow.aggregate.not-found`，既不等待也不泄露日志长度。
3. **可见但落后于 `minVersion`：** 最多等待 `wow.query.state.min-version-wait`，结束后在到达的状态上重检。若仍未达到版本，返回 `409 wow.query.min-version-not-reached` 并附带当前 `version` 与 `Retry-After`（若调用方已失去可见性则返回 `404`）。尚无任何提交的聚合会让所有调用方等待，因此响应耗时可能区分不存在与被隐藏的聚合（[见上文](#who-sees-a-state)）。

使用默认 `snapshot` 等待的命令在快照更新后才返回（[等待结果](../concepts/waits)）。经命令主题或内部端口在 `committed` 返回的对端命令（[等待能跟到哪里](./calling-services#how-far-a-wait-goes)），点查请配合 `minVersion`，列表查询则待对端写入快照后可见。

## 重放有上限 {#replaying-is-bounded}

快照仅保存最新状态，因此读取旧版本、历史时刻、轨迹，以及无快照/落后快照的最新状态时需从日志重放，受日志存储查询舱壁保护（满载返回 `429 wow.query.busy`），单次最多重放 `wow.query.state.max-replay` 次提交（默认 `10,000`）。超限请求返回 `400 wow.query.invalid`（在对应参数上标记 `replay-too-long`）。轨迹默认每页 100 次提交，上限 1,000 次。调用方鉴权始终优先于额外重放。

- **设立上限的原因：** 防止对长生命周期聚合的一次历史读取拖垮服务节点。
- **何时调高：** 若审计等业务确需读取极深历史状态，可调高 `wow.query.state.max-replay` 并评估单次重放开销。
- **不受限的场景：** [查询事件流](./event-queries)按页直接读取事件记录，不重放状态，无此上限限制。

## 在 Kotlin 中 {#in-kotlin}

注入宿主的 `QueryApi` Bean，通过 `of(caller)` 绑定调用方即可直接读取状态：

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#read -->

```kotlin
// The ordering api's generated view of the order's state: the read finds the aggregate from it.
val orders = basket.bean<QueryApi>().of(alice).snapshots<OrderStateView>()
val state = checkNotNull(orders.state("client-alice-1"))
state.scope.ownerId.assert().isEqualTo("alice")
state.state.items.single().productId.assert().isEqualTo("mug")
state.state.totalAmount.assert().isEqualByComparingTo("17.00")
// The ordering on the memory backend serves its snapshot queries too: alice lists her one order. The submission
// was answered at its commit, so the list holds the order once its snapshot is written: the test polls for it.
eventually("alice's order listed") { orders.list(ListQuery.of(MatchAllFilter)).toList().size == 1 }
// A projection leaves out fields the view requires: it reads the rows as JSON.
val statuses = listQuery { projection { include(EshopOrderingContract.Order.STATE__STATUS) } }
val projected = orders.dynamic<ObjectNode>().list(statuses).toList().single()["state"]
projected.propertyNames().asSequence().toList().assert().containsExactly("status")
// Bob, another buyer, sees none of it.
val bob = Caller.of(scope = Scope("bob"), subject = "bob")
basket.bean<QueryApi>().of(bob).snapshots<OrderStateView>().state("client-alice-1").assert().isNull()
```

- **强类型与动态读取：** 本地聚合用 `snapshots<ProductState>()`，对端聚合用 `snapshots<OrderStateView>()`（生成的 `<State>View`，自由结构字段为 `ObjectNode`），无类型读取用 `snapshots(type)`。带字段投影的查询必须通过 `dynamic<ObjectNode>()`（或 `Map`/自定义投影类）读取，避免缺失必填字段导致视图反序列化失败。
- **可见性与 `minVersion`：** 聚合不存在或不可见时 `state(id)` 均返回 `null`。`state(id, minVersion)` 遵循 `?minVersion=` 规则（[见上文](#read-your-own-write)）：对应 `404` 时返回 `null`，对应 `409` 时抛出 `MinVersionNotReachedException`。
- **受信任模式与处理器上下文：** `NodeQueryApi.trusted()`（仅宿主 Bean 提供，远程 `QueryApi` 客户端无此方法）绕过租户、作用域与调用方策略——仅限系统任务，严禁用于带调用方的请求。在 Saga、投影和反应器中，`context.queries` 可读取当前提交所属租户的全部数据，不受所有者、空间、属性或角色限制。
- **对端读取：** 配置在 `wow.peers` 中的对端使用完全相同的 API 透明经 HTTP 读取（[配置经 HTTP 访问的对端](./calling-services#configure-a-peer-over-http)）。

同一个 `QueryApi` 也支持完整的快照条件查询：见[查询快照](./queries)。
