---
title: 读取状态
description: 经 HTTP 或在 Kotlin 中读取聚合的状态：某个版本或某个时刻的状态、追溯它的历史、用 ETag 缓存，以及写后即可查。
outline: deep
---

# 读取状态

每个聚合的状态都可以按 ID 读取，不需要任何配置：最新状态、任意较早版本或时刻的状态，以及导致它的提交历史。本页经 HTTP 和在 Kotlin 中读取状态。要按字段查找聚合，则查询快照：见[查询快照](./queries)。

## 经 HTTP {#over-http}

| 请求 | 返回 |
| --- | --- |
| `GET /<context>/<aggregate>/{id}/state` | 最新状态 |
| `GET /<context>/<aggregate>/state` | ID 即所有者 ID 的聚合中，调用方自己那个的最新状态 |
| `GET …/state?version=n` | 版本 `n` 的状态 |
| `GET …/state?at=<instant>` | 在某个 ISO-8601 时刻或之前最后一次提交之后的状态（`+` 要写成 `%2B`） |
| `GET …/state?minVersion=n` | 版本 `n` 或更新的最新状态：写后即可查 |
| `GET …/state/trace?from=&to=&limit=` | 从版本 `from`（1）到 `to`（最后一个）的提交，至多 `limit` 个，每个带着它的事件和它之后的状态 |

ID 即所有者 ID 的聚合的每种读取，包括 `?version=`、`?at=`、`?minVersion=` 和 `/state/trace`，也都可以不带 ID：它的 ID 是调用方读取所在作用域的所有者。没有所有者的调用方要指明 ID；不指明时得到 `400 wow.query.malformed`，未认证的调用方得到 `401 wow.auth.unauthenticated`（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。

