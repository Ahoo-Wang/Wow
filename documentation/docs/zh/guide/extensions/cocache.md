---
title: 经 CoCache 共享状态
description: 通过共享双层 CoCache 缓存按生成视图读取其他上下文的聚合状态，由所属服务按版本自动维护，无需手写缓存失效逻辑。
outline: deep
---

# 经 CoCache 共享状态

Saga、名称解析或内部计算经常需要按 ID 高频读取其他上下文的聚合状态；直接反复调用内部 HTTP 会给对端施压，而自己搭缓存又不得不手写脆弱的失效主题与同步逻辑。`wow-cocache` 通过共享双层 [CoCache](https://cocache.ahoo.me/) 缓存（Redis L1 + 各服务本地 L2）彻底省去手写缓存失效的负担：

- **拥有**聚合的上下文在每次事件提交后，按版本顺序自动将状态写入缓存。
- 每个**读方**只需直接注入对应生成视图的 `StateViewCache<V>` 即可读取——无需声明缓存、无需手写订阅，也无需在每个读方各自维护副本。

如果某个服务无法访问共享 Redis，可直接使用[类型化的对端读取](../reading-state) `queries.snapshots<V>()` 获取同一视图——缓存本质上是该读取的加速层。当所属服务开启发布时，命中其写入的条目，延迟仅取决于事件投递（与投影一致）。只要未命中，就由读方回源填充，已发布的类型也不例外：所属服务尚未写入该状态、`wow.cocache.ttl` 到期之后，或条目被驱逐之后。这样读到的状态有多旧，是三者之和：所属服务自身读取的滞后（批量读取的 `current` 列表可能超过一分钟）、加载耗时，以及在缓存中存活的时间（最多 10 秒）。这 10 秒只限制单个条目：下一次未命中仍可能加载到同一版本。详情以及延迟更长的两种边界场景见[生命周期与本地副本](#lifetimes-and-local-copies)。

## 添加模块

<!-- sample: fragment -->

```kotlin
dependencies {
    // 领域模块：缓存的接口，本身没有任何依赖。
    implementation("me.ahoo.wow:wow-cocache-api")
}
```

<!-- sample: fragment -->

```kotlin
dependencies {
    // 服务模块：经 CoCache 的缓存、CoCache 的 starter 与其 Redis 后端。
    implementation("me.ahoo.wow:wow-cocache")
    implementation("me.ahoo.cocache:cocache-spring-boot-starter")
    implementation("me.ahoo.cocache:cocache-redis")
}
```

`wow-cocache-api` 仅包含 `StateKey` 与 `StateViewCache`，因此领域模块引入它时既不会传递 CoCache，也不会引入 Redis。当应用启用了 CoCache 后端（`cocache.backend: redis` 配合 `spring.data.redis.*`，单 JVM 下可用 `memory`）时，`wow-cocache` 会自动开启。该模块基于 CoCache 8（`cocache-core` 已内置挂起视图，无需 `cocache-coroutines`）。请将 CoCache starter 与 `cocache-redis` 声明为 8.2.0 及以上版本：在 Spring Boot 4.2 上，8.1.0 及更早版本的 Redis 后端会拒绝发往 Redis Cluster 各主节点的第一条命令。

## 读取状态 {#read-a-state}

读方注入所属服务 API 模块生成的 `<State>View` 对应的 `StateViewCache`，按租户与聚合 ID 读取：

<!-- sample: fragment -->

```kotlin
@Saga
class PaymentGatewaySaga(
    private val gateway: PaymentGateway,
    private val orders: StateViewCache<OrderStateView>,
) {
    @OnEvent
    suspend fun onPaymentRequested(event: StateTypedEvent<PaymentState, PaymentRequested>): CommandRequest<*> {
        val order = orders.get(event.ref.tenantId, event.ref.id)
        // ...
    }
}
```

当缓存未命中且所属服务当前不可读（网络不可达、本节点无路由或超时），或缓存后端发生故障时，读取会抛出 `StateViewUnavailableException` 并标出对应的键。状态无法解码为读方视图时（例如含有较新的所属服务新增的枚举常量）同样抛出该异常：条目按原版本留在缓存中，供能够解码的读方使用，也不会因此再次回源。其他错误一律原样抛出：读方代码缺陷，或所属服务对状态读取给出的、重试也无法通过的拒绝（例如 403）。

是否对此异常降级由读方按业务决定：仅用于展示名称或描述的辅助读取可以降级；而影响核心决定的读取不应降级，应让异常触发订阅重试并在耗尽后停放。eShop 的支付服务读取订单只是为了填写扣款描述，属于自用。当这次读取因不可用而失败或超时，Saga 改为仅凭订单 ID 扣款，而不让支付阻塞在重试上；缓存未命中时，仍要等待读取返回、失败或超时。它精确捕获 `StateViewUnavailableException`（缓存在每次故障期间仅记录一次日志）：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGatewaySaga.kt#read-order -->

```kotlin
/**
 * The order [orderId] as the ordering's shared cache gives it; null when the cache cannot serve it now (a miss
 * cannot reach the ordering service, finds it overloaded, or times out) or cannot decode it as an [OrderStateView].
 * The charge's description is the saga's own use of the order: without it the saga charges by the order id, instead
 * of blocking the payment on retries. A miss still waits for the read to return, fail or time out. Only such an
 * order falls back, which the cache itself logs: a defect, or a refusal of the ordering service that no retry gets
 * past, fails the handling as any error does.
 */
private suspend fun orderOf(tenantId: String, orderId: String): OrderStateView? = try {
    orders.get(tenantId, orderId)
} catch (_: StateViewUnavailableException) {
    null
}
```

- `get(key)` 与 `get(tenantId, id)` 返回视图；若聚合不存在或已删除，则返回 `null`。键中的租户是聚合自身所属的租户：若所属服务为该类型固定了租户（[固定租户](../ownership#a-fixed-tenant)），就用该固定租户读取，指名其他租户的键读到的是不存在。
- `getAll(keys)` 批量返回已存在聚合的视图：先执行一次缓存批量读取，再就未命中的键向所属服务回源。
  - **未命中的键**按每个租户、每一千个 ID 合并为一次列表查询。仅当所属服务报告 `Wow-Freshness: current` 时，才采信查询返回的行。默认情况下，它表示一分钟的滞后窗口，由周期采样判定：所属服务每 10 秒检查一次读模型是否已追上日志至少一分钟前的位置，并在最长 35 秒内沿用最近一次采样的结论。因此，所属服务仍报告 `current` 时，实际滞后可能超过一分钟。这样读到的状态在写入缓存时可能已有这么旧，之后该条目在缓存中最多再存活 10 秒。这限制的是条目的存活时间，而不是多久能读到更新的版本：只要所属服务仍报告 `current`，之后的未命中仍可能再次填入同一版本。
  - **列表未能确定的键**按 `get` 的方式逐个读取。这些键包括列表没有返回或重复返回的 ID，以及响应不是 `current` 或所属服务拒绝该查询时的全部 ID。因此，聚合不会仅因查询尚未看到它而被当作不存在。
  - **状态读取最多同时 8 个**：这是同一节点上一个缓存的上限，它向所属服务发出的所有状态读取共用这一上限，包括 `get` 未命中时的读取、所有批量中列表未能确定的键，以及批量加载期间被驱逐而需重新读取的键。超出上限的读取等待其中一个结束后再开始。
  - **状态读取返回什么：** 所属服务已提交的快照。以下情况改为重放日志：没有快照；快照由旧节点写入且缺少所属服务会读取的事件字段；类型声明了 `@Access` 属性，而快照属于另一个状态修订号或 schema。对其他类型，较早状态修订号的快照在重建之前按存储内容原样返回（[读取状态](../reading-state)）。
  - **所属服务拒绝或失败时**，结果取决于是哪种读取：
    - **列表**查询遭到重试也无法通过的拒绝（例如 400、403、404、409）时，改为逐键读取状态，每次读取都按所属服务对状态读取的授权与可见性规则单独检查。
    - **状态**读取（无论来自批量还是 `get`）遭到这类拒绝时，原样抛出。
    - 所属服务不可达、无路由或过载（I/O 故障、429（无论是否建议重试）、5xx，以及任何重试可能通过的问题）时，不会逐键读取，整批立即抛出 `StateViewUnavailableException`。
  - **请拆分大批量读取**，尤其是数千个键的批量。所属服务正在重建快照或从副本读取时，每个未命中的键都要向所属服务读取一次。一次调用的加载受三个上限约束：
    - 列表响应超过 HTTP 客户端的大小上限（默认 16 MiB）时，整批不可用。
    - 加载时间超过 CoCache 的租约（默认 10 秒）时，结果照常返回，但不写入共享缓存。
    - CoCache 的 `load-timeout`（默认 30 秒）限制的是一次加载，而不是整个调用。它限制一次读取等待回源加载多久，超时后该读取不可用。每次加载（无论是批量还是单个键）自身也受同样时长的限制，从它开始执行时计时，到时后不再发起新的读取。协程调度器繁忙时，调用方可能在加载开始之前就已超时：这次加载仍会执行，到自身超时为止，并同样占用上述 8 个状态读取的上限。
  - **一次 `getAll` 的耗时可能超过 `load-timeout`。** 批量加载期间被驱逐的键会由各自单独的加载重新读取，每次加载单独计时。在一次加载之内，如果失败可以靠重试通过，HTTP 客户端也可能多次发送同一个查询。

缓存的所有元信息都由视图自动推导，所属服务与所有读方无需任何对齐配置即可无缝协作：

- **缓存名、键与值**：缓存名取自视图 `@StateView` 声明的 `wow.<context>.<aggregate>`；键为 `<tenantId>/<id>`，其中 `%` 和 `/` 与聚合 ref 保持一致地转义为 `%25` 和 `%2F`（确保租户 `a/b` + ID `c` 与租户 `a` + ID `b/c` 绝不冲突）；值为视图 JSON。
- **共用 Redis 时隔离多份日志**：一个键前缀只对应一份事件日志。如果所属服务的两个独立部署共用同一 Redis（例如多地域部署，或开发者各自连本地库），必须为每套环境及其读方配置相同的专属 `cocache.key-prefix`；否则双方会因检测到对方的提交记录而拒绝启动（[见下文](#after-a-restore)）。
- **Spring 与非 Spring 环境**：类路径契约 JAR 中列出的每个视图（位于契约旁的 `META-INF/wow/state-views.txt`，由视图生成插件自动产出）都会自动注册为 `StateViewCache<V>` Bean。在 Spring 之外，可通过 CoCache 的 `CoCacheFactory` 调用 `StateViewCaches.of<V>()` 获取同一缓存：

<!-- sample: fragment -->

```kotlin
val caches = StateViewCaches(CoCacheFactory(runtime)) { queryApi }
val orders: StateViewCache<OrderStateView> = caches.of()
```

在 Spring 应用中，这些缓存由 CoCache starter 的 `CoCacheFactory` Bean 创建，因此会自动应用 CoCache 的全局与单缓存配置；像上面这样直接基于 `runtime` 创建的工厂则不应用外部配置。

缓存未命中时，视图通过节点的类型化查询向所属服务回源：若当前节点承载该聚合则走进程内读取，否则以本服务身份通过 HTTP 访问所属服务的内部端口（[调用其他服务](../calling-services)）。从未创建过的聚合会记入 CoCache 的负缓存（absent cache），有效期不超过同类回源条目的上限。

## 写入状态：所属服务

所属服务在配置中声明需要共享的聚合类型：

```yaml
wow:
  cocache:
    publish:
      - eshop-ordering.order
```

每个列出的聚合类型都会由专属 Sink 订阅 `wow.cocache-sink.<aggregate>` 监听其状态流并写入缓存，与其他订阅一样支持检查点、重试与停放（[处理失败](../failures)）：

- 每次提交在写入后 5 秒内到达 Sink 时，按聚合版本号将最新状态写入缓存，且仅覆盖更旧的版本；距离写入时间达到或超过 5 秒才到达的提交会改为驱逐该键而不写入状态（参见[Sink 落后时](#lifetimes-and-local-copies)）。条目存活期间，重复投递或滚动升级期间旧节点的延迟写入都不会使缓存回退。所属服务写入的条目有效期遵循 `wow.cocache.ttl`；读方回源填充的内容以及驱逐留下的版本屏障最多存活 10 秒。
- 写入后 5 秒内到达的删除提交会写入对应版本的墓碑（tombstone）：读取时返回 `null`，且任何更旧版本的状态都无法将其覆盖；迟到的删除提交则改为驱逐该键。
- 读方回源加载缺失状态时会持有该键在 CoCache 中的租约（lease），而所属服务的写入会直接接管该租约，确保读到旧状态的回源绝不会反向覆盖新版本。
- 写入缓存的状态与直接读取所属服务完全一致：所有 [`@Sensitive`](../queries#describe-what-types-cannot) 字段（无论 `DISPLAY` 还是 `CONFIDENTIAL`）都会经应用自定义的脱敏策略替换为掩码，状态 Schema 未声明的内容（封闭对象中的未知属性、或与 Schema 不符的 JSON 类型值）也会被剔除（[脱敏与可见性](../../reference/masking-and-visibility)、[脱敏止步之处](../queries#where-masking-stops)）。因此，所属服务写入的条目与读方回源加载的条目遵循相同的脱敏口径，Redis 和各节点本地副本中都不会残留原始手机号或密钥。条目在下次提交覆盖或过期前保留写入时的掩码；若新版本收紧了脱敏规则，回源会加载新掩码，而旧条目在失效前仍返回先前脱敏的结果。
- 如果存储中的状态能读入视图，但脱敏裁剪后却无法解码为视图，说明被裁剪掉的字段恰好是视图必需的（即实际 JSON 与 Schema 描述不一致）。Sink 会通过放回被裁剪内容（同时保持敏感值脱敏）来识别这一原因：一旦确认是裁剪导致，且直接读取所属服务也会同样剔除该字段，Sink 会改为驱逐该键而不缓存原始值也不停放——后续读取会直接回源所属服务并复现该错误，绝不会返回过期缓存（驱逐版本在 10 秒内挡住旧值，之后紧随重投的该次提交会再次驱逐），同时不影响同类型其他聚合的正常写入。系统会为该视图记录一次 WARN 日志，脱敏侧的 WARN 日志也会指出具体路径。其他导致视图解码失败的情况（包括脱敏后的掩码值无法被视图反序列化）仍按常规失败处理。

无人读取的状态不产生写入开销：未列在 `publish` 中的聚合类型不会被写入。列出的聚合类型必须归属当前服务且其 API 契约中存在对应视图，否则服务拒绝启动并在报错中指出 `wow.cocache.publish`。Sink 依赖节点的状态脱敏组件（`StateMasks`，由 Spring Boot 宿主随查询端注册）；若列出了发布类型却缺少该组件，无论 Schema 如何节点都会拒绝启动并指出 `wow.cocache.publish`。

## 生命周期与本地副本 {#lifetimes-and-local-copies}

- **Redis 中的条目有效期**：所属服务写入的状态与墓碑受 `wow.cocache.ttl` 控制（默认 1 小时），不受 CoCache 自身缓存 `ttl` 影响。
- **读方回源的有效期**：读方回源加载的状态（包括已删除或从未创建的聚合）自加载写入缓存起最多存活 10 秒，其本地副本同步到期。读方无法判断所属服务是否发布了该类型。已发布时，也只有命中所属服务写入的条目，延迟才仅取决于事件投递；只要未命中，无论是所属服务尚未写入该状态、其条目在 `wow.cocache.ttl` 后过期，还是该键被驱逐，都按此方式回源填充。回源填充的状态有多旧由三部分相加：所属服务自身读取的滞后、加载耗时，以及在缓存中的最多 10 秒。所属服务的状态读取返回其已提交的快照；没有快照、快照由旧节点写入且缺少所属服务会读取的事件字段，或类型声明了 `@Access` 属性而快照属于另一个状态修订号或 schema 时，改为重放日志；对其他类型，较早状态修订号的快照在重建之前按存储内容原样返回（[读取状态](../reading-state)）。批量读取的列表查询滞后超过一分钟时仍可能报告 `current`，因为所属服务按一分钟的窗口周期采样来判定（[见上文](#read-a-state)）。因此，回源条目不保证是所属服务日志头部的状态，跨越过期或驱逐的读取也不保证严格单调：未命中时，`current` 列表可能填入比此前读到的更旧的版本。该条目最多存活 10 秒，或在该聚合的下一次提交写入时结束；在该提交写入之前，只要所属服务的读取仍然滞后，下一次未命中就可能再次填入同一版本。可通过 CoCache 对该缓存的 `ttl`、`absent-ttl` 和 `tombstone-ttl` 进一步缩短；若配置超过 10 秒会被截断为 10 秒并在启动时记录一行 WARN。因此，所属服务写入的条目过期后，活跃聚合在下一次提交前每 10 秒会回源一次。对于已发布类型，如果读方抢在所属服务 Sink 之前回源加载了某个版本，Sink 对同一版本的写入会被跳过，该条目同样在 10 秒后到期（不受 `wow.cocache.ttl` 影响）。
- **Sink 落后时**：Sink 处理到某次提交时，若与该提交的写入时间相差达到或超过 5 秒（滞后或超前），就不写入状态，而是驱逐该键（即使缓存中已有更新条目，也会转为存活 10 秒的版本屏障），下一次读取从所属服务的查询接口加载状态。因此，首次列入发布的类型、重放、节点全停期间积压的提交，以及 Sink 所在节点时钟与提交节点相差 5 秒及以上的提交都不写入状态，积压追平后相关聚合在下一次提交前由读方每 10 秒回源一次。节点时钟偏差与写入到达 Redis 前的停顿合计超过 5 秒时，仍可能写回旧状态；读方把 `ttl` 或 `tombstone-ttl` 设到 10 秒以下会缩短这段余量，设到 5 秒及以下则不再留有余量。旧状态保留到该聚合的下一次提交，最迟到 `wow.cocache.ttl` 到期。
- **失效广播丢失**：每次写入都会向各节点的本地 L2 广播失效通知。若某节点因与 Redis 断连而错过了广播，其本地副本会继续返回旧状态，直到 `local-max-age` 到期（默认 5 分钟）。
- **从 `wow.cocache.publish` 移除的类型**：此前已写入的条目会保留至原 TTL 结束，期间不再更新。若不愿等待过期，请[清空该类型缓存](#after-a-restore)。
- **本地副本配置**：由各读方按需调整 `cocache.caches.[wow.<context>.<aggregate>].*`（如 `local-maximum-size`、`local-max-age`），详见 CoCache 文档。`cocache.defaults.cache.*` 仅填补未显式设置的项，`cocache.overrides.cache.*` 只能收紧而不能放宽。所有时长均需携带单位（如 `30m`、`10s`）。
- **默认关闭提前刷新**：这些缓存默认声明 `refresh-window: off`。由于所属服务会在每次新提交后主动写入状态，提前刷新只会徒增跨服务 HTTP 回源；全局的 `cocache.defaults.cache.refresh-window` 不会影响它们。若确需为单个缓存开启提前刷新，可配置 `cocache.caches.[wow.<context>.<aggregate>].refresh-window`；窗口设为 10 秒及以上等同于关闭，因为回源条目本身不会存活那么久。

```yaml
cocache:
  backend: redis
  caches:
    "[wow.eshop-ordering.order]":
      local-maximum-size: 50000
      local-max-age: 1m
```

## 从缓存中删除状态 {#drop-a-state-from-the-cache}

如需在到期前主动清除某个聚合状态，可在任意运行该缓存的服务节点上调用 CoCache 的 Actuator 端点。路径中的键采用缓存存储时的租户与聚合 ID 格式（先将 `%`、`/` 转义为 `%25`、`%2F`，在 URL 中再对 `%` 编码）。该端点仅在 `management.endpoints.web.exposure.include` 包含 `cocache` 时暴露，请仅限运维内部访问。

```bash
curl -X DELETE "http://<node>/actuator/cocache/wow.eshop-ordering.order/<tenantId>/<id>"
```

- **默认执行 CoCache 的 `evict`（保留版本号）。** 所有副本都会被清除，下次读取将向所属服务回源；同时在 10 秒内拒绝写回比被驱逐版本更旧的状态。随后回源加载的新状态在其存活的 10 秒内继续拦截旧版本，直至所属服务产生新提交。
- **`?purge=true` 连同版本号一并删除**，允许任意版本（含更旧版本）重新写入。该参数要求开启 `management.endpoint.cocache.allow-purge: true`，仅适用于需要彻底清理的场景（如所属服务不再发布的键）。日常操作应优先使用 `evict`。

无论采用哪种方式，所属服务的下一次提交都会重新写入最新状态。状态视图属于派生数据，可随时从所属服务重建，删除缓存不会造成数据丢失。

### 恢复之后 {#after-a-restore}

当所属服务的数据库按时间点回滚恢复（[恢复数据库](../../operate/backup#restore-a-database)）时，事件日志会退回到更早时刻，而 Redis 与读方的本地 L2 副本中可能仍残留着已回滚历史写入的条目。由于 `StateViewWriter`（`putIfNewer` / `invalidateIfNewer`）和 `StateViewLoader` 都只在更旧的版本之上写入状态与墓碑：

- 已回滚历史写入的条目版本号高于恢复后的日志：恢复后产生的版本号小于或等于缓存版本的新提交会被直接忽略，导致读方持续读到已丢失的“未来状态”，直到条目到期（`wow.cocache.ttl`）或被清除。
- 已回滚历史中的删除提交会留下更高版本的墓碑，使恢复后依然存活的聚合被误读为不存在（`null`），直到墓碑过期或被清除。
- 普通 `evict`（`DELETE /actuator/cocache/<cache>/<key>`）会在 Redis 中将已丢失版本号继续保留 10 秒，期间仍会挡住恢复日志中的新提交；恢复后清理缓存时应连同版本一起彻底清除。

**服务检测到此类残留缓存时会拒绝启动。** 对于已发布的聚合类型，缓存除状态本身外，还为每个日志分区维护一条极小的标记 `commit:<partition>`（记录写入该分区的最后一次提交），以及一条存活 30 秒并在所属服务写入时续期的 `sensitivity` 条目（记录各活跃发布版本的敏感性指纹，使 `@Sensitive` 规则不同的重叠版本改为驱逐而非写入）。所属服务总是先写 `commit:<partition>` 再写状态，且该标记只进不退、永不过期。节点启动前会到自身日志中核查这些提交记录：若日志中找不到对应提交，节点会打印 `ERROR` 日志（明确列出订阅 `wow.cocache-sink.<aggregate>`、分区号、提交标识与待删键名）并中止启动。该机制无法区分数据库回滚后的日志与其他新日志——被清空的日志、重启后的内存日志，以及共用同一键前缀的另一套部署都会触发相同的启动拒绝。前两种场景清空缓存即可；第三种场景应配置独立的键前缀。以下边界情况需要注意：

- **分区缺少该标记**仅表示“无从判断”，不代表必然正常：可能是该分区从未写入过，或此前运行的是尚未写入标记的旧版本（例如滚动升级期间），也可能是 Redis 在内存紧张时先于状态淘汰了标记。如果整个类型没有任何标记，启动时会输出一条 `INFO` 日志提示。
- **启动时暂时读不到某分区的标记**不会阻止节点启动（会输出 `WARN` 标出分区），除非其他分区已明确检测到历史丢失。目标持续不可达期间，该 Sink 按 `wow.subscription.read-retry` 的退避策略一次仅探测一个分区，且整个不可达过程只在开始和恢复（`INFO`）时各记一次日志（不会在耗尽 `wow.subscription.read-retry.error-after-attempts` 后反复刷 `ERROR`，告警请监听 `subscriptions` 健康检查）。确认前订阅暂停消费未核对分区，并在 `subscriptions` 健康检查的 `failing` 列表中展示每个未核对分区。一旦确认为历史丢失，仅该分区停留在失败状态（检出与清理恢复各记一次日志）并在 `remedy` 中给出清理指引（清理前读方仍可能读到残留状态），待相关键删除后自动恢复。
- **读方回源填充的内容**不在检查范围内，但它们最多存活 10 秒。
- **节点运行期间丢失的提交**（例如[异步故障切换](../../operate/postgresql#failover)导致的数据回退）不会被自动发现，因为每个分区仅在启动时检查一次。请在新提交覆盖掉丢失提交的标记之前，按恢复流程停止节点并清空缓存。
- **MongoDB 日志恢复到分区交接瞬间**时，因交接期曾有两个节点并发写入，日志可能保留了分区的最后一次提交却缺失了更早的一次。由于标记只记录最后一次提交，该丢失提交对应的缓存状态会一直保留至 TTL 过期。

请将清理受影响缓存纳入数据库恢复的标准流程：

- **仅涉及少量已知聚合**：通过 CoCache 的 Actuator 端点加 `?purge=true` 逐键清除（`DELETE /actuator/cocache/wow.<context>.<aggregate>/<tenantId>/<id>?purge=true`，需开启 `management.endpoint.cocache.allow-purge: true`），同时删除 Redis 中的条目和版本并广播失效至各节点本地 L2。注意此时服务仍会拒绝启动，因为记录已丢失提交的分区标记仍在（框架无法判断你是否已清理全部受影响聚合），需要清空整个类型。
- **全库按时间点恢复**：CoCache 的 Actuator 端点仅支持单键删除 Redis 条目（`DELETE /actuator/cocache/<cache>` 只清本节点本地 L2，不操作 Redis）。请针对已恢复服务在 `wow.cocache.publish` 中声明的每个聚合类型（以及读方通过 `StateViewCache` 缓存的其他聚合类型）执行以下两步：
  1. 在启动已恢复服务的节点**之前**，直接在 Redis 中删除前缀 `<keyPrefix>wow.<context>.<aggregate>:*` 下的所有键（默认前缀为 `cocache:wow.<context>.<aggregate>:*`，若配置了 `cocache.key-prefix` 或单缓存 `key-prefix` 则替换为对应前缀）。停机期间清理可同时移除视图、墓碑、版本屏障与分区标记，避免 Sink 因旧版本屏障丢弃新提交或节点 L2 加载脏数据。
  2. 清理所有读方节点的本地 L2 副本（直接删 Redis 键不会触发失效广播）：重启正在运行的读方节点，或在其上调用 `DELETE /actuator/cocache/wow.<context>.<aggregate>`。若删除 Redis 键时已有其他节点（含已恢复服务自身节点）正在运行，同样需要重启或调用该端点清空其本地 L2。

清理完成后，缓存未命中会自动向所属服务回源加载恢复后的状态，所属服务的 Sink（`wow.cocache-sink.<aggregate>`）也会照常同步新提交。

## 受信读取

缓存中保存的是以服务身份可见的完整视图，覆盖所有租户与所有者，其中 `@Sensitive` 字段已按标准规则脱敏。它仅面向受信的内部代码（如 Saga、消息拼接、内部计算），**严禁原样返回给终端用户**——终端用户必须访问所属服务的公开路由，由路由强制执行用户级访问范围。

需要获取原始敏感值的处理器不能从缓存读取，缓存中只存放脱敏后的值。

缓存也不应用于作出强一致业务决定。命令只应基于当前聚合自身状态作出决定；需要与另一聚合保持强一致的约束应交由目标聚合自己校验，并在不满足条件时拒绝命令（[拒绝](../rejections)）。

## 代价

- 所属服务与所有读方共享同一套 Redis。缓存名、键格式与视图 JSON 共同构成服务间契约，视图兼容性即契约兼容性：所属服务新增字段不会破坏读方，其余变更由兼容性闸门把关（[Manifest 与兼容性](../manifest)）。
- 对每个共享聚合，所属服务每次提交会产生两次 Redis 写入（含一次记录提交位置的轻量分区标记；迟到的提交改为驱逐该键而不写入状态），CoCache 会将写入与驱逐广播给所有读方节点。当分区内更晚的提交抢先写入标记时，较早条目的写入会被拒绝并计入 `cocache.versioned.stale` 指标，属于正常现象而非故障。
- 缓存的监控指标与健康状态由 CoCache 自身暴露（[可观测性](../../operate/observability)）。
