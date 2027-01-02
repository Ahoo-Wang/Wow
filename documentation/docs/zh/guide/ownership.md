---
title: 归属与访问
description: 选择聚合归属、实现每个所有者一个聚合、声明 @Access 属性，并编写和测试全链路一致生效的 AccessPolicy 访问策略。
outline: deep
---

# 归属与访问

::: tip 声明一次访问规则，全链路默认拒绝、自动生效
在传统架构中，行级数据权限往往散落在控制器、JPA 查询、搜索引擎、BI 视图和 AI 工具中，极易遗漏导致越权。在 Wow 中，**只需声明聚合归属、`@Access` 属性和一个 `AccessPolicy` Bean**——平台便会自动在每条命令、状态读取、快照查询、事件查询、ClickHouse 数据集与 AI 工具中统一强制执行（**隔离**与**用**）。声明了 `@Access` 属性却未提供策略的节点会直接拒绝启动。
:::

每个聚合都属于一个**租户**，默认还属于某个**所有者**与**空间**（每个聚合内置的两个访问属性）。本页介绍如何选择归属、创建每个所有者唯一的聚合、转移作用域、声明 `@Access` 属性、编写与测试 `AccessPolicy`，以及配置固定租户和跨作用域操作。底层模型见[身份、租户与访问](../concepts/identity)。

## 选择聚合归谁所有 {#choose-who-an-aggregate-belongs-to}

使用 `@AggregateRoot(ownership = ...)` 声明归属：

| `Ownership` | 归属范围 | 典型场景 |
| --- | --- | --- |
| `OWNER` *（默认）* | 租户 + 创建者的所有者与空间 | 订单、购物车、个人视图 |
| `TENANT` | 租户 + 可选空间（不记录所有者） | 商品目录、品牌、共享库存 |

商品面向租户内所有买家可读、由员工维护，因此归属于租户：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Product.kt#root -->

```kotlin
/**
 * A product of the catalog: a draft until it is published on the storefront, which takes a brand and a category; it
 * can be delisted and published again. Its name, description, brand, category and price change at any time.
 *
 * Every shopper of the tenant reads the products, and an employee changes them: a product belongs to its tenant
 * (`Ownership.TENANT`), so neither its reads nor its writes are restricted by an owner. The catalog
 * server's action-level authorization lets only an employee send its commands.
 */
@AggregateRoot(ownership = Ownership.TENANT)
@Description("A product of the catalog")
class Product(private val state: ProductState) {
```

归属方式会写入 Manifest（`"ownership": "tenant"`，`OWNER` 为默认省略），日后修改属于 `checkWowManifest` 中的破坏性变更。

## 内核检查什么 {#what-the-kernel-checks}

未配置 `AccessPolicy` 时，内核按**默认规则**（所有者 + 空间）校验每条命令：

