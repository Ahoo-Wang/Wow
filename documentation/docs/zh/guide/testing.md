---
title: 测试领域代码
description: 无需启动服务器、数据库或 Kafka，直接在真实 Wow 内核上毫秒级测试聚合、Saga、投影、反应器、定时任务、服务路由与访问策略。
outline: deep
---

# 测试领域代码

在多数框架中，验证一条业务规则往往需要拉起 Spring 容器、堆砌大量 Mock 甚至启动外部数据库。Wow 的 `wow-test` DSL 让你的领域代码**直接在真实内核与内存日志上毫秒级运行**——并在每次测试时自动校验事件确定性、状态纯净度、Manifest Schema 一致性与 Saga 幂等性。本页介绍极速内存领域测试；如需验证 HTTP 路由、Spring 装配及真实数据库或消息容器，见[测试服务](./testing-services)。

全部测试步骤与断言 API 的完整速查表，见[测试 DSL 参考](../reference/test-dsl)。

## 引入依赖 {#set-up}

在 `testImplementation` 中添加 `me.ahoo.wow:wow-test`（版本由 `wow-bom` 管理）。所有测试入口位于 `me.ahoo.wow.test` 包：

- `aggregateSpec` / `aggregateSpecTests`——测试聚合、并发冲突、定时命令与访问策略。
- `sagaSpec` / `sagaSpecTests`——测试 Saga、回执、同步调用与 `expectDeterministic()`。
- `projectionSpec` / `reactorSpec`——测试读模型更新、重复投递幂等性与异常重试分类。
- `scheduleSpec` / `scheduleSpecTests`——通过拨动虚拟时钟测试 `@OnSchedule` 定时任务。

