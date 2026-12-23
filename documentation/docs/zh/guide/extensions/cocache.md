---
title: 经 CoCache 共享状态
description: 从共享的 CoCache 缓存读取其他上下文的聚合，按生成的视图读取，由拥有它的上下文维护，无需任何声明。
outline: deep
---

# 经 CoCache 共享状态

Saga、名称解析或内部计算常常要按 ID 多次读取另一个上下文的聚合。`wow-cocache` 把这些状态放在共享的 [CoCache](https://cocache.ahoo.me/) 缓存里：L1 是 Redis，每个服务各有本地 L2。

- **拥有**聚合的上下文在自己的提交之后，按版本顺序把每个状态写进缓存。
- 每个**读方**注入所生成视图的 `StateViewCache<V>` 直接读取。不用声明缓存，不用编写订阅，读方也不各存一份。

连不上共享 Redis 的服务，用[类型化的对端读取](../reading-state) `queries.snapshots<V>()` 读同样的视图：缓存只是这次读取的加速。属主写入其状态时，答案的滞后就是提交投递的滞后，与投影一样；属主不写入时，最多滞后十秒。滞后更久的两种情况见[寿命与本地副本](#lifetimes-and-local-copies)。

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

`wow-cocache-api` 只有 `StateKey` 与 `StateViewCache`，领域模块用它们时既不会引入 CoCache，也不会引入 Redis。应用运行 CoCache 时，即 CoCache 的 starter 有后端时（`cocache.backend: redis`，配合 Spring 的 `spring.data.redis.*`；单个 JVM 用 `memory`），`wow-cocache` 自动启用。它运行在 CoCache 8 上（`cocache-core`；挂起视图就在核心模块中，没有 `cocache-coroutines`）。CoCache 的 starter 和 `cocache-redis` 要声明为 8.2.0 或更高：在 Spring Boot 4.2 上，8.1.0 及更早版本的 Redis 后端会拒绝发往 Redis Cluster 每个主节点的第一条命令。

## 读取状态

读方注入属主 api 模块生成的视图 `<State>View` 的缓存，按聚合的租户与 ID 读取：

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

缓存中没有、而属主此刻读不到（连不上、本节点没有到它的路由、超时），或缓存后端故障时，读取抛出 `StateViewUnavailableException`，并写出这些键。其他情况都不是它：读取代码中的缺陷，或属主的状态解码不成读方的视图，都原样抛出。缓存中的状态解码不成读方的视图时，改为向属主读取，缓存保留属主写入的状态及其版本。

是否在它上面回退由读方决定。为读方自己用途的读取（名称、描述）可以回退；决策所依据的读取不可以：它应当失败，处理函数会像任何失败一样重试，然后挂起。eShop 的支付读取它要扣款的订单，用来说明这笔扣款的内容，这是它自己的用途，所以支付从不为此等待订单服务。它只捕获不可用这一种情况（缓存在每次不可用期间只记录一次），并按订单 ID 扣款：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGatewaySaga.kt#read-order -->

```kotlin
/**
 * The order [orderId] as the ordering's shared cache gives it; null when the cache cannot serve it now (the
 * ordering does not share its orders here, or a miss cannot reach the ordering service). The charge's description
 * is the saga's own use of the order, so a payment never waits on the ordering for it. Only an unavailable order
 * falls back, which the cache itself logs: an order that does not decode, or a defect, fails the handling as any
 * error does.
 */
private suspend fun orderOf(tenantId: String, orderId: String): OrderStateView? = try {
    orders.get(tenantId, orderId)
} catch (_: StateViewUnavailableException) {
    null
}
```

- `get(key)` 与 `get(tenantId, id)` 返回视图；聚合不存在或已删除时返回 `null`。
- `getAll(keys)` 返回存在的聚合的视图：读一次缓存，未命中的按租户各向属主查询一次，ID 放在一个 `IN` 里。

缓存的一切都由视图推导：名字是 `wow.<context>.<aggregate>`，即视图的 `@StateView` 指明的聚合；键是聚合的租户与 ID，即 `<tenantId>/<id>`，两者中的 `%` 与 `/` 按聚合 ref 的方式转义为 `%25` 与 `%2F`，所以租户 `a/b` 的 ID `c` 与租户 `a` 的 ID `b/c` 是两个键；值是视图的 JSON。属主与每个读方推导出的完全相同，所以不需要任何配置让两侧对上。需要配置的是把两份日志隔开：一个键前缀只给一份日志用。属主的两个部署各有自己的日志而共用一个 Redis 时，例如每个地域一个，或开发者自己的数据库，要各配一个 `cocache.key-prefix`，属主与它的读方相同；共用一个前缀时，两边都会因对方的提交而拒绝启动（[见下文](#after-a-restore)）。类路径上的契约 jar 列出的每个视图（`META-INF/wow/state-views.txt`，在契约旁，由生成视图的插件写入）都有一个 `StateViewCache<V>` bean；Spring 之外用 `StateViewCaches.of<V>()` 得到同一个缓存，由 CoCache 的 `CoCacheFactory` 创建：

<!-- sample: fragment -->

```kotlin
val caches = StateViewCaches(CoCacheFactory(runtime)) { queryApi }
val orders: StateViewCache<OrderStateView> = caches.of()
```

Spring 应用中，这些缓存由 CoCache starter 的 `CoCacheFactory` bean 创建，因此 CoCache 的配置作用于它们；像上面这样只基于运行时的工厂不应用任何配置。

缓存中没有的视图经节点的类型化查询向属主读取：节点自己承载该聚合时在进程内读取，否则以本服务身份经 HTTP 读取属主的内部端口（[调用其他服务](../calling-services)）。从未创建过的聚合会作为不存在缓存（CoCache 的负缓存），时间不长于这样读到的状态。

## 写入状态：属主

属主服务列出要共享状态的聚合类型：

```yaml
wow:
  cocache:
    publish:
      - eshop-ordering.order
```

每个列出的类型由一个独立的 sink 订阅 `wow.cocache-sink.<aggregate>` 写入，它订阅属主的状态流，与任何订阅一样记录检查点、重试和挂起（[处理失败](../failures)）：

- 每次提交把提交后的状态按提交的版本写入，并且只覆盖更旧的版本。条目存活期间，重复投递、重放，或新属主旁的旧属主，都不会让它倒退。属主写入的条目活满 `wow.cocache.ttl`；读方回源写入的内容与驱逐留下的版本最多存活十秒（[更旧的状态被写回](#lifetimes-and-local-copies)）。
- 删除聚合的提交写入该版本的墓碑：读起来是不存在，任何更旧的状态都撤销不了它。
- 读方回源读取缺失的状态时持有该键在 CoCache 中的 lease，属主的写入会接管它：读到旧状态的回源永远写不回去。
- 写入的状态与读取属主时返回的一致：每个 [`@Sensitive`](../queries#describe-what-types-cannot) 值，不论 `DISPLAY` 还是 `CONFIDENTIAL`，都替换为它的掩码，应用自定义的掩码策略同样生效；状态的 schema 没有描述的内容（封闭对象没有声明的属性，以及 JSON 种类不是 schema 所允许的值）被略去（[脱敏止步之处](../queries#where-masking-stops)）。所以在掩码相同时，属主写入的条目就是读方回源加载的条目，Redis 与本地副本里都没有原始的手机号或密钥。条目保持它写入时的掩码，直到聚合的下一次提交再次写入它，或它的寿命结束：在一个脱敏更多的版本发布之后，回源加载的是属主按现在的掩码脱敏的状态，而之前写入的条目答出的仍是先前的掩码留下的内容。
- 脱敏后视图读不出、而存储的状态能读进视图的状态，持有被掩码略去、而视图又必需的值：Wow 的 JSON 写法与 schema 的描述不符。Sink 把掩码略去的内容放回去（被遮盖的值仍是掩码）来分辨：只有放回后能读进视图，原因才是被略去的值。读取属主时同样会略去它，所以 Sink 驱逐这个键，既不缓存存储的值，也不停放：这个键的每次读取都从属主加载，并像那次读取一样失败，绝不会以此前缓存的状态应答，在读方回源内容能存活的十秒内由驱逐的版本把它挡在外面，之后由紧随其后重新投递、再次驱逐的那次提交挡住；这个类型的其他状态照常写入。一行 WARN 日志写明视图，只写一次；掩码自己的 WARN 日志写明路径。视图读不出的其他状态像以往一样让写入失败，持有视图读不出的掩码值的状态也在其中。

没人读的状态不付写入成本：未列出的聚合类型不写入。列出的类型必须属于本服务，且其 api 契约中有视图；否则服务不会启动，错误会指出 `wow.cocache.publish`。sink 按节点的状态掩码（`StateMasks`）遮盖状态，Wow 的 Spring Boot 宿主随查询端声明它；列出了类型却没有它的节点不会启动，与类型的 schema 无关，错误会指出 `wow.cocache.publish`。

## 寿命与本地副本 {#lifetimes-and-local-copies}

- **状态在 Redis 中的寿命**：属主的 `wow.cocache.ttl`，作用于它写入的状态与墓碑。未设置时为一小时。CoCache 自己的缓存 `ttl` 不作用于它们。
- **读方回源的寿命**：读方回源写入的状态，以及已删除或从未创建的聚合，最多存活十秒，它的每个本地副本随它一起到期。读方无从知道属主是否写入这个类型：属主不写入时，没有提交会替换回源写入的内容，答案最多滞后多久就由这个上限决定。CoCache 对该缓存的 `ttl`、`absent-ttl` 与 `tombstone-ttl` 可以把它缩短；设得更长时被截到十秒，服务启动时用一行 WARN 说明。因此属主写入的条目到期之后，仍在使用的聚合每十秒让属主多读一次，直到它的下一次提交。已发布的类型也会这样：读方赶在属主的 Sink 之前回源写入了某个版本，Sink 对同一版本的写入就会被拒绝，这个条目于是在十秒后结束，不论 `wow.cocache.ttl` 设为多少。
- **更旧的状态被写回**：读方回源写入的内容或驱逐留下的版本到期之后，缓存里不再有东西写明更新的版本。这时正在追赶积压或重放的 Sink，或旧属主迟到的写入，会写入它处理到的那次提交之后的状态，读方就退回到那个状态。Sink 写入该聚合下一次更新的提交时结束，所以落后的 Sink 追平之前一直如此；最迟到这个条目的 `wow.cocache.ttl` 为止。
- **失效消息丢失**：每次写入都会通知各个本地副本失效。节点与 Redis 断开而错过通知的副本，会继续答出先前的状态，直到它的 `local-max-age` 结束，默认五分钟。
- **从 `wow.cocache.publish` 中去掉的类型**：属主此前写入的内容会活满属主给的寿命，其间没有任何东西替换它。嫌太久时[清空该类型](#after-a-restore)。
- **本地副本**由各读方自己配置：`cocache.caches.[wow.<context>.<aggregate>].*`（`local-maximum-size`、`local-max-age`），详见 CoCache 的文档。CoCache 的 `cocache.defaults.cache.*` 只填补缓存自身配置与 Wow 的声明都没有设置的字段，`cocache.overrides.cache.*` 只能收紧。每个时长都要带单位（`30m`、`10s`）。
- **默认不提前刷新**：这些缓存声明了 `refresh-window: off`。属主在每次提交后写入每个版本，提前刷新只会再读一次属主，在读方就是一次 HTTP 调用；CoCache 全局的 `cocache.defaults.cache.refresh-window` 不作用于这些缓存。`cocache.caches.[wow.<context>.<aggregate>].refresh-window` 为单个缓存开启提前刷新，它会在副本到期之前向属主读取；十秒或更长的窗口等于关闭，因为回源写入的内容活不到那么久。

```yaml
cocache:
  backend: redis
  caches:
    "[wow.eshop-ordering.order]":
      local-maximum-size: 50000
      local-max-age: 1m
```

## 从缓存中删除状态 {#drop-a-state-from-the-cache}

要让缓存在到期之前放弃某个状态，在任一运行该缓存的服务的节点上调用 CoCache 的 actuator 端点，键是缓存存储时的聚合租户与 ID（其中的 `%` 与 `/` 转义为 `%25` 与 `%2F`，这个 `%` 在 URL 里还要再编码一次）。只有 `management.endpoints.web.exposure.include` 列出 `cocache` 时端点才会暴露；只开放给运维。

```bash
curl -X DELETE "http://<node>/actuator/cocache/wow.eshop-ordering.order/<tenantId>/<id>"
```

- **默认是 CoCache 的 `evict`，保留版本。** 所有副本都被删除，下一次读取向属主加载状态，并且在十秒之内，比被删除的版本更旧的状态不会写回。之后由那次读取加载的状态挡住更旧的状态，它存活多久就挡多久，也就是再十秒，除非属主其间又有提交。
- **`?purge=true` 连版本一起删除**，之后任何版本都能再次写入，包括更旧的版本。它需要 `management.endpoint.cocache.allow-purge: true`，只用于必须彻底清除的内容，例如属主不再写入的键。优先使用 `evict`。

无论哪种，属主下一次提交该聚合时都会再次写入状态。状态视图是派生数据：缓存从属主重建，删除它不会丢失任何东西。

### 恢复之后 {#after-a-restore}

把属主服务的数据库恢复到更早的时间点（[恢复数据库](../../operate/backup#restore-a-database)）会让日志回退，而 Redis 以及读方的本地 L2 副本里仍可能保留着已丢失历史写入的条目。由于 `StateViewWriter`（`putIfNewer` / `invalidateIfNewer`）和 `StateViewLoader` 都只在更旧的聚合版本之上写入状态和删除墓碑：

- 已丢失历史写入的条目会领先于恢复后的日志：恢复后的日志上达到或低于该缓存版本的新提交会被忽略，不会覆盖它，读方因此会继续读到已丢失的状态，直到条目到期（`wow.cocache.ttl`）或被删除。
- 已丢失历史中的删除提交会留下更高版本的墓碑，使恢复后的日志中仍然存活的聚合被读作不存在（`null`），直到墓碑到期或被删除。
- 普通的 `evict`（`DELETE /actuator/cocache/<cache>/<key>`）会在 Redis 中把已丢失的版本再保留十秒，其间拒绝恢复后的日志上达到或低于它的提交；恢复后清理条目时，连同版本一并删除可以立即生效。

**服务遇到这样的缓存会拒绝启动。** 已发布类型的缓存在状态之外，还为日志的每个分区保存一个很小的条目 `commit:<partition>`，写明最后写到那里的是哪一次提交。属主先写它，再写它所代表的状态；它从不退回到更早的提交，也不会过期。节点在启动之前到自己的日志里查找这些提交。日志里没有其中某一次时，节点记录一条 `ERROR` 日志，写明订阅 `wow.cocache-sink.<aggregate>`、分区、那次提交以及要删除的键，然后停止。它分辨不出恢复过的日志与另一份日志：清空过的日志、重启之后的内存日志，以及同一键前缀下的第二个部署，都同样被拒绝。前两种清空即可；第三种需要自己的前缀。下列情况它说得少一些，或者什么也不说：

- **某个分区没有这个条目**，意思是无从知道，而不是一切正常：那里从未写入过，或者只由不写这个条目的版本写入过，例如升级过程中属主的节点还没有全部升级时；也可能是 Redis 在内存吃紧时先于状态淘汰了这个条目。某个类型一个条目都没有时，一行 `INFO` 日志会说明。
- **启动时读不到某个分区的条目**不会让节点停下，节点用 `WARN` 写明是哪个分区；除非另一个分区的条目已经显示历史丢失。节点按 `wow.subscription.read-retry` 的退避继续询问，得到答案之前，这个订阅不取这个分区的任何条目，`subscriptions` 健康项把它列在 `failing` 下。答案是历史已丢失时，只有这个分区停在那里，`remedy` 写明要清空什么，清空之前读方读到的仍是已丢失的状态；键删除之后它自行继续。
- **读方回源写入的内容**不在检查之列；它最多存活十秒。
- **节点运行期间丢失的提交**，例如[异步故障切换](../../operate/postgresql#failover)丢失的，不会被查出：每个分区节点只检查一次。请在新的提交替换掉已丢失提交的条目之前，像恢复之后那样停止节点并清空缓存。
- **MongoDB 的日志恢复到分区交接的那一刻**时，可能保有分区的最后一次提交而缺少更早的一次，因为当时有两个节点同时写这个分区。条目写明的是最后一次，所以丢失的那次提交的状态不会被发现，直到它过期。

作为恢复流程的一部分，清空受影响的缓存：

- **只涉及少量已知聚合**：通过 CoCache 的 actuator 端点加 `?purge=true` 逐键清除（`DELETE /actuator/cocache/wow.<context>.<aggregate>/<tenantId>/<id>?purge=true`，需要开启 `management.endpoint.cocache.allow-purge: true`），它会从 Redis 同时删除条目及其版本，并向所有节点的本地 L2 广播失效。服务仍会拒绝启动，因为写明已丢失提交的条目还在：它分辨不出删除了哪些聚合。请清空整个类型。
- **全库按时间点恢复**：CoCache 的 actuator 端点只支持按单个键删除 Redis 中的条目（`DELETE /actuator/cocache/<cache>` 仅清空被调用节点自身的本地 L2，不会改动 Redis）。对已恢复服务在 `wow.cocache.publish` 中列出的每个聚合类型（以及读方经 `StateViewCache` 缓存的该服务的其他聚合类型）：
  1. 在启动已恢复服务的节点**之前**，在 Redis 中删除该缓存对应前缀 `<keyPrefix>wow.<context>.<aggregate>:*` 下的键（按 CoCache 默认前缀即 `cocache:wow.<context>.<aggregate>:*`，若配置了 `cocache.key-prefix` 或单缓存 `key-prefix` 则用对应前缀）。在服务停止期间删除这些键会同时清除缓存视图、墓碑及其版本，避免服务的 Sink 因陈旧的版本屏障丢弃新提交，也避免节点自身的本地 L2 加载陈旧条目。
  2. 清空所有读取该缓存的节点上的本地 L2 副本（直接删除 Redis 键不会广播失效）：重启每个正在运行的读方节点，或在其上调用 `DELETE /actuator/cocache/wow.<context>.<aggregate>`。如果删除 Redis 键时已有节点（包括已恢复服务自身的节点）正在运行，同样需要重启它或在其上调用 `DELETE /actuator/cocache/wow.<context>.<aggregate>` 以清空本地 L2。

清空之后，缓存未命中会向属主加载恢复后的状态，属主的 Sink（`wow.cocache-sink.<aggregate>`）也会照常写入新的提交。

## 受信读取

缓存里是本服务身份可见的完整视图，涵盖所有租户与所有者，其 `@Sensitive` 字段与每次读取一样已被遮盖。它只供受信代码读取：Saga、消息里的名称、内部计算。不得原样返回给终端用户：用户应读取属主的路由，那里会应用用户的范围。

需要原始敏感值的处理器不能从缓存获取它，缓存里只有掩码。

缓存不是做决策的地方。命令只根据本聚合的状态决策；需要与另一个聚合保持一致的检查属于那个聚合，由它拒绝无法接受的命令（[拒绝](../rejections)）。

## 代价

- 属主与读方共用一个 Redis。缓存的名字、键和值（视图的 JSON）是服务之间的契约。视图的兼容性就是契约的兼容性：属主新增字段不会破坏任何读方，其余由兼容性闸门检查（[Manifest 与兼容性](../manifest)）。
- 每个共享的状态，属主每次提交多两次 Redis 写入，其中一次是写明这次提交的小条目。CoCache 把两次写入都通知读取这个缓存的每个节点。分区中更晚的提交已先写明时，较早的条目被拒绝，这会计入 `cocache.versioned.stale`，但并没有出错。
- 缓存由 CoCache 自己的指标与健康检查报告（[可观测性](../../operate/observability)）。
