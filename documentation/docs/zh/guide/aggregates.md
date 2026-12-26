---
title: 编写聚合
description: 编写聚合的命令、命令函数与状态；注入领域服务、预留唯一键、补偿外部副作用以及在决策中定时命令。
outline: deep
---

# 编写聚合

::: tip 只写业务领域，省去全套样板代码
在传统 Spring 服务中，实现一个业务写操作往往需要控制器、请求 DTO、参数校验胶水、乐观锁重试循环、幂等表、事务发件箱（Outbox）以及 OpenAPI 注解。在 Wow 中，**你只需编写命令数据类、`onCommand` 决策函数和 `onSourcing` 状态演进函数**——即可开箱获得原子单写提交、`Wow-Request-Id` 自动去重（**写**）、自动 REST 路由、OpenAPI 3.1、强类型客户端与可查快照（**用**）。
:::

聚合是做出业务决策的最小单位：它一次接收一条命令、审视当前状态，并产出事实事件。本页以 eShop 的 `Order` 聚合为例逐步编写。背后的编程模型见[决定与演化](../concepts/programming-model)。

## 代码放在哪里 {#where-the-code-goes}

一个聚合跨越所属上下文的两个模块：

| 模块 | 包含内容 | 由谁读取 |
| --- | --- | --- |
| `*-api` | 命令与事件（纯数据类） | 本服务，以及向它发命令或消费其事件的对端服务 |
| `*-domain` | `@AggregateRoot` 根类及其状态类 | 仅本服务 |

KSP 编译器在构建期生成模型工厂、处理器绑定、查询字段常量和 Manifest 片段，运行时不做反射扫描。

## 编写命令 {#write-the-commands}

命令是位于 `*-api` 模块的数据类，只承载调用方的业务意图——不携带身份信息（租户、所有者与空间来自已认证调用方，期望版本来自 `If-Match`）。命令类不能带泛型类型参数（每种载荷各写一个具体命令类；`List<OrderItem>` 等泛型属性或已绑定类型参数的泛型基类均可）。无载荷命令使用 `data object`（如 `ShipOrder`）。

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
    @field:NotEmpty @field:Valid val items: List<OrderItem>,
)
```

命令能否创建聚合直接声明在命令类上：

| 注解 | 受理条件 | 默认 HTTP 路由 |
| --- | --- | --- |
| `@CreateAggregate` | 聚合尚不存在（否则 `wow.aggregate.exists`） | `POST /<context>/<aggregate>/<command>`（服务端分配 ID）与 `…/{id}/<command>` |
| `@AllowCreate` | 无论聚合是否已存在 | 同上 |
| 不标注 | 聚合必须已存在（否则 `wow.aggregate.not-found`） | `POST /<context>/<aggregate>/{id}/<command>` |

不带 `{id}` 的创建命令会先按 `Wow-Request-Id` 查找此前是否已创建过聚合，因此重试绝不会创建重复聚合。`idSource = AggregateIdSource.OWNER` 的聚合每条命令都提供不带 `{id}` 的路由，默认指向调用方自己的聚合（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。

### 检查它的形状 {#check-its-shape}

只依赖命令自身结构的规则（数量为正、非空字符串、非空列表）应写成命令属性上的 Jakarta Bean Validation 约束，使用 Kotlin `@field:` 目标（嵌套对象加 `@field:Valid`）：

<!-- sample: examples/eshop/basket/basket-api/src/main/kotlin/me/ahoo/wow/example/eshop/basket/api/basket/BasketCommands.kt#add-item -->

```kotlin
/**
 * Adds [quantity] of [productId] at [unitPrice] to the basket, creating the basket on its first item. Adding a product
 * already in the basket adds to its quantity, at the new price. The constraints are the command's shape: the gateway
 * checks them before the basket decides, and answers a violation `wow.command.invalid` (400).
 */