当处理器或路由测试需要查询内存快照时，再引入 `me.ahoo.wow:wow-test-query`（[在测试中查询](#reads)）。从 9.x `AggregateSpec` / `SagaSpec` 迁移见[迁移源码](../migrate/source#tests)。

## 测试聚合 {#aggregates}

使用 KSP 生成的 `accountModel()` 工厂测试快速开始里的银行账户：

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import me.ahoo.test.asserts.assert
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

class AccountSpec {
    private val model = accountModel()

    @Test
    fun `opening an account names its owner`() = aggregateSpec(model, id = "alice") {
        whenCommand(OpenAccount("Alice")) {
            expectEvents(AccountOpened("Alice"))
            expectState { owner.assert().isEqualTo("Alice") }
        }
    }

    @Test
    fun `a deposit adds to the balance`() = aggregateSpec(model, id = "alice") {
        given(AccountOpened("Alice"))
        whenCommand(Deposit(100)) {
            expectEvents(Deposited(100))
            expectState { balance.assert().isEqualTo(100) }
        }
    }

    @Test
    fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
        given(AccountOpened("Alice"), Deposited(100))
        whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
        whenCommand(Withdraw(30)) {
            expectEvents(Withdrawn(30))
            expectState { balance.assert().isEqualTo(70) }
        }
    }
}
```

向生成的模型工厂直接传入领域服务桩（如 `orderModel(paymentPolicy = ...)`）。若模型声明了 `@Access` 访问属性，必须传入对应的生产访问策略（`aggregateSpec(model, caller = …, policy = documentAccess)`）——遗漏它会像节点启动一样直接报错。

### 准备与执行 {#arrange-and-act}

`aggregateSpec` 的核心步骤（完整参数列表见[测试 DSL 参考](../reference/test-dsl)）：

- **前置准备：** `given(vararg events)`（提交前置事件）、`givenState(version) { … }`（跳过重放直接设初始状态）、`givenRecords(...)`（重放旧修订号或已退役事件）、`givenReservation(namespace, key, owner)`、`givenCommands(...)`。
- **发送命令：** `whenCommand(command, caller = …, target = …) { … }`、`whenConflicted(command, competing = …, conflicts = 1) { … }`（验证 `onAppendFailure` 补偿与乐观锁重试）、`asCaller(caller) { … }`。
- **时钟与分支：** `advanceTime(duration) { … }`、`expectNothingDue(within)`、`ref(name)` 与 `fork(name, from) { … }`。
- **事件升级：** `expectUpgradesReadPublishedRecords(record)` 验证事件升级函数在存储记录与脱敏发布记录上结果一致（[随事件流转的升级函数](./event-evolution#an-upgrade-that-travels)）。

### 断言期望 {#expect}

`whenCommand { … }` 中的核心断言（完整列表见[测试 DSL 参考](../reference/test-dsl)）：

- **事件与状态：** `expectEvents(...)`、`expectEventTypes(...)`、`expectEvent<E> { … }`、`expectUnchanged()`、`expectVersion(n)`、`expectDeleted()`、`expectState { … }`、`expectState(expected)`。
- **拒绝与异常：** `expectRejected(code) { … }`、`expectError<T> { … }`、`expectNoError()`、`expectCompensated(times) { … }`、`expectContended(attempts)`。
- **范围、返回值与定时：** `expectResult(key, value)`、`expectScope(scope)`、`expectAccess(attributes)`、`expectScheduled(key, command, rule)`、`expectScheduleCancelled(key)`。

::: tip 每次提交自动执行的四项架构不变量校验
即使不写额外断言，`aggregateSpec` 也会在每次提交后自动拦截以下缺陷：
1. 命令函数直接修改了 `state`，而非通过返回事件演化状态。
2. 在时钟前进以及切换到不同 JVM 默认时区（`GMT+14:00`、`GMT-11:00`）与区域设置（`tr-TR`、`en-US`）后，从已提交事件重算出的状态 JSON 与当前不一致——立即揪出非确定性的 `Instant.now()`、随机数，以及隐式默认时区或区域读取。若构建开启了 JUnit 5 并行执行（`junit.jupiter.execution.parallel.enabled=true`），请为测试类（及其他依赖默认时区/区域的测试）添加 `@ResourceLock(Resources.TIME_ZONE)` 与 `@ResourceLock(Resources.LOCALE)`。
3. 提交的事件或状态不符合编译期 Manifest Schema，或在未标注路径泄露了 `@Sensitive` 值。
4. 演化逻辑依赖映射的键序，或在两个状态成员间共享同一个可变对象：事件按 PostgreSQL `jsonb` 的键序保存（[JSON 中的值](../reference/json-values)），每条命令都基于从其 JSON 按该顺序读回的状态（如同加载快照）做决定，而重放校验仅从事件重算——因此依赖写入顺序的演化，或修改由更早命令或 `given(...)` 加入的共享可变对象的命令，会触发重放失败（在 `givenState` 内构造的共享——重放同样从其 JSON 起步——或在 `given(...)` 历史内已完成的修改不会被检测到），针对结果的断言也会捕获假定写入顺序的命令逻辑。
:::

### 直接从给定状态开始 {#start-from-a-state}

当测试场景位于很长的历史之后时，直接从指定版本的状态起步（状态会像真实快照一样经 JSON 往返验证）：

<!-- sample: examples/eshop/payment/payment-domain/src/test/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentSpec.kt#given-state -->

```kotlin
@Test
fun `a payment given as succeeded should be refunded`() = paymentSpec {
    givenState(version = 2) {
        onSourcing(PaymentRequested(ORDER, AMOUNT))
        onSourcing(PaymentSucceeded(TRANSACTION))
    }
    whenCommand(RefundPayment(REFUSED), expectedVersion = 2) {
        expectEvents(PaymentRefunded(REFUSED))
        expectState { transactionId.assert().isEqualTo(TRANSACTION) }
    }
}
```

### 从共享前缀分叉多个场景 {#fork-scenarios-that-share-a-beginning}

用 `fork` 与 `ref` 从同一前置状态分叉多条独立路径——每个分支独占一份日志、定时器、预留键与时钟副本，互不干扰：

<!-- sample: examples/eshop/payment/payment-domain/src/test/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentSpec.kt#fork -->

```kotlin
@Test
fun `a requested payment should end confirmed and refunded, or failed`() = paymentSpec {
    givenCommands(RequestPayment(ORDER, AMOUNT))
    ref("requested")
    fork("confirmed") {
        givenCommands(ConfirmPayment(TRANSACTION))
        whenCommand(RefundPayment(REFUSED)) { expectEvents(PaymentRefunded(REFUSED)) }
    }
    fork("failed") {
        givenCommands(FailPayment(DECLINED))
        whenCommand(ConfirmPayment(TRANSACTION)) {
            expectRejected(Payment.Rejections.WRONG_STATUS)
            expectState { status.assert().isEqualTo(PaymentStatus.FAILED) }
        }
    }
    // The forks left the payment as requested.
    whenCommand(RefundPayment(REFUSED)) {
        expectRejected(Payment.Rejections.WRONG_STATUS)
        expectState { status.assert().isEqualTo(PaymentStatus.REQUESTED) }
    }
    fork(from = "requested") {
        whenCommand(FailPayment(DECLINED)) { expectEvents(PaymentFailed(DECLINED)) }
    }
}
```

还可以给单个分支传入不同策略构造的模型实例：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSpec.kt#fork-model -->

```kotlin
// One branch runs with another payment policy: the same model the compiler generated, built with other
// services, on a copy of the order so far.
fork("express", model = orderModel(paymentPolicy = PaymentPolicy(EXPRESS_GRACE))) {
    whenCommand(ConfirmOrderStock(CAP)) {
        expectScheduled(
            Order.PAYMENT_GRACE_PERIOD,
            CancelOrder(Order.PAYMENT_TIMEOUT),
            ScheduleRule.after(EXPRESS_GRACE),
        )
    }
}
```

### 以动态测试树运行 {#a-tree-of-tests}

配合 JUnit `@TestFactory`，`aggregateSpecTests` 会把每条命令与每个分支展开为独立测试节点，某条分支失败不会掩盖其余分支的结果：

<!-- sample: examples/eshop/payment/payment-domain/src/test/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentSpec.kt#tree -->

```kotlin
/**
 * The same lifecycle as a tree of tests: each command is a test and each fork a container, forked from the checks
 * of the request, so a failing branch is reported on its own and the others still run.
 */
