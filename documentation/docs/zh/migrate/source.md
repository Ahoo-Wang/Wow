---
title: 迁移源码
description: 使用 wow-migrate Skill 将 9.x 服务的 Kotlin 源码改写为 V10：逐项对照语法变更、`migration-map.json` 映射规则，以及需人工拍板的边界事项。
---

# 迁移源码

把 9.x 服务迁到 V10 是语义级改写，而非原地升级：注解剥离旧属性，命令体只保留业务数据，领域异常转为显式拒绝，处理器演变为独立订阅。`wow-migrate` Agent Skill 会引导你完成改写，并把所有改名与结构变更同步写入 `migration-map.json`，供下一步[迁移数据](./data)使用。完整对照细则见 Skill 内置参考 `skills/wow-migrate/references/v9-to-v10.md`。

## 开始之前 {#before-you-start}

- **先画清服务群依赖图。** 动代码前先列出服务群及其 API 依赖图（包含循环依赖），按叶子到顶层推进：共享库 → api 模块 → domain → server，被依赖的基础服务先于下游消费者（[切换](./cutover#find-the-estate)）。
- **基线必须是 9.x 最后一个次版本。** 先在 9.x 分支内完成小版本升级。
- **准备好 Gradle、JDK 21 与带 KSP 的 Kotlin。** V10 在 Gradle 构建期生成模型绑定与 Manifest；Maven 项目需在迁移中切换为 Gradle。
- **锁定目标 V10 版本。** 逐一对照该精确版本核验注解、签名、路由与配置项。
- **改源码，不动旧数据。** 切勿为了迁就新源码而手工修改 9.x 已存事件——数据转换统一交给映射文件与 `migrate-data`。

## 运行 Skill {#run-the-skill}

从 Ahoo Skills Hub 安装 `ahoo-wow-skills` 插件（或将锁定 Wow tag 中的 `skills/wow-migrate` 复制到 Agent 的 skills 目录），告知 Agent 待迁服务以及 9.x / V10 精确版本号。

- **分阶段过关：** Skill 按「构建 → 源码 → 映射文件 → 真实 HTTP 运行时验证」依次推进。
- **绝不靠猜编译通过：** 遇到无法从代码推断的语义决策（如预留键租户范围或资源归属），Skill 会直接提问，或在未编译通过处留下 `TODO(wow-migrate)` 标记。

服务通过 V10 编译器构建且领域测试全绿，标志源码阶段验收通过；随后在 `migrate-data compare` 中验证重建状态与 9.x 快照一致，才算完成数据层面闭环。

## 构建 {#the-build}

| 9.x | V10 |
| --- | --- |
| 带各种能力变体的 `wow-spring-boot-starter` | 统一为 `wow-spring-boot`，按技术栈按需引入：`wow-postgres`、`wow-mongo`、`wow-kafka`、`wow-http`、`wow-cosec` |
| `wow-core`、`wow-spring`、`wow-webflux`、`wow-metadata`、`wow-schema` | 拆分为 `wow-kernel`、`wow-runtime`、`wow-http`、`wow-manifest` |
| 手动声明 `ksp("me.ahoo.wow:wow-compiler")` | 按模块角色应用 Gradle 插件：领域模块用 `id("me.ahoo.wow")`（自动配 KSP），api 模块用 `id("me.ahoo.wow.api")`，服务模块用 `id("me.ahoo.wow.service")`（Manifest 任务） |
| 领域代码依赖 `wow-query` | 改为 `wow-query-api`（查询类型、Kotlin DSL 与字段注解） |
| `ISingleQuery`、`IListQuery`、`IPagedQuery`、`ICursorQuery`、`ICountQuery`、`IPagedList` | 改为 final 类 `SingleQuery`、`ListQuery`、`PagedQuery`、`CursorQuery`、`CountQuery`、`PagedList`，经 `of` 工厂或 DSL 构建；泛型工具方法接收 `Queryable<Q>` 或 `FilterCapable<Q>` |
| 直接构造 DSL 类（`ListQueryDsl().apply { … }.build()`） | 改用入口函数（`listQuery { … }`、`pagedQuery`、`singleQuery`、`cursorQuery`、`countQuery`、`aggregation`、`filter`、`projection`、`sort`、`pagination`）：DSL 构造器与 `build()` 已收为 internal；写在 DSL 类上的扩展函数（如 `fun ListQueryDsl.mine()`）继续可用 |
| `ListQuery(limit = 0)` 查全部匹配 | 省略 `limit` 将套用入口默认上限并拒绝超限结果（传 `0` 同样被拒）；读全量请用 `queryApi.trusted().unbounded()` 或 `stream` |
| 不传 `size` 的 `CursorQuery`（原 `CursorQuery.DEFAULT_SIZE` = 10） | 省略 `size` 取 `default-list-size`（100），上限 `max-page-size`（100）；`DEFAULT_SIZE` 已移除，要保持每页 10 条需显式传 `size = 10` |
| 自定义 `MaskStrategy`，`mask(value: String)` | 签名改为 `mask(value: SensitiveValue)`：通过 `value.value` 读原值并可获取 `level`（lambda 写法读 `it.value`） |
| `limit(Int.MAX_VALUE)` 读全量 | 直接拒绝：进程内列表上限 `max-list-size`（1,000，超限报 `size-out-of-range`），分页上限 `max-page-size`（100）。9.x 中一次查 200 条的作业首次运行即报错（`In-process page size[200] must be between 1 and 100.`），重试耗尽后停放——请改为每页 100 条翻页或使用 `NodeQueryApi.trusted().unbounded()` / `stream`（[查询](../guide/queries#bounds)）；面向调用方的读取应分页 |
| 按分组键在 `limit` 处截断的聚合 | 必须同时指定 `sort` 与 `limit` 才算 Top-N；缺少任一项（含只写 `sort` 不写 `limit`）时，若分组数超过上限（默认 100）直接报 `wow.query.too-many-groups`（400） |
| `Pagination.offset()` 返回 `Int` | 改为返回 `Long` |
| `wow-test`（`AggregateSpec`） | 升级为函数式 `aggregateSpec` 与 `sagaSpec` |
| `wow-redis`、`wow-bi`、`wow-apiclient`、`wow-compensation-*` | 已移除：不再支持 Redis 后端；其余由 ClickHouse Sink、`CommandClient` / `QueryApi` 及节点失败台账取代 |
| `wow-cocache` | V10 `wow-cocache`：由所属上下文为每种聚合写一份共享缓存，读者注入 `StateViewCache<V>`；读者自建的索引与关联缓存不再提供 |
| 返回 `Mono` 或 `Flux` 的处理函数 | 改用 `suspend` 函数，或引入 `wow-reactor` 适配 |

构建升级与分批迁移注意事项：

- **Gradle 9+ 与 Kotlin 2.3+。** 先将 Gradle 8 wrapper 升级至 9 及以上版本。
- **分批编译必须带上聚合闭包。** KSP 扫描整个源码目录且忽略源码集的 `exclude`，分批迁移同一领域模块时需将待迁文件同步到独立源码目录，并纳入完整闭包（所有被查询 `<State>Properties` 的其他聚合，以及 Saga 发命令的目标聚合），反复迭代直到闭包完整。整模块迁完切回 `src/` 后，先执行一次干净构建（`./gradlew :<module>:clean build`）：Wow 插件已将源码根列为任务输入会自动全量重编，但未应用 Wow 插件的独立 KSP 模块可能因增量缓存错位报 `"No Manifest fragment and no model provider"`（[构建因契约失败](../operate/troubleshooting#a-build-fails-over-contracts)）。
- **固定 `contractPackage` 并合并 api 模块。** 凡 api 模块承载契约的领域模块，从第一个聚合起就应配置 `wow { contractPackage = "…" }` 以固定 `<Context>Contract` 包名，否则 `generateWowContract` 会报错并提示应添加的配置行（[api 模块的契约代码](../guide/generated-code#the-contract-code-of-the-api-module)）。同一上下文的全部命令与事件必须收敛在同一个 api 模块内。
- **规避混合构建期 KSP 版本冲突。** 先迁 api 模块时，根构建仅声明 `id("me.ahoo.wow.api") version "…" apply false`（不引入 KSP，9.x 模块可保留自身 KSP 版本）。如果在根构建声明 `me.ahoo.wow` 或 `me.ahoo.wow.service`，插件自带的 KSP 会进入所有模块类路径，导致仍锁定 KSP 版本的 9.x 模块在 Gradle 阶段报错：

```text
Error resolving plugin [id: 'com.google.devtools.ksp', version: '2.3.6']
> The request for this plugin could not be satisfied because the plugin is already on the classpath with an unknown version, so compatibility cannot be checked.
```

此时去掉 9.x 模块中的版本号（写作 `id("com.google.devtools.ksp")`），或参照[在已有服务中引入 Wow](../start/existing-project)将插件版本集中在 `settings.gradle.kts` 管理。若根构建只声明了 api 插件而领域模块应用了 `me.ahoo.wow`，构建会报错并打印需要补充的 `id("com.google.devtools.ksp") version …` 行。

其余能力对照见[V10 中的 9.x 能力](./capabilities)。

## 注解 {#annotations}

保留的注解仍在 `me.ahoo.wow.api.annotation` 包内，无需修改 import；V10 编译器对所有已移除注解都会直接报错并指出替代项。

| 9.x | V10 |
| --- | --- |
| `@BoundedContext(name, alias, …, aggregates)` | `@BoundedContext(name, description)`；上下文名会嵌入每个命令、事件与路由，请慎重命名 |
| `@AggregateRoot(commands = [...])` | `@AggregateRoot(lifecycle, published, publishState, topic, ownership, idSource, snapshot, stateRevision, retiredEvents)`；挂载命令改为 `@MountedCommand` 配 `CommandTransformer`（放在所属聚合的领域模块中） |
| `@OnCommand(returns = [...])` | `@OnCommand(produces = [...])`，仅在返回 `Decision` 时需要 |
| `@Event(revision = "0.0.1")` | `@Revision(n)`；从 9.x 迁入的事件形状对应修订号 `1` |
| `EventUpgrader` | 在 `ObjectNode -> ObjectNode` 函数上标注 `@Upgrade(event, from)` |
| `DroppedEvent` | `@AggregateRoot(retiredEvents = ["<stored name>"])` |
| `@StatelessSaga`、`@ProjectionProcessor`、`@EventProcessor` | `@Saga`、`@Projection`、`@Reactor` |
| `@OnEvent(vararg aggregates)`、`@OnStateEvent`、`@OnMessage` | 统一为 `@OnEvent`，接收 `StateEvent` 或 `StateTypedEvent<S, E>` |
| `@Retry(maxRetries, minBackoff, executionTimeout)` | `@Retry(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)` 控制进程内重试；原 9.x 长周期重试移至 `wow.subscriptions.[<context>.<processor.function>].parked.*`（`executionTimeout` 对应 `claim-ttl`）。单次尝试默认超时 5 分钟（`0` 为不限），超长 9.x 处理函数需显式设置 `timeout` |
| `@OnError` | 已移除：改用携带事件的拒绝（`reject(code, message, events)`，并在 `@OnCommand(produces = […])` 声明，见[拒绝](../guide/rejections#reject-with-events)），补偿移入 `@Saga` 的 `@OnRejected`。把重复 ID 框架错误改写成领域消息的做法已移除：创建已存在聚合会在决定前直接返回 `wow.aggregate.exists` |
| `@PreparableKey` | `DecideScope.reserve(namespace, key, tenancy)` |
| 命令属性上的 `@AggregateId` | 保留：命令体指明聚合，路由省略 `{id}`。原 9.x 从路径绑定的重复字段请直接删除（[命令体承载什么](#what-a-command-body-holds)） |
| 命令字段上的 `@TenantId`、`@OwnerId`、`@AggregateVersion` | 已移除：租户与所有者来自调用方，期望版本来自 `If-Match` |
| `@StaticTenantId` | 宿主配置 `wow.aggregates.[<context>.<aggregate>].tenant`，并在 `migrate-data.json` 的 `tenants` 中同步声明（[检查映射文件](./data#_2-check-the-map)） |
| `@StaticAggregateId` | 已移除（[V10 中的 9.x 能力](./capabilities)） |
| `@AggregateRoute`、`@CommandRoute` | 已移除：路由由 Manifest 自动生成 |
| `@CommandRoute(enabled = false)` | 仅限平台内部发送（Saga、定时器、进程内网关、内部对端）的命令标 `@InternalCommand`，公开端口隐藏而内部端口受理（除非被 `wow.callers.<service>.commands` 限制，见[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）；原由手写用户路由转发的命令保持公开走生成路由（[路由、租户与所有权](#routes-tenancy-and-ownership)） |
| `@AggregateOwner(OwnerPolicy.*)`、`@Spaced` | `@AggregateRoot(ownership = Ownership.OWNER \| TENANT)`；所有者与空间来自调用方。`OwnerPolicy.AGGREGATE_ID` 变为 `idSource = AggregateIdSource.OWNER`（历史无所有者实例仅在映射显式开启时补填，见[检查映射文件](./data#_2-check-the-map)）。`TENANT` 与 `idSource = OWNER` 聚合均不提供 `wow.lifecycle.TransferOwner`（[生命周期命令](../guide/aggregates#lifecycle-commands)） |
| `@VoidCommand`、`@Order`、`@EntityObject`、`@ValueObject` | 已移除 |
| *（无）* | 新增 `@ErrorCode`、`@Alias`、`@QueryIndex`、`@Access` |

**读模型接口注解继承：** V10 会从状态覆写的父接口 getter 继承 `@Sensitive` 与 `@Query…` 注解（例如共享读接口上的 `@get:Sensitive`，见[属性继承的注解](../guide/queries#annotations-a-property-inherits)）。由于子类覆写无法取消 `@Sensitive`，过去因 9.x 状态未重复标注而明文返回的字段现在会被自动脱敏——请核对合并后 Manifest 中的 `x-wow-sensitive`。

## 命令体承载什么 {#what-a-command-body-holds}

命令体只承载纯业务数据。删除所有租户、所有者、版本字段和路由注解：租户、所有者与空间取自 `command.scope`（已认证调用方），期望版本取自 `If-Match`，目标聚合默认由路由提供并写入 `command.ref`。

- **路径绑定的 ID 字段（`@CommandRoute.PathVariable` + `@AggregateId`）：** 直接删除并在决定中读 `command.ref.id`，命令继续保留 `/{id}/` 路由（删空字段后的命令改为 `object`）。

<!-- sample: examples/eshop/ordering/ordering-api/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/api/order/OrderCommands.kt#submit-order -->

```kotlin
/**
 * Submits an order of [items]. The basket context sends it when its buyer checks out, with no order id: the ordering
 * numbers the order it creates. The order belongs to the buyer: a saga's command carries the scope of the basket it is
 * derived from, whose owner is its buyer, and the order takes its owner from the command that creates it. An order has
 * items, each valid ([OrderItem]'s constraints): the gateway checks that before the order decides.
 */
@CreateAggregate
@Summary("Submit an order")
data class SubmitOrder(
    @field:NotEmpty val items: List<@Valid OrderItem>,
)
```

- **业务键或计算型 ID：** 保留属性上的 `@AggregateId`（注意不能写 `@get:AggregateId`，无法编译；也不可同时标 `@get:JsonIgnore`，因为 Wow JSON 需要序列化该 ID）。这类命令的路由不带 `{id}`，无需 `CommandTransformer`，客户端改发往无 `{id}` 路由（[HTTP 与 TypeScript 客户端](./http-and-clients#routes)；[在命令体中指明聚合](../guide/aggregates#name-the-aggregate-in-the-body)）：

<!-- sample: fragment -->

```kotlin
data class AdjustStock(val warehouseId: String, val code: String, val delta: Int) {
    @AggregateId
    val stockId: String get() = "$warehouseId-$code"
}
```

- **未标注的 `id` 属性（如 `Identifier.id`）：** V10 不按属性名隐式推断聚合 ID。编译器检查 `UnmarkedAggregateId` 会在领域与 api 模块中标出所有未标注的 `id` 属性（创建命令报编译错误，其他命令报警告）。若 `id` 源自外部或共享接口的默认 getter，在命令类中覆写并标注：

<!-- sample: fragment -->

```kotlin
data class CreateShelf(override val warehouseId: String, override val code: String) : ShelfIdSpec {
    @AggregateId
    override val id: String
        get() = super<ShelfIdSpec>.id
}
```

如果漏标创建命令的 `id`，Saga（`body.toCommandRequest()`）或客户端不传 ID 发送时会自动生成随机 ID，从而创建错误聚合，并在重复业务键提交时漏报 `wow.aggregate.exists`。

- **决定函数内 API 替换：** `CommandMessage<X>` → `Command<X>`、`command.aggregateId.id` → `command.ref.id`、`command.ownerId` → `command.scope.ownerId`、`CommandResultAccessor` → `DecideScope.putResult`，在决定中生成 ID 改用 `scope.ids.next()`。
- **在决定中发起查询：** 快照在提交后异步写入（与 9.x 相同），刚经 Saga 完成的写入可能尚未可见。对于因查不到记录而触发的拒绝，可由调用方重试，或让 Saga 在命令体中携带所需事实。

## 异常变成拒绝 {#exceptions-become-rejections}

将 `require`、`check` 及抛出的领域异常替换为 `Decision.reject(code, message)`，并在聚合旁用 `@ErrorCode` 声明错误码（默认 HTTP 422；若客户端依赖特定状态码，通过 `status` 显式保留）：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#rejections -->

```kotlin
/**
 * The codes the aggregate rejects a command with, by their local names: the compiler and the kernel name them
 * `<context>.order.<code>`, as its peers read them from the api's generated contract.
 */
object Rejections {
    @ErrorCode(description = "The order's status does not allow the command.", status = 409)
    const val WRONG_STATUS = "wrong-status"

    @ErrorCode(description = "A payment pays the order's total amount.")
    const val WRONG_AMOUNT = "wrong-amount"

    @ErrorCode(description = "The order's total quantity exceeds the maximum supported count.")
    const val QUANTITY_OVERFLOW = "quantity-overflow"
}
```

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#submit -->

```kotlin
fun onCommand(command: SubmitOrder): OrderSubmitted {
    var totalUnits = 0L
    for (item in command.items) {
        totalUnits += item.quantity
        if (totalUnits > Int.MAX_VALUE) {
            reject(
                Rejections.QUANTITY_OVERFLOW,
                "The order's total quantity exceeds the maximum supported count.",
            )
        }
    }
    return OrderSubmitted(command.items)
}
```

- **结构化错误明细：** 将 9.x 的 `bindingErrors` 放入拒绝的 `extensions`（或 `message`），RFC 9457 problem 会将其作为顶层字段输出，客户端据此读取而无需解析文本。
- **参数校验与领域拒绝分工：** 原 `CommandValidator` 以及仅校验命令自身字段的 `require`，一律改为命令类上的 Jakarta Bean Validation 约束（如上方 `SubmitOrder` 的 `@field:NotEmpty` 与 `List<@Valid OrderItem>`；单个嵌套对象用 `@field:Valid`，集合元素用 `List<@Valid OrderItem>`，并在该 Kotlin 模块开启 `-Xemit-jvm-type-annotations`），准入阶段统一拦截并返回 `wow.command.invalid`（400）。依赖聚合状态的业务规则保留为拒绝。

## 事件与状态 {#events-and-state}

- **事件命名。** V10 采用 `<context>.<aggregate>.<Name>`（9.x 为蛇形如 `order_created`）。通过 `migration-map.json` 映射旧名，不要用 `@Name` 强留 9.x 拼写。
- **修订号与升级。** 凡 V10 事件结构与 9.x 存量数据不同（如移除身份字段、去掉计算属性），需提升 `@Revision` 并编写从修订号 `1` 起的 `@Upgrade` 函数，且用真实 9.x 载荷写单测覆盖。
- **可见性与完整性。** 标注了 `@OnCommand`、`@OnSourcing`、`@OnEvent` 的函数不可为 `private` 或 Kotlin `protected`（直接报编译错误，请改为 `internal` 或 `public`；仅无注解的私有函数会被忽略）。命令产生的每个事件都须有对应 `onSourcing`（不改状态可留空），且创建事件应用后所有非空状态属性必须已赋值（在 `onSourcing` 中初始化 `lateinit` 合法）。`StateAggregateTagsExtractor` 与打上的标签迁为 `@Access` 访问属性（[标签与基于属性的访问](#tags-and-attribute-based-access)）。
- **无 setter 的可变 `val` 属性。** 像 `val items = sortedSetOf<…>()` 或类体中的 `val` 字段仍可像 9.x 一样正常反序列化（Wow JSON 开启了 `ALLOW_FINAL_FIELDS_AS_MUTATORS`，而 Jackson 3 默认关闭）。无幕后字段的计算 getter 仅序列化、不反序列化。
- **带偏移量的日期时间。** `OffsetDateTime` 与 `ZonedDateTime` 反序列化后会保留原始偏移量（`+08:00` 保持 `+08:00`，不再像 9.x 统一转 UTC）。比较时间点请用 `isEqual` 或 `toInstant()`，不要用 `==`。`ZonedDateTime` 按偏移量而非时区名序列化，读回时为固定偏移。
- **禁止在 `onSourcing` 读取系统时钟。** 将 `System.currentTimeMillis()` / `LocalDateTime.now()` 改为事件字段或 `commit.commitTime`；测试规格会拦截任何读时钟的演化函数（[测试](../guide/testing#expect)）。
- **已删除的历史事件。** 删除类与演化函数，在 `@AggregateRoot(retiredEvents = [...])` 中列出存储名，并在映射中标记 `"retire": true`。
- **事件或状态中存了 Wow 查询类型。** `Condition` 协议已移除，内核 JSON 不含 `me.ahoo.wow.api.query` 编解码，构建期会直接拒绝持有它们的命令、事件、状态或路由。请改存自定义类型并用 `@Upgrade` 转换 9.x JSON。
- **提交元数据与决策时间。** 原接收 `DomainEvent<E>` 的演化函数改为 `(event: E, commit: EventStream)`：`createTime` → `commit.commitTime`、`header.operator` → `commit.operator?.id`、`version` → `commit.version`（[读取提交](../guide/aggregates#read-the-commit)）。命令函数中读系统时钟或注入 `Clock` 的写法改为读取 `scope.now`（毫秒时间戳），并向默认取 `LocalDate.now()` / `LocalDateTime.now()` 的辅助函数显式传入决策日期；测试中通过 `aggregateSpec(…, start = instant)` 与 `advanceTime` 控制时间。

## 处理器 {#processors}

每个处理器恰好标注 `@Saga`、`@Projection`、`@Reactor` 之一；每个 `@OnEvent` 处理函数默认是独立订阅，名为 `processor.function`。处理函数接收 `StateEvent`（或 `StateTypedEvent<S, E>`），Saga 返回的 `CommandRequest` 由运行时转换为具备确定性 ID 的命令：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#derive -->

```kotlin
@OnEvent
fun onOrderSubmitted(
    event: StateTypedEvent<OrderState, OrderSubmitted>
): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
```

移植处理器时必须关注以下行为变化：

- **跨函数顺序不再隐式保证。** 9.x（9.0–9.9）把同一服务的无状态 Saga 函数放在同一个分发器（`<context>.StatelessSagaDispatcher`）中，对同一聚合严格按事件顺序依次执行所有函数。V10 中独立订阅各有检查点、彼此无序——同一聚合也不例外（[处理函数之间的顺序](../guide/sagas#order-between-handlers)）。移植前先排查读取同一聚合且向有先后依赖的目标发命令的函数，将它们合并到同一处理函数或共享订阅。
- **处理派生命令被拒绝（`@OnRejected`）。** 原 9.x `onError` 迁至 `@OnRejected`。对于 9.x 中未处理失败（仅打日志继续）的 Saga，按命令逐一决策：
  - 不写 `@OnRejected` *（V10 默认）*：无论发往哪个上下文，派生命令被拒绝都会停放源聚合直至人工或重试恢复（[处理拒绝](../guide/sagas#handle-a-rejection)）。
  - 声明 `rejected.accept(code, …)` *（推荐用于已知可忽略错误码）*：只放行点名的错误码（记入 `wow.saga.rejection`），遇到意料之外的拒绝立即停放源聚合。
  - 返回 `Unit`：放行一切错误码——仅当 Saga 各函数无顺序依赖时安全，否则乱序到达导致的拒绝会被静默吞掉（仅记 `INFO`）。
  - 补偿不会再被补偿：`@OnRejected` 或 `@OnCommitted` 派生的命令若再次被拒，会直接停放聚合而不进入处理函数，因此多步交接中每一步需补偿的命令都应由 `@OnEvent` 派生。
- **派生请求 ID、访问属性与跨上下文流。** 9.x Saga 在派生命令上设置的字面 `requestId` 仅作为本次执行内的业务键，不再直接充当命令请求 ID（[构建命令](../guide/sagas#build-the-commands)）。读取 9.x 标签的 Saga 改为读取 `event.state` 上的访问属性。消费其他上下文事件的处理器通过对方 `*-api` jar 订阅其发布的事件流（[发布与消费事件流](../guide/published-streams)）。
- **历史回填与定时作业。** 派生命令的 Simba 或 `@Scheduled` 周期作业迁至 `@OnSchedule`（[定时命令](../guide/scheduling)）。9.x `DomainEventCompensator` 回填不能移植为新建一个带 `start = BEGINNING` 的处理函数：无论怎样声明 `start`，Saga 或反应器都会跳过从 9.x 导入的历史，且没有任何日志或停放条目（[启动 V10 并切换流量](./data#_8-start-v10-and-switch-traffic)）。发命令的回填应移植为 Saga 的 `@OnSchedule` 作业，由它返回命令并按需触发，通过 `context.queries.trusted().unbounded()` 读取（其他列表和页都有上限；跨租户范围、`targetTenant` 与按需触发见[定时作业](#scheduled-jobs)）。如果派生命令携带 `@Sensitive(DISPLAY)` 字段，须再链式调用 `.revealed()`，否则读出的是脱敏值；`CONFIDENTIAL` 字段从不显露，需从别处获取。由于每次运行以及作业自身的 cron 都会用新 ID 重发命令，目标须保持幂等（对已生效命令不做改变或拒绝），给作业设置低频 cron（如 `cron = "@yearly"`），并在后续版本移除。填充读模型的回填则是投影，无需这些：新投影会从头读取导入的历史（[重建与重放](../operate/replay)）。

### 定时作业 {#scheduled-jobs}

将 9.x 定时作业迁至 `@OnSchedule` 会带来四项差异，其中前三项不会产生任何报错提示：

- **默认时区改为 UTC。** 9.x 按服务器时区解析 cron；V10 一律按 UTC 解析，除非显式设置 `@OnSchedule(timeZone = "Asia/Shanghai")` 或 `wow.schedules.<name>.time-zone`。直接照搬每日定时任务会导致触发时刻静默偏移。
- **多租户执行方式。** 默认的 `SYSTEM` 作业只在默认租户跑一次（`context.queries` 只查默认租户；跨租户查询用 `context.queries.trusted()`，派生命令用 `targetTenant` 指定目标租户）。`TENANT` 作业按租户运行，但宿主不会自动启用：须为存量租户及新开租户调用 `wow.schedule.EnableJob`（`POST /<context>/schedule/<job>/wow.schedule.enable-job`）。
- **按需立即触发。** 作业聚合本身仅接受启用、改期与停用；如需补跑历史、人工推进或接口测试，调用运维路由 `POST /wow/ops/schedules/run-job`（[按需立即运行任务或定时器](../guide/scheduling#run-on-demand)），或保留直接发命令的应用接口。
- **仅支持 cron（无固定频率/延迟）。** 将 9.x 配置中的固定间隔换算为 `wow.schedules.<name>.cron`（例如每 5 分钟写作 `0 */5 * * * *`）。

对于发一条命令、等处理完再发下一条的 9.x 串行调度器，不能用 `@OnSchedule` 普通派生（给派生请求指定等待或超时会导致处理函数永久失败并停放作业），请选用以下两种受支持形态：

- **发往其他上下文：** 在作业中逐条调用 `context.call(request)`（等待对端提交后返回，需在 `@Sends(calls = [...])` 声明；调用自身上下文会在启动时被拒绝）。
- **发往本上下文，或需等待至提交之后：** 将调度器留在服务外部的单一进程中，用 `CommandClient` 的 `wait` 串行发送（等待超过提交阶段时以用户模式调用公开端口，见[等待能跟到哪里](../guide/calling-services#how-far-a-wait-goes)）。Wow 不为这类调度器提供分布式锁，切勿直接放在多实例服务节点内运行。

## 预留键 {#reserved-keys}

9.x 的 `PrepareKey` 变为决定函数内获取的预留键：它随事件一起提交，由内置的 `wow.reservation` 订阅按日志确认。9.x 的键是全局的，而 V10 默认按聚合类型与租户隔离（除非指定 `ReservationTenancy.SYSTEM`），请为每个键确定租户范围，并在 `migration-map.json` 的 `reservations` 中填写一致的 `namespace` 与 `tenancy`。跨多种聚合类型共享的唯一键应抽为独立聚合，个人敏感值取哈希作为其 ID（[跨聚合的唯一键](../guide/unique-keys#a-key-unique-across-aggregate-types)）。

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#take -->

```kotlin
/** Takes [name] for this brand, or rejects the command when another brand holds it. */
private suspend fun take(name: String, scope: DecideScope) {
    if (!scope.reserve(CatalogNames.BRAND_NAMES, CatalogNames.key(name))) {
        reject(Rejections.NAME_TAKEN, "Another brand is named \"${name.trim()}\".")
    }
}
```

迁移 9.x 的 `reprepare`：

- **同一聚合内改名：** 在一次决定中同时预留新键并释放旧键。
- **跨聚合转移键：** V10 无单一调用对应（[把键移给另一个聚合](../guide/unique-keys#move-a-key-to-another-aggregate)），按一致性要求二选一：可接受并发竞争时[经 Saga 交接](../guide/unique-keys#handover-through-a-saga)（最终一致）；要求任意时刻都必须有原子持有者时，将键建为[独立聚合](../guide/unique-keys#key-held-as-an-aggregate)。

完整机制见[跨聚合的唯一键](../guide/unique-keys)。

## 路由、租户与所有权 {#routes-tenancy-and-ownership}

- **Manifest 派生路由与归属模型。** 路由统一为 `POST /<context>/<aggregate>/<id>/<command>`，无租户/所有者路径前缀。固定租户迁入宿主配置；租户共享资源改为 `Ownership.TENANT`；ID 即所有者的聚合（9.x `OwnerPolicy.AGGREGATE_ID`，如购物车）改为 `idSource = AggregateIdSource.OWNER` 并删去手写所有权校验（[每个所有者一个聚合](../guide/ownership#one-aggregate-per-owner)）。聚合命令可在单次提交中同时产生领域事件与 `OwnerTransferred` 保证转移原子性（所有者固定的聚合除外），独立转移走 `wow.lifecycle.TransferOwner`。原 9.x starter 自定义路由用转换器、快照查询与 `Decision.NoOp` 改写（[HTTP 与 TypeScript 客户端](./http-and-clients)）。
- **更严格的聚合 ID 语法。** V10 拒绝含 `/`、`;`、`\`、控制字符、首尾空白、`.` / `..`、超过 256 字符或超过 512 UTF-8 字节的 ID（[聚合 ID](../reference/http#aggregate-ids)）。切换前把 `"$warehouseId/$sku"` 这类拼接规则改为安全分隔符（如 `-`）；存量非法 ID 会由 `migrate-data check` 列出供清洗或排除（[迁移数据](./data#_2-check-the-map)）。
- **区分 `@CommandRoute(enabled = false)` 的两类用途：**
  - *仅内部调用*（Saga、定时器、其他服务）：标注 `@InternalCommand`。
  - *原由手写用户 Controller 转发：* 保持公开走生成路由，将自定义 ID 推导移入 `CommandTransformer`，跨作用域逻辑改用 `Wow-Scope`。（例如 9.x 视图存储的 `SetViewPreferences`、`SetDatasetWording`、`ClearDatasetWording` 与 `ClaimView` 在 V10 保持公开：前三条由转换器推导 ID，`ClaimView` 通过 `Wow-Scope` 指定共享所有者。）

## 标签与基于属性的访问 {#tags-and-attribute-based-access}

V10 用类型化的**访问属性**（状态上标注 `@Access` 的成员）和**访问策略** Bean 取代 9.x 标签，直接与调用方声明比对（[归属与访问](../guide/ownership#declare-access-attributes)）：

- **状态推导的标签（`StateAggregateTagsExtractor`）：** 改为每个键对应一个 `@Access` 属性或无参函数（类型为 `String`、数字、`Boolean`、枚举或它们的 `Set`），每次提交自动重算。
- **命令打上的标签（`ApplyResourceTags`）：** 改为状态上的 `@Access` 字段，由聚合自身的领域命令与事件（如 `TagOrder` / `OrderTagged`）更新；演化函数全量替换这些字段（缺省字段清空，保持 9.x 整体替换语义），该命令路由取代 `PUT …/{id}/tags`。
- **既打上又推导的键：** 9.x 中提取器拥有最终决定权，因此直接建模为 `@Access` 函数，略去标签事件中的旧值。
- **无策略读取的键：** 直接舍弃并在 `migration-map.json` 中写明原因（舍弃会影响谁能读到数据）。
- **ABAC 规则：** 将 9.x `abac.*` 规则改写为 `AccessPolicy<State>` Bean，并用 `allOf` 组合比对条件：

<!-- sample: fragment -->

```kotlin
@Bean
fun orderAccess(): AccessPolicy<OrderState> = accessPolicy {
    read { caller ->
        allOf(
            OrderStateAccess.REGION isIn caller.claims("region"),
            OrderStateAccess.TEAMS containsAny caller.claims("teams"),
        )
    }
    write { caller -> ownerAndSpace(caller) }
}
```

声明名与主体属性名完全一致（包含 `abac.` 前缀，除非身份提供方已去掉前缀）。访问策略会整体取代默认的所有者与空间校验（读写皆然），凡 9.x 依赖默认校验之处请用 `ownerAndSpace(caller)` 补写（[编写访问策略](../guide/ownership#write-an-access-policy)）。特别注意三项「默认拒绝」的收紧变化：

- **无对应声明的调用方：** 默认拒绝（9.x 默认放行全部聚合）；需单独授权如 `allowIf(caller.hasRole("auditor"))`。
- **缺少该属性值的聚合：** 任何比对都不匹配（9.x 视为公开）；如需公开，在 `anyOf` 中显式写出 `isNull()` 或使用 `allowAll()`。
- **尚未盖章的导入事件流：** 在访问策略下对调用方不可见，直到 `migrate-data snapshot`（或后台访问遍历）完成盖章（[迁移数据](./data#_7-the-access-attributes)）。

在 `migration-map.json` 中用 `"tags": true` 映射 9.x 标签事件，并将每个标签键对应到目标访问属性（[映射文件](../reference/migrate-data#tags)）。

## 迁移映射 {#the-migration-map}

所有改名、上下文变更、修订号升级、事件退役与预留键均记录在 `migration-map.json`（格式版本 `1`）：

<!-- sample: fragment -->

```json
{
  "format": 1,
  "headers": { "app_id": "app_id" },
  "aggregates": [
    {
      "from": "example-service.order",
      "to": "example.order",
      "commands": [{ "from": "create_order", "to": "CreateOrder" }],
      "events": [
        { "from": "order_created", "fromRevision": "0.0.1", "to": "OrderCreated", "toRevision": 1, "upgrade": "upgradeOrderCreatedFrom1" },
        { "from": "order_archived", "to": "OrderArchived", "retire": true }
      ],
      "reservations": [{ "from": "order_no", "namespace": "order.number", "tenancy": "TENANT" }]
    }
  ]
}
```

务必映射 9.x 代码**可能**产生的所有命令与事件，而不仅限于当前库里已存在的记录——切换前 9.x 新写出的未映射事件会直接中止导入。重命名的状态字段登记在 `"state": {"fields": …}` 下供 `compare` 对齐。`migrate-data check` 会在写入任何数据前先校验整份映射（[迁移数据](./data)）。

## 测试 {#tests}

`AggregateSpec<A, S>` 改为基于生成模型的函数式 `aggregateSpec`（`given`、`whenCommand`、`expectEvents`、`expectRejected(code)`、`expectState`）。保留原有全部场景，并为新增的拒绝码、`@Upgrade` 升级函数，以及移除所有权策略后的作用域守卫补齐用例（[测试领域代码](../guide/testing)）。

::: warning 连续的 `whenCommand` 会依次衔接状态
在 9.x 中，同一个 `on { … }` 或 `givenEvent(…) { … }` 块里并列的 `whenCommand` 各自从同一个 given 起点出发，彼此独立。在 V10 中，一个 spec 是一条连续序列，后一个 `whenCommand` 直接作用于前一个留下的聚合状态。如果逐行照搬，代码能编译通过，但后续场景会跑在错误状态上。请把每组并列调用改写为 given 之后的 `fork(…) { whenCommand(…) { … } }` 分支（[分叉开头相同的场景](../guide/testing#fork-scenarios-that-share-a-beginning)）。
:::

### 聚合 spec {#aggregate-specs}

| 9.x | V10 |
| --- | --- |
| `class XSpec : AggregateSpec<A, S>({ on { … } })`（`@TestFactory`） | `@Test fun x() = aggregateSpec(model) { … }`（单测试）或 `@TestFactory fun x() = aggregateSpecTests(model) { … }`（每步骤与分叉独立成测试） |
| `aggregateVerifier<A, S>()` 链式阶段（Kotlin / Java） | `aggregateSpec`：`.whenCommand(c).expect…().verify()` → `whenCommand(c) { expect… }`；`.then()` / `.then(false)` → 下一个 `whenCommand`；`.fork { … }` → 检查块内的 `fork(name) { … }`。仅支持 Kotlin |
| `inject { register(service) }` | 传给生成的模型工厂（`orderModel(name, inventory)`）；参数按服务类型命名（`InventoryService` 对应 `inventoryService`），同类型多依赖用 `@DependencyName` 区分（[测试领域代码](../guide/testing#arrange-and-act)）。分支覆写用 `fork(name, model = …)` |
| `inject { register(clock) }` | `aggregateSpec(model, start = instant)` 配合 `advanceTime(duration)` 驱动 `DecideScope.now` |
| `name("…")` | `@Test` 函数名，或 `aggregateSpecTests` 中各步骤与分叉名 |
| `givenOwnerId(…)`、`givenSpaceId(…)` | `given` / `givenState` 上用 `scope = Scope(owner, space)`；`whenCommand` 上用 `target = TargetScope.of(scope = Scope(owner, space))` |
| `givenEvent(event) { … }`、`givenEvent(arrayOf(…)) { … }` | 独立步骤 `given(vararg events)`；`givenState(state, version)` 保留；`givenState(stateAggregate)` → `givenState(state, version, scope)` |
| `whenCommand(command, header, ownerId, spaceId)` | `whenCommand(command, target, requestId, expectedVersion, headers, operator, caller) { … }` |
| 同一 given 下并列的 `whenCommand` | `fork(…)` 分支（见上方警告） |
| 已验证阶段的 `ref("name")`、`fork("name") { … }` | `ref("name")` 与 `fork(name, from = "name") { … }`，或在检查块内用 `fork { … }` |
| `.verify()`、`.verify(false)` | 检查块结束时自动执行（遇首条失败即停）；`aggregateSpecTests` 中各步骤独立失败互不影响 |
| 已验证阶段的 `stateRoot`、`stateAggregate`、`verifiedResult` | `expectState { … }`、`expectVersion`、`expectScope`、`expectDeleted`，以及检查块内的 `error` 与 `results` |
| `TestValidator` | 已移除：校验归准入层 `CommandValidator`；改在 HTTP 层测试，或在领域测试中自行引入 Bean Validation 实现（[命令的约束](../guide/testing#command-constraints)） |
| `TestGlobalIdGeneratorFactory` | 无需配置：spec 中 `DecideScope.ids` 默认生成确定性顺序 ID |

### 聚合期望 {#aggregate-expectations}

| 9.x | V10 |
| --- | --- |
| `expectNoError()` | `expectNoError()` |
| 基于 `ExpectedResult` 的 `expect { … }` | 下方各项期望，以及 `error` 和 `results` |
| `expectError()`、`expectError { … }`、`expectErrorType(X::class)` | 抛出的异常用 `expectError<X> { … }`；返回或抛出的拒绝用 `expectRejected(code)` |
| `expectEventType(A::class, B::class)` | `expectEventTypes(A::class, B::class)` |
| `expectEventCount(n)` | `expectEventCount(n)` |
| `expectEvent<E> { … }`、`expectEventBody<E> { … }`（取首个匹配） | `expectEvent<E> { … }`（要求**恰好**一个类型为 `E` 的事件）；多事件用 `expectEvents(…)` |
| `expectEventStream { … }`、`expectEventIterator { … }` | 整条流用 `expectEvents(…)` / `expectEventTypes(…)`；信封元数据用 `expectEventEnvelope<E> { … }` |
| 事件的 `aggregateId`、`version`、`commandId`、`requestId`、`header` | `expectEventEnvelope<E> { ref.id; version; commandId; requestId; headers }` |
| 事件的操作人与创建时间 | `expectEventEnvelope<E> { operator; commitTime }`（单事件提交） |
| `expectState { … }`、`expectState(Consumer)` | `expectState { … }` 或 `expectState(expected)` |
| `Consumer` 与 `Class` 重载 | 已移除（仅 Kotlin DSL，避免 lambda 重载歧义） |
| `expectStateAggregate { aggregateId }` | spec 的 `id` |
| `expectStateAggregate { version }` | `expectVersion(n)` |
| `expectStateAggregate { deleted }` | `expectDeleted()` |
| `expectStateAggregate { ownerId; spaceId }`、标签 | `expectScope(scope)`、`expectAccess(attributes)` |

注意：`expectEvent` 与 Saga 的 `expectCommand` 现在要求**恰好匹配一个**（9.x 仅取首个）；未提交事件的命令使用 `expectUnchanged()`。

### Saga spec {#saga-specs}

| 9.x | V10 |
| --- | --- |
| `class XSpec : SagaSpec<T>({ on { … } })`、`sagaVerifier<T>()` | `sagaSpec(<saga>Handlers(…)) { … }` 或 `sagaSpecTests` |
| `inject { … }` | 传给生成的处理器工厂构造参数；读查询用 `givenQueries(queries)` |
| 命令网关与消息工厂 | 已移除：同步调用改用 `answerCalls { … }` 打桩 |
| `functionFilter { … }`、`functionName("onX")` | `whenEvent(event, handler = "onX")` |
| `whenEvent(event)`、`whenEvent(event, state, ownerId, spaceId)` | 本上下文：`givenAggregate(model, id, history…)` 接 `whenEvent(events, by = …)`；外部状态：`whenEvent(stateEvent(ref, state, events…, scope = …))`；对端事件：`publishedEvent(name, body)` |
| `expectCommandType(X::class)` | `expectCommandTypes(X::class)` |
| `expectCommandCount(n)` | `expectCommandCount(n)` |
| `expectCommandBody<C> { … }`（取首个匹配） | `expectCommand<C> { … }` 或 `expectCommand(body, to = ref)`（精确单条匹配）；多条用 `expectCommands(…)` |
| `expectCommand<C> { … }`（消息信封） | `expectCommandEnvelope<C> { … }`（含 `ref`、各 ID、作用域、请求事实、操作人与 `body`） |
| `expectCommandStream`、`expectCommandIterator` | `commands`、`expectCommands(…)`、`expectCommandTypes(…)` |
| `expectNoCommand()`、`expectNoError()`、`expectError…` | 名称不变；`expectError<X>()` 同聚合 spec |
| `expect { … }`、`.verify()` | 上方各项期望加 `commands`、`calls`、`handled`、`error`；检查块可选 |

V10 新增测试能力（9.x 无对应）：

- `whenRejected`、`whenCommitted`、`answerCalls` 与 `expectCalls`（覆盖 Saga 回执与同步调用）；
- `whenRedelivered` 与 `whenDeliveredLate`（验证重复投递与延迟乱序容错）；
- `expectRetried`、`expectParked`、`expectDeterministic`（Saga 专属）与 `expectHandledBy`；
- 处理器的分叉与测试树；
- 内存快照查询（`givenQueries` / `wow-test-query` 的 `givenSnapshots`）、定时断言，以及 `projectionSpec`、`reactorSpec`、`scheduleSpec`（均附带 `*Tests` 孪生函数）。

详细用法见[测试领域代码](../guide/testing)。

## Skill 无法代劳的部分 {#what-the-skill-cannot-do}

遇到以下 V10 不提供的 9.x 构造，Skill 会如实报告并记录决策，绝不模拟已移除的行为：

- **自定义路由、HTTP 方法与路径/请求头变量：** 客户端与网关规则必须改用 Manifest 路由。
- **已移除注解与 Swagger 元数据：** `bindingErrors`、`@VoidCommand`、`@Order` 及大多数 Swagger 注解无 V10 对应；唯一例外是 `@Schema` 的 `title` 和 `description`，V10 会直接读取为摘要与描述（[为字段写文档](../guide/aggregates#document-its-fields)）。
- **9.x Redis 事件存储：** `migrate-data` 仅支持读取 MongoDB。
- **Java 领域模型与 `AggregateVerifier` 测试：** 不支持，需改写为 Kotlin。
- **宿主 Jackson 定制与类路径模块：** `WowJson` 使用独立映射器，不受 `spring.jackson.*`、Jackson 定制器/映射器 Bean、类路径 Jackson 模块或无公共 getter 字段的影响。若枚举属性需忽略大小写，请在属性上标注 `@field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_VALUES])`（标在枚举类上无效）。
- **命令体严格 JSON 类型校验：** 9.x 容忍的隐式转换（如数字传 `"7"`、`String` 传 `1`、整数传 `1.5`）在 V10 中直接报 `wow.command.malformed` 并点名属性（[JSON 中的值](../reference/json-values)）。
- **命令体未知属性拒绝：** 9.x 会静默忽略多余或拼错的可选属性；V10 直接以 `wow.command.malformed`（`unknown-property`）拒绝并指出路径。调用方只能发送 Manifest 声明的成员（命令的计算属性视为已知），因此升级节点必须先于发送新字段的客户端。（事件、快照与集群消息仍忽略未知属性以保向后兼容。）
- **状态事件重发与按版本重新分发：** 10.0 暂不提供（规划于 10.x），改用重试停放条目。
- **运行时动态注册的 `MessageFunction`：** 改写为带注解的处理器。

下一步：[配置项](./configuration)、[HTTP 与 TypeScript 客户端](./http-and-clients)，随后进行[迁移数据](./data)与[切换](./cutover)。