@AllowCreate
@Summary("Add an item to the basket")
data class AddBasketItem(
    val productId: String,
    @field:Positive val unitPrice: BigDecimal,
    @field:Positive val quantity: Int,
)
```

- **全入口前置校验**：HTTP 路由、进程内 `CommandClient`、Saga、定时器与跨上下文命令在进入决策前均会执行校验（返回 `400 wow.command.invalid` 及逐字段 `violations`）。已提交的命令即便时间型约束过期，按原请求 ID 重试仍返回原提交（对端中继与分片作业除外）；服务自己发出且未经转换器的命令重试会进入目标聚合车道，在已进入该车道的在途尝试之后证实（卡顿旧属主、丢应答的追加或多节点 `Routing.LOCAL` 下的更早尝试仍可能后提交；外部请求在首次尝试仍在途时于 `ACCEPTED` 阶段返回 `400`，按同一 `Wow-Request-Id` 继续重试）。
- **自动成为契约**：约束会编译为 Manifest 和 OpenAPI 的 JSON Schema 校验关键字（`exclusiveMinimum`、`minLength` 等），生成的客户端与 Swagger UI 在发请求前即可校验。收紧约束属于破坏性变更（[Manifest 兼容性规则](../reference/compatibility-rules)）。
- **依赖状态的规则留在 `onCommand`**：凡涉及聚合状态、调用方声明或跨字段业务不变量的规则，均在 `onCommand` 中通过 `reject(code, message)` 拒绝（[拒绝与错误码](./rejections)）。

`*-api` 依赖 `jakarta.validation:jakarta.validation-api`，服务端引入 Bean Validation 实现（如 `spring-boot-starter-validation`）。

### 为字段写文档 {#document-its-fields}

`@Summary` 对应 Manifest 的 `title`，`@Description` 对应 `description`，并自动同步到 OpenAPI、TypeScript 客户端注释、`<State>View` KDoc 与查询字段描述符：

<!-- sample: examples/eshop/basket/basket-api/src/main/kotlin/me/ahoo/wow/example/eshop/basket/api/basket/BasketCommands.kt#change-quantity -->

```kotlin
/** Changes the quantity of [productId] in the basket to [quantity]. */
@Summary("Change an item's quantity")
data class ChangeBasketItemQuantity(
    @Summary("Product")
    @Description("The id of the product whose quantity changes; it is in the basket.")
    val productId: String,
    @Summary("Quantity")
    @field:Positive val quantity: Int,
)
```

属性未标注时会自动继承所重写接口或父类属性的摘要与描述；文案修改不会触发 Manifest 兼容性报错。若已有 Swagger `@Schema(title, description)` 注解，Wow 在缺少 `@Summary`/`@Description` 时会自动回退读取（见[Swagger `@Schema` 回退规则](../reference/schema-and-serialization#swagger-schema-fallback-for-field-documentation)）。

### 在命令体中指明聚合 {#name-the-aggregate-in-the-body}

当命令的业务载荷本身已包含聚合 ID（例如补货命令中的 `productId`）时，在该属性上标注 `@AggregateId`，调用方无需在路径或 `CommandRequest` 中重复传入：

<!-- sample: fragment -->

```kotlin
@AllowCreate
@Summary("Restock a product")
data class RestockProduct(
    @AggregateId val productId: String,
    @field:Positive val quantity: Int,
)
```

- 仅暴露 `POST /<context>/<aggregate>/<command>`（不带 `{id}`），Saga 直接用 `body.toCommandRequest()` 发送。准入在授权前提取 ID，确保访问策略能看到 `<aggregate>/<id>`。
- 支持普通 `String`、计算属性（`val stockId: String get() = "$warehouseId-$sku"`），或在创建命令上使用可空 `String?`（为 `null` 时由服务端生成）。空白/非法 ID 或外部额外传入不一致 ID 均返回 `400 wow.command.malformed`。
- 直接标注在 Kotlin 属性上（勿写 `@get:AggregateId`），属性必须可被 Jackson 正常读写（不可 `@JsonIgnore`），且不可用于 `@Unaddressed`、挂载命令或 `AggregateIdSource.OWNER` 聚合。
- **迁移护栏（`UnmarkedAggregateId`）**：Wow 10 绝不按属性名 `id` 隐式猜测聚合 ID。若命令存在未标注 `@AggregateId` 的 `String` 类型 `id` 属性，创建命令会报编译错误、更新命令会报编译警告：请标注 `@AggregateId`、删掉冗余路径绑定字段改读 `command.ref.id`（[迁移源码](../migrate/source#what-a-command-body-holds)），或在其确为普通业务字段时加 `@Suppress("UnmarkedAggregateId")`。

### 只在内部受理的命令 {#keep-a-command-internal}

仅由内部 Saga、定时器或集群对端触发、绝不允许终端用户直接调用的命令，使用 `@InternalCommand`：

<!-- sample: examples/eshop/payment/payment-api/src/main/kotlin/me/ahoo/wow/example/eshop/payment/api/payment/PaymentCommands.kt#internal -->

```kotlin
/**
 * Records that the gateway approved the payment, under its [transactionId]. The gateway saga sends it, and only it:
 * the command is internal, so the public port serves no route of it, and a client cannot confirm a payment the gateway
 * never charged.
 */