@TestFactory
fun `a payment's lifecycle`() = aggregateSpecTests(paymentModel(), id = ORDER) {
    whenCommand(RequestPayment(ORDER, AMOUNT)) {
        expectEventTypes(PaymentRequested::class)
        fork("confirmed") {
            whenCommand(ConfirmPayment(TRANSACTION)) {
                expectEventTypes(PaymentSucceeded::class)
                fork("refunded") {
                    whenCommand(RefundPayment(REFUSED)) { expectEvents(PaymentRefunded(REFUSED)) }
                    whenCommand(ConfirmPayment(TRANSACTION)) { expectRejected(Payment.Rejections.WRONG_STATUS) }
                }
            }
            whenCommand(FailPayment("too late")) { expectRejected(Payment.Rejections.WRONG_STATUS) }
        }
        fork("failed") {
            whenCommand(FailPayment(DECLINED)) { expectEvents(PaymentFailed(DECLINED)) }
            whenCommand(RefundPayment(REFUSED)) { expectRejected(Payment.Rejections.WRONG_STATUS) }
        }
    }
    whenCommand(RefundPayment(REFUSED)) { expectRejected(Payment.Rejections.WRONG_STATUS) }
}
```

### 测试定时命令 {#scheduled-commands}

使用 `advanceTime` 拨动虚拟时钟，即可像真实运行时一样触发聚合上到期的定时命令：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSpec.kt#schedule -->

```kotlin
@Test
fun `an unpaid order should cancel itself once its grace period has passed`() = orderSpec {
    given(submitted, OrderAwaitingValidation, OrderStockItemConfirmed(MUG))
    whenCommand(
        ConfirmOrderStock(CAP)
    ) { expectScheduled(Order.PAYMENT_GRACE_PERIOD, CancelOrder(Order.PAYMENT_TIMEOUT), ScheduleRule.after(GRACE)) }
    advanceTime(GRACE) {
        expectEvents(OrderCancelled(Order.PAYMENT_TIMEOUT))
        expectState {
            status.assert().isEqualTo(OrderStatus.CANCELLED)
            cancelReason.assert().isEqualTo(Order.PAYMENT_TIMEOUT)
        }
    }
}
```

Cron 规则遵循与运行时相同的合并策略；发送失败默认重试 10 次后停放；发往其他聚合的定时通过 `expectScheduled(…, target = …)` 断言，并在目标聚合的测试中验证执行。

### 命令校验约束 {#command-constraints}

`aggregateSpec` 直接运行内核决定，不执行 Bean Validation（`@NotBlank`、`@Positive`）、HTTP JSON 反序列化与请求头检查——这些由服务端测试覆盖（[测试服务](./testing-services)）。若要在领域模块内单独测试 Jakarta 校验注解，可在 `testImplementation` 引入 Hibernate Validator：

<!-- sample: fragment -->

```kotlin
// build.gradle.kts: testImplementation("org.hibernate.validator:hibernate-validator:<the server's version>")
private val validator = Validation.byDefaultProvider().configure()
    .messageInterpolator(ParameterMessageInterpolator())
    .buildValidatorFactory().validator