状态返回快照查询为该聚合返回的记录：`tenantId`、`aggregateId` 和 `version`；`ownerId` 和 `spaceId`，没有时为 `null`；它的 `deleted` 标记和声明的访问属性 `access`（即判定该读取所依据的属性，[见下文](#who-sees-a-state)；访问遍历进行期间，快照查询的记录要等遍历到达后才持有它们）；`firstEventTime` 和 `lastEventTime`；`operator` 和 `firstOperator`，即发送它最后一条和第一条命令的调用方；`schedules`，它按键保存的定时计划，各带其规则；以及 `state` 本身。[查询语言](../reference/query-language#field-paths)说明了每个字段。轨迹返回 `{"ref", "commits", "next"}`：每次提交采用与事件查询相同的记录结构（`aggregateId`、`tenantId`、`version`、`commitTime`、`commandId`、`requestId`、`commandType`、`ownerId`、`spaceId`、`operator`、包含该次提交时内置 `owner` 与 `space` 的 `access` 以及 `events`），外加该次提交之后聚合的 `deleted` 标记与 `state`；`next` 为下一页的 `from` 版本，到达轨迹末尾（聚合头部，或更早的 `to`）时为 `null`。对调用方可见的聚合，`from` 超过头部时返回 `200`、`commits: []` 与 `next: null`，从而将历史的末尾与不存在或被隐藏的聚合（`404 wow.aggregate.not-found`）区分开来。

最新状态就是快照；在聚合的第一个快照之前，或者它的快照关闭时，则是重放它的日志。快照由旧节点写下、略过了这个节点会读的事件字段时，也是重放日志（[旧节点怎样对待新字段](./event-evolution#what-an-older-node-does-with-a-new-field)）；这次读取会让这份快照在后台重写，之后的读取就由它回答。已删除聚合的状态与其他状态一样可读，只是设置了 `deleted`。

## 谁能看到状态 {#who-sees-a-state}

状态按它的调用方所看到的样子读取：

- 租户是调用方的租户，或者对被允许跨作用域行事的调用方，是 `Wow-Scope` 指明的租户。
- 不在调用方作用域之内的状态，或者其聚合的访问策略对调用方隐藏的状态，都返回 `404 wow.aggregate.not-found`，不透露状态的任何内容；只有审计知道原因。这里的 `404` 是不泄露内容的规则，而不是抗时序或容量侧信道保证：调用方仍可能通过响应时间（例如 `?minVersion=` 对隐藏的聚合立即作答，而不存在的聚合会等待 `wow.query.state.min-version-wait`，且有上限追赶的耗时随滞后程度变化）或容量与重放状态码（日志存储的查询舱壁已满时的 `429 wow.query.busy`，或聚合没有快照且日志超过 `wow.query.state.max-replay` 时的 `400 wow.query.invalid` / `replay-too-long`）区分隐藏的聚合与不存在的聚合。对 `Ownership.OWNER` 的聚合，作用域是调用方的所有者和空间；对属于租户的聚合，只是它的空间（[谁能读取它](./ownership#who-reads-it)）；有策略时由策略代替它判定（[策略在哪里生效](./ownership#where-a-policy-applies)）。直接拒绝调用方的读取授权器，例如角色检查，改为返回 `403 wow.auth.forbidden`。
- 较早版本或某一时刻的状态，以及轨迹，都按聚合现在的样子读取：在聚合日志头部的状态上检查调用方，即把它的最新状态用日志追赶一次、不等待，不论落后的快照显示什么。所以能读这个聚合的调用方读得到它的全部历史，包括它能读之前记录的版本；不能读的一点也读不到，即使是它曾经能读的版本。头部之后的提交一概不答：轨迹到头部为止，更晚的版本答不存在，更晚的时刻答头部的状态。追赶会重放超过 `wow.query.state.max-replay` 次提交时（快照落后日志超过这么多，或者快照已不适合模型、要从版本 1 追赶），就到不了头部：这时在存下的最新状态上检查调用方，这是节点唯一能读的状态。它对其隐藏聚合的调用方得到 `404 wow.aggregate.not-found`；让其看到的调用方得到 `400 wow.query.invalid`（`replay-too-long`，不指向任何参数），直到快照追上来或重建。因快照属于另一个状态模式而被拒绝的读取，自己就会让它在后台重建，之后的读取便能得到回答；不认识某个事件字段的旧节点除外，它不改动新节点写的快照（[旧节点怎样对待新字段](./event-evolution#what-an-older-node-does-with-a-new-field)）。没有快照、日志又长于这个上限的聚合无法在上限内读出：每个调用方在受检之前就得到这个 `400`，与读取它的最新状态一样。
- 访问策略按最新状态现在派生出的属性检查，与命令一样，不论快照存下的是什么：派生方式改变之后，状态读取立即随之改变，而查询要等访问遍历为历史重新盖章后才改变（[重建与重放](../operate/replay#access-attributes)）。节点从它能读回为自身状态的快照派生这些属性，与执行命令时一样。有三种情况保留快照存下的属性，与快照查询一样。另一个状态修订号的快照保留它们，直到该修订号的重建把它重写（被搁置的快照要等到它的条目被重试），所以同时提高状态修订号并收窄访问的版本，要等重建完成才生效，而不是立即生效。同一修订号下另一个状态模式的快照（此后新增了属性，或滚动升级期间较新版本删除了某个属性）保留它们，直到它被重写：该聚合下一次提交、重建，或者在认识其全部事件字段的节点上，一次不得不重放日志的加载或历史读取之后。状态无法解码的快照也保留它们，但加载不会让它重写：每次未命中缓存的加载都重放日志。派生在快照状态上抛出异常时，读取失败（`500`）：无法判定谁能看到这个状态。这三种情况都属于读取最新状态，以及快照已达到所需版本时的 `?minVersion=` 读取。历史读取在日志头部的状态上检查，这个状态在任何情况下都由节点重放并按现在派生：同时提高状态修订号并收窄访问的版本，对历史读取立即生效；不适合模型的快照要从版本 1 追赶，所以在快照重建之前，超过 `wow.query.state.max-replay` 的历史读取会被拒绝；派生在这个状态上抛出异常时，读取同样失败（`500`）。
- 每个状态，以及轨迹中的每个事件，都像快照查询那样脱敏。
- 需要的提交在事件日志中间缺失时，状态读取与轨迹以 `500` 失败，绝不回答不存在或空轨迹（[故障排查](../operate/troubleshooting#queries-are-refused-or-slow)）。

## 用 ETag 缓存 {#cache-with-etags}

状态返回 `ETag: "<version>-<digest>"`，digest 是调用方所读到的响应体的哈希。带着指明这个标签的 `If-None-Match` 的请求，返回 `304 Not Modified`。只要调用方读到的内容变了，标签就会变，即使版本相同：例如快照重建、升级或脱敏规则改变之后。

## 写后即可查 {#read-your-own-write}

发出命令后想看到它效果的客户端，用命令结果给出的版本来读取：`GET …/state?minVersion=7`。节点在状态达到这个版本后返回最新状态，必要时用日志把落后的快照追上来。谁能看到它，按以下顺序判定：

- 与每种状态读取一样，先在最新状态上检查调用方。调用方能看到且已达到这个版本的状态，就是答案。
- 对调用方隐藏聚合、且是落后于这个版本的快照的最新状态，用日志追赶一次，不等待，再在追上的状态上检查调用方：让调用方得以看到聚合的写入（例如把聚合转让给调用方）立即可见。追上的状态仍对其隐藏的调用方、在已达到这个版本或本身就是日志（没有快照）的最新状态上被隐藏的调用方，以及追赶会重放超过 `wow.query.state.max-replay` 次提交的调用方，立即得到 `404 wow.aggregate.not-found`：他们从不等待，也从不得知日志有多长。
- 能看到落后于这个版本的状态的调用方，等待这个版本，并在等待结束时的状态上受检。在 `wow.query.state.min-version-wait` 之内没有提交到这个版本时，返回 `409 wow.query.min-version-not-reached`，带上那个状态的 `version` 和 `Retry-After`；那个状态对调用方隐藏聚合时，返回 `404`。还没有任何提交的聚合，每个调用方都要等待，因此响应时间可以区分不存在的聚合与被隐藏的聚合（[见上文](#who-sees-a-state)）。

等待快照的命令（即默认的等待）在快照包含它的提交之后才返回，所以紧接着的读取就能看到它（[等待结果](../concepts/waits)）。经命令主题或内部端口发往其他服务的命令，在提交时就返回（[等待能跟到哪里](./calling-services#how-far-a-wait-goes)）：用 `minVersion` 读它的状态；列表要等它的快照写入之后才包含它。

## 重放有上限 {#replaying-is-bounded}

只有最新的状态保存在快照里。读取较旧的版本、某个时刻或轨迹，要从日志的第一个版本开始重建它回答的状态，因为快照已在它之后。这样的读取，以及从日志读出的最新状态（在第一个快照之前、快照关闭或快照略过了字段时，或为 `?minVersion=` 或历史读取追上落后的快照时），在聚合日志存储的查询舱壁下运行（满了时返回 `429 wow.query.busy`），并且最多重放 `wow.query.state.max-replay` 次提交，默认 10,000：更远的状态返回 `400 wow.query.invalid`，violation 为 `replay-too-long`，位于要求重放的那个参数上。轨迹默认每页返回 100 次提交，最多 1,000 次。在重放其他任何东西之前，先检查调用方。读取最新状态（包括 `?minVersion=`）时在最新状态上检查：在第一个快照之前或快照关闭时，这个最新状态本身就是重放的日志；它对其隐藏的调用方不会让节点再多读什么，[上文](#read-your-own-write) `?minVersion=` 读取的那一次有上限的追赶除外。读取历史时在用日志追赶一次之后的状态上检查（[上文](#who-sees-a-state)），对其隐藏聚合的调用方只让节点读这一次追赶。

- **为什么有上限。** 否则一次对长寿聚合旧状态的读取，就会在提供它的节点上重放它的全部历史。
- **何时调高。** 需要读取长历史中很早状态的部署（例如查看某个聚合第一万个版本的审计视图），调高 `wow.query.state.max-replay`；每次这样的读取最多付出那么多次提交的代价。
- **它不限制什么。** 事件：一个聚合的事件历史无论多长，都经事件查询分页读取（[查询事件流](./event-queries)）。受限的只有重放日志的读取：较旧版本或某个时刻的状态、带有每次提交之后状态的轨迹，以及从日志读出的最新状态。

## 在 Kotlin 中 {#in-kotlin}

宿主提供一个 `QueryApi` Bean。用 `of(caller)` 选择调用方，然后按 ID 读取状态：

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

- `snapshots<OrderStateView>()` 读取另一个上下文的聚合，状态解码为它 api 生成的视图（`<State>View`，状态的字段；自由结构的内容为 `ObjectNode`）；`snapshots<ProductState>()` 读取本服务的类型，状态解码为这个类。`snapshots(type)` 按名字读取一个类型，状态为 JSON。
- 类型化的读取读整个状态。投影字段的查询用 `dynamic<ObjectNode>()`（或 `Map`，或投影字段组成的类）读取它的行：投影会去掉视图要求的字段。
- 对调用方不能看到的状态，`state(id)` 返回 `null`，与不存在的状态一样。`state(id, minVersion)` 用于写后即可查，与 `?minVersion=` 遵循同一规则（[上文](#read-your-own-write)）：路由返回 404 时它返回 `null`，路由返回 409 时它抛出 `MinVersionNotReachedException`。
- `trusted()` 在节点的 `NodeQueryApi` 上（宿主 Bean 的类型；客户端的 `QueryApi` 没有它），以受信任的代码读取：不受任何租户、所有者或空间限制，读取调用方的策略（例如角色检查）也不适用。把它用于系统任务，绝不要用于有调用方的请求。
- 列在 `wow.peers` 下的对端，用同样的调用经 HTTP 读取（[调用其他服务](./calling-services#configure-a-peer-over-http)）。
- 在 Saga、投影或反应器中，`context.queries` 读取正在处理的这次提交所在的整个租户：不受所有者、空间、属性或角色限制。

同一个 `QueryApi` 也执行快照查询：见[查询快照](./queries)。