@InternalCommand
@Summary("Confirm a payment")
data class ConfirmPayment(
    val transactionId: String,
)
```

- **公开端口返回 `404`**：与不存在的路径完全一致，防止探测；同时从 OpenAPI 与生成的 TypeScript 客户端中自动剔除。
- **内部端口与平台路径照常可用**：Saga、定时器、进程内 `CommandClient` 以及通过内部端口调用的对端服务（受 `wow.callers.<service>.commands` 与网络边界控制，见[关闭内部端口](../operate/security#close-the-internal-port)）均可发送。
- 将公开命令改为 `@InternalCommand` 在 `checkWowManifest` 中属于破坏性变更；系统命令永不可标为内部。

## 编写聚合根 {#write-the-root}

用 `@AggregateRoot` 标注聚合根类并在构造函数中接收状态。编译器会自动绑定所有非私有且标注 `@OnCommand` 或名为 `onCommand` 的方法：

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

**支持的返回值**：

| 返回值 | 含义 |
| --- | --- |
| `Decision.events(e1, e2, …)`、单个事件或 `List<Event>` | 原子追加这些事件为同一条事件流 |
| `Decision.NoOp`、`Unit`、`null` 或空列表 | 命令已接受，不写入事件 |
| `Decision.reject(code, message)` 或 `reject(…)` | 以声明的错误码拒绝命令（[拒绝与错误码](./rejections)） |

**核心编译规则**：
- **每个函数对应一个 `final` 命令类**：命令函数不能接收密封类、接口、抽象类或 `open` 类（每条命令是独立路由）；复用逻辑请提取私有方法。
- **返回 `Decision` 时声明产出事件**：在 `@OnCommand(produces = [...])` 中列出所有可能产出的事件类，供 Manifest 发布与内核校验（只拒绝或无变更的函数用 `@Suppress("UnlistedEvents")` 消除警告）。返回非密封接口或抽象类属于编译错误。
- **处理器归位**：`@OnCommand`/`@AfterCommand` 写在 `@AggregateRoot` 类上；`@OnSourcing` 写在状态类（或自带状态的根类）上；`@OnEvent`/`@OnSchedule`/`@OnRejected`/`@OnCommitted` 写在处理器类上。同一函数不能身兼两种处理器。
- **聚合命名**：默认取根类的蛇形命名（`Order` → `order`，`ViewPreferences` → `view_preferences`），或由 `@Name` 指定。名称须符合 `[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?`，且 `schedule` 与 `snapshot` 在每个上下文中均为保留名。

## 读取准入后的命令 {#read-the-admitted-command}

需要准入元数据时，将首个参数声明为 `Command<X>` 而非 `X`：

| 成员 | 内容 |
| --- | --- |
| `body` | 命令体 `X` |
| `ref` | 上下文、聚合名、租户与聚合 ID |
| `scope` | 调用方的所有者与空间（已按聚合归属过滤） |
| `headers` | 宿主保留的请求事实（`wow.http.request-facts`），例如 `app_id` |
| `causation`、`operator` | 因果链与操作人 |

<!-- sample: fragment -->

```kotlin
fun onCommand(command: Command<SubmitFeedback>): FeedbackSubmitted =
    FeedbackSubmitted(command.body.text, app = command.headers["app_id"])
```

无需在 `onCommand` 内重复编写归属权判断：内核会自动执行默认归属规则与 `AccessPolicy`（[归属与访问](./ownership#what-the-kernel-checks)）。

## 使用领域服务 {#take-domain-services}

命令参数之后的参数可以是领域服务（由宿主按类型绑定 Spring Bean，同类型多个 Bean 时用 `@DependencyName("…")` 按名绑定）或 `DecideScope`：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#confirm-stock -->

```kotlin
/**
 * Confirms one product. A confirmation the order does not wait for changes nothing: one read again from the
 * stock stream, or one that arrives after another product's shortage cancelled the order (that reservation is
 * released when the inventory hears of the cancellation).
 */
// Decision: the last confirmation produces two events, the item's and the order's.
@OnCommand(
    produces = [OrderStockItemConfirmed::class, OrderStockConfirmed::class],
    schedules = [CancelOrder::class],
)
fun onCommand(command: ConfirmOrderStock, paymentPolicy: PaymentPolicy, scope: DecideScope): Decision {
    val waiting = state.status == OrderStatus.AWAITING_VALIDATION &&
        command.productId in state.products() &&
        command.productId !in state.confirmedProducts
    if (!waiting) {
        return Decision.NoOp
    }
    val confirmed = OrderStockItemConfirmed(command.productId)
    if (state.confirmedProducts + command.productId != state.products()) {
        return Decision.events(confirmed)
    }
    scope.schedule(
        PAYMENT_GRACE_PERIOD,
        ScheduleRule.after(paymentPolicy.gracePeriod),
        CancelOrder(PAYMENT_TIMEOUT)
    )
    return Decision.events(confirmed, OrderStockConfirmed)
}
```

- **I/O 执行模式**：阻塞 I/O（如 JDBC）标注 `@Blocking`（运行在虚拟线程上），异步调用使用 `suspend`，或返回 Reactor `Mono`（需引入 `wow-reactor`）。
- **决策超时**：涉及 I/O 的决策函数连同 `@AfterCommand` 受 `wow.executor.decide-timeout` 限制（默认 2 分钟，可按聚合覆盖；`0` 为不限时），超时返回 `504 wow.command.decide-timeout` 且不提交任何事件。虚拟线程中断与冲突重试细节见[重试与幂等矩阵](../reference/retry-and-idempotency#kernel-write-path-retries-and-compensations)。

### 查询读侧 {#query-the-read-side}

决策需要校验其他聚合的快照时，可将 `me.ahoo.wow.api.read` 中的 `QueryApi`（或跨租户受信查询 `NodeQueryApi`）作为服务参数注入。若调用方或 Saga 已知该事实，优先通过命令体传入——决策内查询在冲突重试时会重复执行，且快照相对事件日志存在异步延迟。

使用 `scope.command.recordedCaller`（仅包含命令记录的租户、作用域与操作人，不含角色与声明，保证在重试与主题投递时行为一致）：

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: QueryApi, scope: DecideScope): BookLent {
    queries.of(scope.command.recordedCaller).snapshots<AccountState>().state(command.accountId)
        ?: reject("library.book.no-account", "No account ${command.accountId}.")
    return BookLent(command.accountId)
}
```

需要绕过策略统计时（例如统计某账号借书总数），注入 `NodeQueryApi` 并调用 `trusted()`——**务必自行按 `scope.command.ref.tenantId` 过滤租户**：

::: warning 受信读取跨租户
`trusted()` 会读取全部租户的数据。多租户服务中务必显式加上 `tenantId(scope.command.ref.tenantId)` 过滤。
:::

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: NodeQueryApi, scope: DecideScope): BookLent {
    val lent = queries.trusted().snapshots<BookState>().count(
        countQuery {
            filter {
                tenantId(scope.command.ref.tenantId)
                "state.account" eq command.accountId
            }
        },
    )
    if (lent.count >= MAX_BOOKS) {
        reject("library.book.too-many", "Account ${command.accountId} has $MAX_BOOKS books.")
    }
    return BookLent(command.accountId)
}
```

读取抛出的意外异常会使命令失败（`500 wow.command.failed`）。在 `aggregateSpec` 中可传入 `memoryQueries { snapshots(...) }` 进行测试（[测试领域代码](./testing)）。

## 向内核请求更多能力 {#ask-the-kernel-for-more}

`DecideScope` 提供与本次事件提交原子绑定的内核能力：

| 成员 | 作用 |
| --- | --- |
| `command` | 当前受理的 `Command<*>` |
| `now` | 决策时间戳（毫秒，将作为提交时间写入——务必用它而非系统时钟，以便测试控制时间） |
| `ids` | 节点 ID 生成器 |
| `putResult(key, value)` | 向本次应答附加临时键值结果（不落盘，重复重试时不再次返回） |
| `reject(code, message)` | 以错误码和可选 `extensions` 拒绝命令（[拒绝与错误码](./rejections#reject-with-a-code)） |
| `reserve(namespace, key)` / `release(namespace, key)` | 原子预留或释放跨聚合唯一键（[唯一键](./unique-keys#reserve-a-key)） |
| `onAppendFailure { … }` / `attemptKey()` | 为外部副作用注册追加失败补偿与本次尝试唯一键（[见下文](#undo-an-outside-act)） |
| `afterAppend { … }` | 提交成功后尽力执行的钩子（适合预热缓存；必须可靠执行的动作请放到 Saga/反应器） |
| `schedule(key, rule, command, target)` / `cancelSchedule(key)` | 与事件原子提交定时命令或取消定时（命令类须在 `@OnCommand(schedules = [...])` 中声明） |

挂起决策内启动的并发子协程可同时调用 `DecideScope`（同一次尝试的预留共用同一个占用 ID）；决策结束后再调用 `reserve`、`release`、`schedule` 或 `cancelSchedule`，或尝试尘埃落定后再调用 `onAppendFailure`、`afterAppend` 或 `putResult`，都会立即抛出 `Misuse.State`。

<!-- sample: fragment -->

```kotlin
fun onCommand(command: QuoteShipping, scope: DecideScope): ShippingQuoted {
    val cost = rates.costOf(state.weight, command.destination)
    scope.putResult("cost", cost)
    return ShippingQuoted(command.destination, cost)
}
```

## 撤销外部动作 {#undo-an-outside-act}

若决策在事件追加前执行了外部副作用（例如银行卡预授权），用 `scope.attemptKey()` 作为幂等键，并通过 `scope.onAppendFailure` 注册撤销逻辑：

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: PayOrder, scope: DecideScope): Decision {
    val authorization = payments.authorize(state.totalAmount, key = scope.attemptKey())
    scope.onAppendFailure { payments.void(authorization) }
    return Decision.events(OrderPaid(authorization.id))
}
```