validator.validate(CancelOrder(reason = "")).map { "${it.propertyPath}" }.assert().containsExactly("reason")
```

## 测试 Saga {#sagas}

每个 `@Saga`、`@Projection` 或 `@Reactor` 都会由编译器生成 `<processor>Handlers(services…)` 工厂。`sagaSpec` 喂入已提交事件（通过 `givenAggregate` + `whenEvent`，或为对端视图手动构造 `stateEvent`），并用 `expectDeterministic()` 验证重放确定性：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSagaTest.kt#saga -->

```kotlin
@Test
fun `an order awaiting validation should reserve each product's stock in the inventory`() = sagaSpec(handlers) {
    // The order's model sources its state from its history; the commit after it is version 2.
    val order = givenAggregate(model, ORDER, OrderSubmitted(items))
    whenEvent(OrderAwaitingValidation, by = AwaitStockValidation::class) {
        expectCommands(
            stock.ref(order.ref.tenantId, "mug") to ReserveStock(ORDER, 5),
            stock.ref(order.ref.tenantId, "cap") to ReserveStock(ORDER, 1),
        )
        // Handling the commit again derives the same requests, which the inventory decides once: the spec
        // gives each handling a fresh context, as the runtime does.
        expectDeterministic()
    }
}
```

每个处理函数都会拿到经 JSON 往返解码、映射键按 PostgreSQL `jsonb` 顺序排列的独立状态与事件副本，与真实节点隔离一致。完整的步骤与断言表（`whenEvent`、`whenRedelivered`、`whenDeliveredLate`、`expectCommands`、`expectHandledBy` 等）见[测试 DSL 参考](../reference/test-dsl)。

### 业务拒绝与提交回执 {#rejections-and-receipts}

使用 `whenRejected` 与 `whenCommitted` 将派生命令的结果回传给 `@OnRejected` 或 `@OnCommitted`（拒绝码必须是对端生成的错误码常量或 `FrameworkCodes`）：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSagaTest.kt#rejected -->

```kotlin
@Test
fun `a reservation the inventory refused should cancel the order`() = sagaSpec(handlers) {
    val order = givenAggregate(model, ORDER, OrderSubmitted(items))
    whenEvent(OrderAwaitingValidation, by = AwaitStockValidation::class) {
        val cap = commands.single { it.ref.id == "cap" }
        whenRejected(cap, EshopInventoryContract.Stock.Errors.INSUFFICIENT, "Only 0 of cap are available, not 1.") {
            expectHandledBy("onReserveRejected")
            expectCommand(
                CancelOrder("cap cannot be reserved: Only 0 of cap are available, not 1."),
                to = order.ref
            )
            // The same receipt again derives the same request.
            expectDeterministic()
        }
    }
}
```

### 同步调用 {#synchronous-calls}

使用 `answerCalls` 桩化 `context.call` 的返回值（`committedResult`、`rejectedResult`、`failedResult` 或直接抛异常）：

<!-- sample: examples/eshop/basket/basket-domain/src/test/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSagaTest.kt#calls -->

```kotlin
@Test
fun `an order the ordering context refuses should park the checkout`() = sagaSpec(handlers) {
    answerCalls { rejectedResult(it, EshopOrderingContract.Order.Errors.WRONG_STATUS) }
    basket()
    whenEvent(checkedOut, by = CheckoutBasket::class, operator = alice) {
        // The saga lets the call's rejection through: a business outcome, so the runtime parks the basket at once.
        val rejected = expectParked().cause as CommandRejectedException
        rejected.code.assert().isEqualTo(EshopOrderingContract.Order.Errors.WRONG_STATUS)
    }
}
```

### 在测试中查询 {#reads}

处理函数需要查询快照时，通过 `wow-test-query` 传入 `givenQueries(memoryQueries(access = listOf(documentAccess)) { snapshot(model, id, *events) })`。它基于类路径上编译出的 Manifest 与对端 `@StateView` 契约运行真实查询引擎，与生产节点一样校验租户、所有者、访问策略与存储能力。

### 失败、重试与停放 {#failures-retries-and-parking}

使用 `expectRetried(attempt)` 与 `expectParked(attempt)` 直接验证 `@Retry` 分类结果，无需真正等待退避时间（[测试失败与重试](./failures#test-it)）。

## 投影与反应器 {#projections-and-reactors}

向 `<processor>Handlers(...)` 传入假端口（仓储或邮件客户端），再用 `projectionSpec` 或 `reactorSpec` 验证：

- `whenRedelivered()` 验证至少一次投递的幂等性（[测试投影](./projections#test-them)）。
- `whenDeliveredLate(version)` 验证乱序重放不会用旧版本覆盖新状态。
- `expectRetried()` / `expectParked()` 验证重试预算与异常分类。

## 定时任务 {#scheduled-jobs}

使用 `scheduleSpec(handlers, start)` 测试 `@OnSchedule` 定时任务：调用 `enable(job)`、`advanceTime(duration) { expectCommands(...) }`、`reschedule`、`disable` 或 `whenTick(tick)`。完整示例见[定时命令](./scheduling#test-it)，全部 API 见[测试 DSL 参考](../reference/test-dsl)。

## 服务路由 {#service-routes}

使用 `routeCall(caller, target, queries, commands, requestId)` 配合 `memoryQueries { … }` 与 `answeringCommandClient { call -> call.committed(...) }` 直接测试自定义 `@ServiceRoute`（[测试服务路由](./service-routes#test-a-route)），准入与身份范围校验与真实节点完全一致。

## 访问策略 {#access-policies}

使用 `accessPolicySpec(model, policy)` 直接针对聚合状态与调用方声明验证 `accessPolicy<S> { … }` 规则（[测试访问策略](./ownership#test-a-policy)）。

## 检验编译器生成物 {#what-the-compiler-generated}

在领域模块中直接断言 KSP 生成的绑定索引与 Manifest 片段：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/OrderingDomainModelProviderTest.kt#provider -->

```kotlin
@Test
fun `the binding index should name the context and the fragment and build the order model`() {
    provider.context.assert().isEqualTo("eshop-ordering")
    provider.fragment.assert().isEqualTo("META-INF/wow/manifest/eshop-ordering/eshop-ordering-domain.json")
    provider.models(Dependencies.of(PaymentPolicy(30.minutes))).map { it.type.toString() }
        .assert().containsExactly("eshop-ordering.order")
    val ports = Dependencies.of(OrderSummaries { _, _ -> }, BuyerNotifications { _, _, _ -> })
    provider.processors(ports).map { it.name }.assert().containsExactlyInAnyOrder(
        "OrderProcessSaga.onOrderSubmitted",
        "OrderProcessSaga.onOrderAwaitingValidation",
        "OrderSummaryProjection.onEvent",
        "ShipmentNotifier.onOrderShipped",
    )
}
```

做契约测试时无需接触内部 API：`wow-test` 提供 `queryIndexesOf` / `stateSchemaOf` / `statePropertiesOf`，`wow-test-query` 提供 `serviceManifest` / `peerContracts` / `snapshotFieldsOf`，`wow-test-spring-boot` 提供进程内渲染的 `serviceOpenApi`。所有生成类均带 `@WowGenerated`，覆盖率工具会自动跳过（[覆盖率配置](./generated-code#coverage)）。

## 超出领域测试之外 {#beyond-domain-tests}

用极速内存领域测试覆盖全部业务规则；仅在验证 HTTP 路由、Bean Validation 与鉴权时启动服务端测试（`wowServer<App>("dev")`）；在 `integrationTest` 套件（`./gradlew integrationTest`）中运行 PostgreSQL、MongoDB、Kafka 与 ClickHouse 容器测试（[测试服务](./testing-services)）。