- **所有者级调用方**（携带 `ownerId`）只能操作自己的 `OWNER` 聚合。发往他人聚合的命令返回 `404 wow.aggregate.not-found`（不泄露聚合是否存在、是否删除或版本号；创建命令返回 `403 wow.aggregate.forbidden`）。
- **没有 `ownerId` 的调用方**只够得着不记录所有者的聚合，除非它的解析器说明它是租户级。
- **租户级调用方**（无 `ownerId`，且解析器给出 `tenantLevel = true`，如员工）可触及同租户、同空间的全部聚合。以自身身份行事的服务，以及不带所有者行事的跨作用域调用方，也算已说明。具体动作权限由动作级授权器（`CommandAuthorizer` / CoSec）决定（[授权命令](../operate/security#authorize-commands)）。
- **`TENANT` 聚合**不记录所有者（只校验空间），谁能修改完全由动作级授权器控制。

关于同租户内的 `Wow-Request-Id`：重复提交结果仅返回给在该次提交前有权访问该聚合的调用方，且仅针对该聚合（发往其他聚合返回 `409 wow.command.request-id-reused`，但若同一请求由 `CommandTransformer` 选定聚合且授权器允许调用方在该已提交聚合上执行原命令，仍返回原提交，见[在转换器中拒绝](./rejections#reject-in-a-transformer)）；其他所有者复用同一 ID 会收到 `404`。若连请求 ID 是否存在也不允许在同租户内被推断，请用 `SecureRandom` 生成请求 ID（[重试与幂等矩阵](../reference/retry-and-idempotency#wow-request-id-deduplication-and-idempotency)）。

## 谁能读取它 {#who-reads-it}

快照查询、事件查询、状态读取和状态追溯遵循完全一致的默认规则：

- `OWNER` 聚合按调用方的租户、所有者与空间过滤（所有者级只看自己的，租户级看全租户，其他无所有者的调用方只看不记录所有者的）。
- `TENANT` 聚合按调用方的租户与空间过滤（租户内所有调用方均可读）。

若需按角色限制整张 `TENANT` 聚合模型的读取（如运维后台），请注册 `ReadAuthorizer` Bean（[授权读取](../operate/security#authorize-reads)）；若需按记录级规则筛选，请编写 `AccessPolicy`（[编写访问策略](#write-an-access-policy)）。

## 每个所有者一个聚合 {#one-aggregate-per-owner}

对于每个用户仅有一份的聚合（如购物车、个人偏好），设置 `@AggregateRoot(idSource = AggregateIdSource.OWNER)`，直接以所有者的 ID 作为聚合 ID：

<!-- sample: fragment -->

```kotlin
@AggregateRoot(idSource = AggregateIdSource.OWNER)
class Basket(private val state: BasketState) {
    fun onCommand(command: AddBasketItem): BasketItemAdded =
        BasketItemAdded(command.productId, command.unitPrice, command.quantity)
}
```

该模式要求 `ownership = Ownership.OWNER`（默认），且禁止使用 `TransferOwner`。

### 它的路由 {#its-routes}

| 路由 | 目标 |
| --- | --- |
| `POST /<context>/<aggregate>/<command>` | 调用方自己的聚合（`POST /eshop-basket/basket/add-basket-item`） |
| `POST /<context>/<aggregate>/wow.lifecycle.<command>`、`DELETE /<context>/<aggregate>` | 调用方自己聚合的生命周期命令 |
| `GET /<context>/<aggregate>/state`、`…/state/trace` | 调用方自己聚合的状态与历史 |
| `…/{id}/<command>`、`GET …/{id}/state` | 按显式 ID 访问（供无所有者的调用方使用） |

没有任何路由会随机生成 ID：创建命令直接创建该所有者对应的聚合。

### 谁指明 ID {#who-names-the-id}

- **所有者级调用方**：始终映射到自身所有者 ID（或 `Wow-Scope` 中的所有者）；显式传入他人 ID 时，创建命令返回 `403`，其余命令返回 `404`。
- **无所有者调用方**（员工、服务或无所有者的 Saga）：必须走 `/{id}/…` 路由；访问无 ID 路由返回 `400 wow.command.malformed` / `400 wow.query.malformed`（未认证返回 `401`）。
- **Saga 与定时命令**：继承来源提交的作用域所有者；若无所有者则被以 `wow.command.malformed` 拒绝。跨服务发送时发送方会依据对端契约提前校验同样规则。
- 用作聚合 ID 的所有者值同样受 [聚合 ID 规则](../reference/http#aggregate-ids)约束。

## 在命令中核对调用方 {#check-the-caller-in-a-command}

当作用域和访问策略仍不足以表达细粒度规则时，在 `onCommand` 中接收 `Command<X>` 并读取 `command.scope`（[读取准入后的命令](./aggregates#read-the-admitted-command)）。

## Saga 发出的命令 {#commands-a-saga-sends}

Saga 派生的命令、补偿和定时命令会自动继承来源提交的作用域与操作人，因此结账 Saga 创建的订单天然归属于购物车买家。Saga 属于受信内部流程，绕过 `AccessPolicy`（[哪些是受信的](#what-is-trusted)）。

## 转移所有者或空间 {#transfer-an-owner-or-a-space}

默认情况下每个聚合都支持两条作用域转移生命周期命令（除非通过 `@AggregateRoot(lifecycle = [...])` 排除）：

| 命令 | 路由 | 请求体 |
| --- | --- | --- |
| `TransferOwner` | `POST /<context>/<aggregate>/{id}/wow.lifecycle.transfer-owner` | `{"ownerId": "…"}` |
| `TransferSpace` | `POST /<context>/<aggregate>/{id}/wow.lifecycle.transfer-space` | `{"spaceId": "…"}` |

`TENANT` 与 `AggregateIdSource.OWNER` 聚合自动排除 `TransferOwner`（显式声明或产出 `OwnerTransferred` 会导致编译失败或 `wow.command.undeclared-event`）。每次提交均会记录最新作用域，内置订阅 `wow.access` 会自动回刷早期事件流，使整个历史跟随新所有者（见[归属与属性变更何时反映到读取](#when-ownership-or-attribute-changes-reach-reads)）。

## 声明访问属性 {#declare-access-attributes}

在状态属性或无参方法上标注 `@Access`，即可将业务事实（部门、共享用户列表、应用 ID 等）暴露给 `AccessPolicy`：

<!-- sample: platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/view/ViewState.kt#access -->

```kotlin
/**
 * The application it was created under: its creation's request fact `app_id`. An access attribute: each caller
 * reads the views of its own application.
 */
@Access
var appId: String = ""
    private set
```

- **纯粹且强类型**：非私有、非 `suspend`、非 `@Blocking`；类型为 `String`、`Int`、`Long`、`Boolean`、枚举、标量 `value class`，或元素不可空的不可空 `List`/`Set`/`Collection`（字符串上限 2,048 UTF-8 字节）。
- **严禁 `@Sensitive` 或 `writeOnly`**：访问属性会以 `access.<name>` 公开读取与查询，编译器和 Manifest 插件会拒绝敏感或只写成员上的 `@Access`（详见[脱敏与可见性](../reference/masking-and-visibility#access-attribute-validation-rules)）。
- **自动生成常量**：编译器生成 `<State>Access`（如 `ViewStateAccess.APP_ID`，以及内置的 `OWNER` 与 `SPACE`）。
- **演进**：新增 `@Access` 属性是增量的（后台访问遍历自动为历史记录补齐属性）；移除、重命名或改类型是破坏性的。若仅修改已有属性的*派生逻辑*而签名未变，请提升 `@AggregateRoot(accessRevision = n)` 触发历史重刷（[重建与重放](../operate/replay#access-attributes)）。

## 编写访问策略 {#write-an-access-policy}

通过 `accessPolicy { … }` 为聚合注册一个 `AccessPolicy<S>` Spring Bean：

<!-- sample: platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/ViewStoreConfiguration.kt#access -->

```kotlin
@Bean
fun viewAccess(): AccessPolicy<ViewState> = accessPolicy {
    readWrite { caller -> allOf(ViewStateAccess.APP_ID eq ViewApps.appOf(caller), ownerAndSpace(caller)) }
}

/** Preferences are one per space: a caller sees one stream of a definition, the one whose id it derives. */
@Bean
fun preferencesAccess(): AccessPolicy<ViewPreferencesState> = accessPolicy {
    readWrite { caller ->
        allOf(
            ViewPreferencesStateAccess.APP_ID eq ViewApps.appOf(caller),
            ownerAndSpace(caller),
            exactSpace(ViewPreferencesStateAccess.SPACE, caller),
        )
    }
}

/** A wording is one per space, as preferences are: a caller sees one stream of a dataset. */
@Bean
fun wordingAccess(): AccessPolicy<DatasetWordingState> = accessPolicy {
    readWrite { caller ->
        allOf(
            DatasetWordingStateAccess.APP_ID eq ViewApps.appOf(caller),
            ownerAndSpace(caller),
            exactSpace(DatasetWordingStateAccess.SPACE, caller),
        )
    }
}

/** The aggregates of [caller]'s exact space, or of none when it names none (the default rule then compares none). */
private fun <S : Any> AccessScope<S>.exactSpace(space: AccessAttribute.Single<S, String>, caller: Caller) =
    caller.scope.spaceId?.let { space eq it } ?: space.isNull()
```

- **必须同时声明 `read` 与 `write`**（或用 `readWrite { … }`；只读聚合显式写 `write { denyAll() }`）。`AccessPolicy` 会**替换**默认规则——如需保留默认规则，显式组合 `ownerAndSpace(caller)`。多个聚合共用一个状态类时，通过 `accessPolicy(aggregate = …)` 指定聚合。

| 谓词 | 成立条件 |
| --- | --- |
| `A eq value`、`A isIn values` | 单值属性等于该值或包含于集合 |
| `A startsWith prefix` | 单值字符串属性匹配物化路径前缀（路径与声明均以分隔符结尾，如 `/acme/sales/`） |
| `A.isNull()` | 单值属性标记为 `null`（新增 `A` 之前的旧流既不匹配 `isNull()` 也不匹配 `not(...)`） |
| `M contains value`、`M containsAny values`、`M.isEmpty()` | 多值属性包含或为空 |
| `allOf(…)`、`anyOf(…)`、`not(p)` | 逻辑组合（`not` 仅在聚合存在该属性值时成立） |
| `allowIf(condition)`、`allowAll()`、`denyAll()` | 仅基于调用方的三值条件（`Boolean?`：`true` 允许、`false` 拒绝、`null` 为 `Unknown`——直接传 `caller.hasRole("auditor")`，取反用 `not(allowIf(caller.hasRole("suspended")))`，不要先 `== true` 折叠）、显式公开或全拒绝 |

**缺失即拒绝**：调用方缺少声明（`caller.claim("org")`、`caller.claims("departments")`）、聚合尚未标记该属性，或调用方角色未知（`caller.roles == null`，`caller.hasRole(...)` 返回 `null`）时，均不放行，即使在 `not(...)` 内也是如此。`"roles"` 不允许作为声明名读取，请使用 `callerHasRole(role)` 或 `allowIf(caller.hasRole(role))`。PostgreSQL/MongoDB 上 `isNull()` 无法走索引，大量公开数据请改用显式枚举属性（如 `visibility eq "public"`）。

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/AccessPolicySpecTest.kt#policy -->

```kotlin
private val documentAccess = accessPolicy<Document> {
    read { caller ->
        anyOf(
            DocumentAccess.DEPARTMENT isIn caller.claims("departments"),
            DocumentAccess.SHARED_WITH contains caller.subject,
            DocumentAccess.OWNER eq caller.subject,
            allowIf(caller.hasRole("auditor")),
        )
    }
    write { caller -> DocumentAccess.DEPARTMENT isIn caller.claims("departments") }
}
```

### 声明式规则（`read(rule)`） {#declarative-rules}

除了 Kotlin 代码形式（Lambda）之外，还可以把策略写成声明式规则——使用 `read(rule)`、`write(rule)` 或 `readWrite(rule)`，配合 `AccessPolicyBuilder` 提供的调用方取值（`callerClaim(name)`、`callerClaims(name)`、`callerHasRole(role)`、`callerSubject()`、`callerOwner()`、`callerSpace()`、`callerApp()`、`callerTenant()`）与 `ownerAndSpace()`（以及 `allOf(…)`、`anyOf(…)`、`not(…)`、`allowAll()`、`denyAll()` 和同样的属性谓词）：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/AccessPolicySpecTest.kt#rulePolicy -->

```kotlin
private val documentRuleAccess = accessPolicy<Document> {
    read(
        anyOf(
            DocumentAccess.DEPARTMENT isIn callerClaims("departments"),
            DocumentAccess.SHARED_WITH contains callerSubject(),
            DocumentAccess.OWNER eq callerSubject(),
            callerHasRole("auditor"),
        ),
    )
    write(DocumentAccess.DEPARTMENT isIn callerClaims("departments"))
}
```

- **何时选择规则形式：** 只要读判定只比较访问属性、字面量与调用方声明、作用域或角色，优先使用 `read(rule)`。ClickHouse Sink 会将声明式读规则写入 `wow_catalog`，分析目录和每个订阅服务节点都能本地直接求值，无需回问拥有该聚合的服务。只有当判定必须执行任意 Kotlin 逻辑或查询外部数据时才使用代码形式（`read { caller -> … }`）——此时其他服务上的数据集查询必须在查询时询问拥有聚合的服务，没有节点答复时整个查询都会被拒绝（通常是 `wow.peer.unavailable`，`LEFT` 关联也一样；见[数据集与分析目录](../data/datasets#define-a-dataset)）。
- **数据集只看 `read`：** 把声明式 `read(rule)` 与 Kotlin 代码形式的 `write { caller -> … }` 组合在同一策略中时，读规则仍会随表写入 `wow_catalog`。

### 默认拒绝与启动校验 {#default-deny-and-the-startup-checks}

遇到以下情况时节点**直接拒绝启动**：
- 任意托管聚合声明了 `@Access` 属性却未注册 `AccessPolicy`；
- 策略指向不存在的状态类、多个聚合共用状态类却未指定 `aggregate = …`，或同一聚合注册了两个策略。

## 策略在哪里生效 {#where-a-policy-applies}

同一份 `AccessPolicy` 贯穿所有读写链路：

- **快照查询**：`read` 谓词直接下推为数据库过滤条件，针对由 `wow.snapshot`（以及其他存储上的 `wow.snapshot:<store>`）异步写出的快照求值。
- **状态读取、历史与追溯**：按聚合属性判定（无权读取的聚合返回 `404 wow.aggregate.not-found`）；最新状态读取在存在快照时读取已存快照，历史与追溯读取会先追平到日志头（[谁能看到状态](./reading-state#who-sees-a-state)）。
- **事件查询**：按事件流上标记的 `access` 属性过滤，归属或属性变更后由 `wow.access` 异步回刷历史（订阅正常运行时通常在秒级内追平）。
- **数据集**：绑定聚合的数据集按 ClickHouse 中该聚合的最新属性执行 `read`（[发布数据集](./datasets#rows-of-an-aggregate-with-an-access-policy)）。
- **命令**：**决定前**先验 `write`（不可读返回 `404`，可读或创建命令返回 `403`）；创建命令或修改了 `@Access` 属性的决定在**决定后**再次校验（防止调用方将聚合改出自己可写范围，违反则不追加并返回 `403`；`TransferOwner`/`TransferSpace` 仅决定前校验）。

`ReadAuthorizer` / `CommandAuthorizer` 在策略之前运行；`@Sensitive` 脱敏在读取返回时生效。

### 归属与属性变更何时反映到读取 {#when-ownership-or-attribute-changes-reach-reads}

命令、历史读取（`?version=`、`?at=`）与追溯始终立即按日志头的最新状态判定。快照读取、快照查询、事件查询与绑定数据集则跟随异步订阅（快照由 `wow.snapshot` / `wow.snapshot:<store>` 写出，早期事件流由 `wow.access` 重刷标记，数据集跟随 ClickHouse Sink 的 `_state` 表）：

- **正常运行时通常在秒级内追平，停机或停放时没有时间上限**：订阅正常运行时，变更通常在几秒内反映到读取（使用默认 `snapshot` 等待的公开命令会在主快照写出后才返回）。但当 `wow.snapshot`（或 `wow.snapshot:<store>`）、`wow.access` 或 ClickHouse Sink 停止、落后或将该聚合停放时，传播**没有时间上限**。在订阅追平或停放条目重试成功之前，快照读取与快照查询只会继续返回**变更前最后一次写出的快照**（绝不会返回更新的提交），事件查询继续按早期事件流上原有标记的属性过滤，数据集继续按 `_state` 表中此前写出的属性判定（数据集策略变更的缓存与轮询窗口见[变更后的规则何时生效](#when-a-changed-rule-applies)）。
- **需要立即切断访问时**：不要等待异步快照写出、事件重刷或 ClickHouse Sink 更新。应在身份提供方或网关侧立即吊销调用方的会话或令牌，在 `ReadAuthorizer` / `CommandAuthorizer`（先于任何查询或策略运行）中拒绝该调用方，或在 `AccessPolicy` 中增加直接针对传入调用方声明或角色的规则，而不要依赖存储侧聚合属性重新盖章。

### 变更后的规则何时生效 {#when-a-changed-rule-applies}

在分析目录或其他订阅服务提供的数据集上，修改后的访问策略经过以下缓存或轮询窗口后生效：

| 策略形式 | 新规则生效前经过的窗口 | 配置项 |
| --- | --- | --- |
| 代码（`read { … }`） | 读取节点为该调用方身份缓存的判定结果——默认 **20 秒**、至多 **30 秒**——自最后一个旧代码节点停止，或策略查询的外部数据变更起算 | 无配置项（默认 TTL 20 秒，客户端上限 30 秒） |
| 规则（`read(rule)`） | 拥有聚合的服务的 ClickHouse Sink 在启动（或刷新）时写出更新后的 `wow_catalog` 行；分析目录监听器巡检变化、执行 `SyncSource` 并重新编译发布受影响的数据集；目录节点重新加载发布记录、订阅服务轮询发布流。自新行的 `written_at` 起算（不含 Sink 启动、写入或轮询失败以及 `SyncSource` 退避），重编译并重新发布单个数据集耗时不足 **1 秒**（默认间隔下 ClickHouse 三次实测 66–145 ms），因此**旧规则停止继续生效**的最坏界在目录节点上为**约 36 秒**（`30 s` + `5 s` + 编译发布），在订阅服务上为**约 61 秒**（`30 s` + `30 s` + 编译发布）。修改已有规则时，只要旧版本最后的 `wow_catalog` 行仍在 45 分钟活跃窗口内，受影响的数据集答复 `409 wow.query.dataset-unavailable`，待旧行滑出活跃窗口后**新规则开始应答**（因运行中的 Sink 每 15 分钟刷新一次，旧版本停止后至多约 60 分钟） | `wow.analytics.catalog.refresh-interval`（30 秒）；随后目录节点按 `wow.analytics.catalog.datasets.refresh-interval`（5 秒），订阅服务按 `wow.query.dataset.catalog.poll-interval`（30 秒） |

- **目录不可达或关闭监听：** 分析目录离线，或配置了 `wow.analytics.catalog.watch.enabled: false` 时，变更后的规则完全不会到达读取节点，各节点会继续沿用本地已缓存的发布定义。
- **同步失败退避：** 某张表的 `SyncSource` 失败时，只要数仓表清单未发生变化，监听器会按指数增长的间隔重试，最长退避至 **30 分钟**（表清单一旦变化立即重试）。
- **要求来源审批：** 开启 `wow.analytics.catalog.require-source-approval: true` 时，采纳变更后的访问规则会重置该来源的 `ApproveSource` 审批，受影响的数据集将持续不可用（`409 wow.query.dataset-unavailable`），没有时间上限，直至审批人重新批准该来源。
- **45 分钟活跃窗口内的规则分歧：** 目录依据 `wow_catalog.written_at` 而非进程是否存活判定活跃性；只要最新行之前 45 分钟内存在写有不同访问规则的另一条受信任行，受影响的数据集就会暂停服务（`409 wow.query.dataset-unavailable`）直至旧行过期——先停再启的部署与滚动升级均如此（旧版本停止后至多约 1 小时；见[数据集与分析目录](../data/datasets#sources)）。

## 哪些是受信的 {#what-is-trusted}

平台内部受信通道不经过 `AccessPolicy`：
- **派生命令**（Saga、定时器、补偿）携带根命令的因果链与作用域。
- **服务身份**（`Caller.ofService("<wow.service>")`）经内部端口调用，受对端 `wow.callers.<service>` 白名单约束（[关闭内部端口](../operate/security#close-the-internal-port)）。注意：进程内 `CommandClient` 默认使用匿名调用方（会被策略拒绝），需显式调用 `of(Caller.ofService(...))`。
- **受信读取**（`NodeQueryApi.trusted()`）与订阅处理器的 `context.queries`（限定在提交所属租户内）。

## 测试访问策略 {#test-a-policy}

使用 `accessPolicySpec(model, policy)` 免 Spring 直接测试策略，语义与内核及查询引擎完全一致：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/AccessPolicySpecTest.kt#spec -->

```kotlin
@Test
fun `a caller reads and changes what the policy grants on the aggregate its events leave`() =
    accessPolicySpec(model, documentAccess) {
        given(Created("sales"), Shared("bob"))
        whenCaller(subject = "bob", claims = mapOf("departments" to listOf("hr"))) {
            expectRead()
            expectNoWrite()
        }
        whenCaller(subject = "carol", claims = mapOf("departments" to listOf("sales"))) {
            expectRead()
            expectWrite()
        }
        whenCaller(subject = "dave") {
            expectNoRead()
            expectNoWrite()
        }
        whenCaller(subject = "erin", roles = listOf("auditor")) { expectRead() }
    }
```

在 `aggregateSpec` 中传入 `policy = documentAccess`，并用 `expectAccess(mapOf(…))` 断言派生出的访问属性（[测试领域代码](./testing)）。

## 固定租户 {#a-fixed-tenant}

通过 `wow.aggregates.[<context>.<aggregate>].tenant` 可将某类聚合固定存放在单一租户中：

- **默认落入固定租户**：未指定跨租户目标的命令（含 Saga/定时器在来源事件租户内发出的命令）自动落入固定租户。
- **显式不匹配则拒绝**：通过 `Wow-Scope`（或平台保留目标）指定其他租户时直接返回 `400 wow.command.malformed`，绝不静默改写。
- **跨服务由目标服务裁决**：调用方与中继节点仅传递调用方租户与目标，由目标服务在入口按自身固定租户配置准入并授权（[授权命令](../operate/security#authorize-commands)；滚动升级注意事项见[升级部署](../operate/upgrades#a-fixed-tenant-across-services)）。
- **所有者 ID 共享命名空间**：固定租户下，租户 A 的 `owner = "u1"` 与租户 B 的 `u1` 视为同一所有者——除非所有者 ID 跨租户全局唯一，否则不要对 `OWNER` 聚合配置固定租户。
- **启动时检查已有的提交**：该类型的日志里还有其他租户的提交时，节点拒绝启动，也拒绝从待机激活：它的命令与读取不再能找到那些聚合，再次创建还可能产生同一 ID 的第二个聚合。拒绝信息会指出类型、存储、固定租户与找到的一个聚合。请把类型固定到其聚合所在的租户，或去掉该配置项。如果确实要把那些数据留在原处，在 `tenant` 旁设置 `wow.aggregates.[<context>.<aggregate>].allow-other-tenants: true`：节点照常启动并在每次启动时给出警告（检查无法完成时，例如 MongoDB 日志中另一租户仅在 `request_key` 上留有大量已作废请求导致超时，也会在警告后启动）。

检查只看当时已登记的日志，以下三种情况需要自行留意：

- **之后又去掉 `tenant`**：已提交到固定租户的数据仍留在那里，调用方无法再访问，启动时也不会有任何提示。
- **日志的登记表记录缺失**：丢失了 `wow_log_aggregate` 中该类型记录的存储（例如不完整的恢复），在节点重新登记该类型之前不会被认出保存着提交。
- **通过滚动更新加上 `tenant`**：新节点检查之后，仍使用旧配置的节点还可能提交到调用方的租户，下一次启动会拒绝。

## 在另一个作用域中行事 {#act-in-another-scope}

拥有跨作用域权限的调用方（如运维支持工具）可通过 HTTP 头 `Wow-Scope` 或 `CommandRequest.targetScope` 指定目标租户或作用域（[Wow-Scope](../reference/http#wow-scope)）。仅指定租户时会保留调用方原有的所有者与空间（需清空时传 `owner=?0, space=?0` 或 `Scope.NONE`）。提交会记录操作人跨作用域行事，且目标处的 `AccessPolicy` 依然生效（支持角色需在策略中显式用 `allowIf(caller.hasRole("support"))` 放行）。