- **两类外部调用**：
  1. **可撤销调用**使用 `scope.attemptKey()`（每次尝试全新生成），防止冲突或拒绝重试时命中已被撤销调用的缓存应答。
  2. **不撤销的 Wow 客户端调用**默认自动根据当前命令和调用序号派生确定性请求 ID（[重试与幂等矩阵](../reference/retry-and-idempotency#derived-request-ids-in-decide-functions-and-service-routes)）。
- **何时触发 `onAppendFailure`**：拒绝、`Decision.NoOp`、抛异常、版本冲突（重决前）、存储确凿拒收或检测到重复请求时，按后进先出顺序无超时等待执行。
- **无法触发的场景**：追加结果未知（`wow.command.unknown`）或进程宕机——对不可逆外部动作应同时配置外部过期或对账机制。
- **唯一键预留（`reserve`）**：自动注册自身补偿（确凿未追加时放弃持有）。预留与释放的键随追加事件一起写入日志，由内置 `wow.reservation` 订阅按日志确认与释放，因此未知结果或追加后崩溃均不会丢失；内核在追加后也会立即释放，让被释放的键立刻空闲。仅当没有任何已追加条目记录该持有时，才在 30 秒过期后由下一次预留接管。
- **测试**：在 `aggregateSpec` 中使用 `whenConflicted`、`expectCompensated` 与 `expectContended`（[测试领域代码](./testing)）。

## 编写状态 {#write-the-state}

状态类为每个事件提供一个纯内存、无 I/O 的溯源函数，标注 `@OnSourcing` 或命名为 `onSourcing`：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderState.kt#sourcing -->

```kotlin
fun onSourcing(event: OrderSubmitted) {
    items = event.items
    totalAmount = event.items.fold(BigDecimal.ZERO) { total, item ->
        total + item.unitPrice.multiply(BigDecimal(item.quantity))
    }
    status = OrderStatus.SUBMITTED
}
```

- **可变或不可变**：原地修改返回 `Unit`，不可变状态返回精确状态类型（返回可空、超类型或子类型在构建期被拒绝）。
- **保证可序列化**：首个事件前为所有属性赋初值；可变集合放在公开 `val` 或带 `private set` 的 `var` 中（不要藏在仅含 getter 的私有字段后）；状态、根类和事件不得带泛型类型参数，也不得持有 `me.ahoo.wow.api.query` 类型。详见[Schema 内省与序列化规则](../reference/schema-and-serialization#states-and-snapshot-round-trip-probing)。
- **禁止在 `onCommand` 中改状态**：`aggregateSpec` 会在每次决策前后对比状态，直接修改状态即测试失败。
- **访问属性**：在状态成员上标 `@Access` 以供 `AccessPolicy` 鉴权（[归属与访问](./ownership#declare-access-attributes)）。

### 构造初始状态 {#construct-the-initial-state}

生成的模型通过以下四种构造函数形态之一构造空状态（优先主构造函数，否则取参数最少的可调用构造函数）：

| 构造函数 | 内核传入 |
| --- | --- |
| `()` | 不传参（**推荐**——ID 与租户已保存在 `ref` 与事件流中） |
| 全部参数均有默认值 | 不传参，保留默认值（注意 `(id: String = "")` **不会**收到聚合 ID） |
| `(id: String)`（无默认值） | 聚合 ID |
| `(id: String, tenantId: String)`（无默认值） | 按位置传入聚合 ID 与租户 ID |

### 读取提交信息 {#read-the-commit}

在 `onSourcing` 的第二个参数接收 `EventStream`，即可读取确定的提交元数据（`commitTime`、`operator`、`version`、命令 ID）——实时决策与未来重放完全一致：

<!-- sample: fragment -->

```kotlin
fun onSourcing(event: OrderPaid, commit: EventStream) {
    paidAt = commit.commitTime
    paidBy = commit.operator?.id
}
```

`commit.commitTime` 与决策时的 `scope.now` 完全一致。不可变状态写作 `(event, commit): OrderState`，代码 DSL 模型使用 `evolve<E> { event, commit -> … }`。

### 不要读取时钟 {#read-no-clock}

状态必须是事件的纯函数：**严禁在状态属性或溯源函数中读取系统时钟或随机源**。时间取自事件或 `commit.commitTime`，ID 取自决策时的 `scope.ids`，状态只存截止时间而不计算 `isExpired`。

`aggregateSpec` 在每次提交后会等待 JVM 时钟前进并重放状态，若序列化 JSON 不同立即失败。若要在构建期拦截粗粒度日期调用（如 `LocalDate.now()`），可在领域模块启用 detekt 的 `ForbiddenMethodCall` 与 `ForbiddenImport`（需在带类型解析的 `detektMain` 中运行）：

<details>
<summary>在领域模块禁止时钟与随机源调用的 detekt 配置</summary>

```yaml
style:
  ForbiddenMethodCall:
    active: true
    methods:
      - value: 'java.lang.System.currentTimeMillis'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.lang.System.nanoTime'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Instant.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalDate.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.OffsetDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.ZonedDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.YearMonth.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Year.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Clock.systemUTC'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Clock.systemDefaultZone'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'kotlin.time.Clock.System.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.util.Date.<init>()'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.util.UUID.randomUUID'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'kotlin.uuid.Uuid.Companion.random'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.lang.Math.random'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.util.Random.<init>()'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.util.concurrent.ThreadLocalRandom.current'
        reason: 'A state reads no random source: the event carries the value.'
  ForbiddenImport:
    active: true
    imports:
      - value: 'kotlin.random.Random'
        reason: 'A state reads no random source: the event carries the value.'
```

</details>

## 在每条命令之后执行代码 {#run-code-after-every-command}

在聚合根上标注 `@AfterCommand`（或命名为 `afterCommand`），可在每条未被拒绝的匹配命令（由 `include`/`exclude` 控制）后执行。它读取命令执行前的状态，可在同一次原子提交中追加事件，也可拒绝或中止整条命令（触发 `onAppendFailure` 补偿且不写入任何事件）。

## 生命周期命令 {#lifecycle-commands}

每个聚合默认支持 `me.ahoo.wow.api.lifecycle` 中的四条系统命令：`DeleteAggregate`、`RestoreAggregate`、`TransferOwner` 与 `TransferSpace`。

- 已删除的聚合拒绝除 `RestoreAggregate`、`CancelSchedule` 及标注 `@OnCommand(onDeleted = true)` 以外的所有命令。
- 幂等的生命周期操作（恢复未删除聚合、转移给当前所有者/空间，或命令函数返回冗余的 `AggregateDeleted`/`AggregateRestored`）会转为无操作并释放本次临时预留的唯一键。
- 通过 `@AggregateRoot(lifecycle = [...])` 收窄启用列表（空列表表示全部禁用）。`Ownership.TENANT` 与 `AggregateIdSource.OWNER` 聚合默认排除 `TransferOwner`（显式列入会导致编译失败）。

## 测试它 {#test-it}

用 `aggregateSpec` 在毫秒级内存测试中验证命令决策、拒绝、版本冲突、定时器与状态确定性：[测试领域代码](./testing)。

## 下一步 {#next}

- [拒绝与错误码](./rejections)：声明带 HTTP 状态码和结构化扩展的领域错误码。
- [编写 Saga](./sagas)：将已提交事件编排为可靠的跨聚合流程。
- [从其他系统导入](./importing)：按原始历史时间戳导入外部系统聚合。
