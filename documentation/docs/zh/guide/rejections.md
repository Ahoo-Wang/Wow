---
title: 拒绝与错误码
description: 使用声明式错误码拒绝命令，配置 HTTP 状态码与结构化扩展数据，并在调用方、对端、Saga 与测试中清晰处理拒绝结果。
outline: deep
---

# 拒绝与错误码

告别将预期业务拒绝与 500 服务端崩溃混为一谈。在 Wow 中，聚合拒绝是一等、强类型的领域结果：只需声明一次 `@ErrorCode` 常量，Wow 便会自动将其发布至 Manifest、映射为标准 RFC 9457 HTTP 响应、生成编译期安全的对端常量、向 Saga 路由 `@OnRejected` 回执，并将业务拒绝与技术重试及故障停放彻底隔离。

## 拒绝，还是失败 {#reject-or-fail}

决定函数可以通过以下方式干净地拒绝命令而不写入任何数据（除非拒绝显式附带事件，[见下文](#reject-with-events)）。通过 `onAppendFailure` 登记的补偿会被执行，调用方收到错误码与消息，且无论命令来源如何，拒绝永远不会触发重试或停放。使用同一请求 ID 重发不带事件的拒绝会重新决定（状态未变时再次拒绝）；带事件的拒绝则直接返回已记录的结果。*（经 Kafka 命令主题到达的命令，其摄入端会等待检查点越过拒绝后再处理该聚合的下一条主题命令，确保崩溃重读看到一致状态；但经端口、进程内 Saga/定时器或节点转发到达的提交不受此限制，见[持久的命令摄入](../operate/kafka#durable-command-intake)。）* 拒绝消息面向人类展示，请编写清晰易懂的文案。

| 决定函数的行为 | 调用方收到 |
| --- | --- |
| 返回 `Decision.reject(code, message)` | 声明的错误码及对应 HTTP 状态码（默认 `422`） |
| 调用 `reject(code, message)`（`me.ahoo.wow.api.decide` 或作用域方法）或抛出 `RejectedException(Rejection.of(code, message))` | 与返回 `Decision.reject` 完全相同 |
| 在领域代码中调用 `require` / `requireNotNull`，或直接抛出精确的 `IllegalArgumentException` | `wow.command.invalid`（`400`） |
| 调用 `check`、`checkNotNull`、`error`（`IllegalStateException`），或抛出其他任意异常 | 命令以 `wow.command.failed`（`500`）**失败**：不写入任何数据、异常原因记入日志且不透传内部消息，重试同样失败 |

- **仅限领域包内抛出的精确 `IllegalArgumentException`：** 只有在应用的领域或 API 包内直接抛出的精确 `IllegalArgumentException` 才归为 `wow.command.invalid`（`400`）。其子类（如 `NumberFormatException`、API 误用校验）、任何 `IllegalStateException`（`check`/`checkNotNull`/`error`）、协程取消，以及由 JDK 或第三方库抛出的异常一律导致命令以 `wow.command.failed`（`500`）失败，绝不泄漏内部消息。
- **不要吞掉拒绝：** 切勿用宽泛的 `catch (e: Exception)` 包裹 `reject` 或 `require`，否则会吞掉拒绝让命令继续执行。决定函数中调用外部系统时，应显式捕获外部异常并以聚合错误码拒绝；应用的 Problem 映射器（[HTTP API](../reference/http#mapped-failures)）不会拦截命令失败。
- **格式校验与状态拒绝的分工：** 仅依赖命令自身数据的校验（数量为正、非空字符串、非空列表）应使用命令类上的 Jakarta Bean Validation 约束，在准入阶段直接拦截（[编写聚合](./aggregates#check-its-shape)）。需要结合聚合状态或调用方上下文的规则，才使用声明式 `@ErrorCode` 拒绝（仅需简单消息的入参守卫适合 `require`）。

| 规则依赖 | 放置位置 | 调用方收到 |
| --- | --- | --- |
| 仅依赖命令自身 | 命令类上的 Jakarta 约束（`@field:Positive`、`@field:NotBlank`、`@field:NotEmpty`；单个嵌套对象用 `@field:Valid`，集合元素用 `List<@Valid OrderItem>` 并开启 `-Xemit-jvm-type-annotations`：[检查它的形状](./aggregates#check-its-shape)） | `wow.command.invalid`（`400`）与字段级 `violations` |
| 依赖聚合状态或调用方 | 带 `@ErrorCode` 的 `Decision.reject` / `reject` | 声明的错误码及状态码（默认 `422`） |

## 声明错误码 {#declare-the-codes}

在聚合根内嵌套的 `object` 中，用 `@ErrorCode` 标注 `String` 类型的 `const val` 声明错误码：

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

- **本地名与完整名：** 不含点号的本地名会被编译器和内核自动限定为 `<context>.<aggregate>.<code>`（如 `eshop-ordering.order.wrong-status`），调用方、回执、HTTP 响应与 Manifest 中呈现的始终是完整名。含点号的名称按原样作为上下文级共享错误码（如 `eshop-ordering.closed`）。
- **HTTP 状态码：** `status` 取值范围 `400`–`599`（默认 `422`）。状态冲突推荐 `409`，子实体不存在推荐 `404`，调用方无权限推荐 `403`。
- **描述：** `description` 随错误码一并发布到 Manifest。
- **命名规范：** 必须为字符串字面量，由点号分隔的若干段组成，每段匹配 `[A-Za-z0-9][A-Za-z0-9_-]*`（模块内唯一，严禁以 `wow.` 开头）。向 `Decision.reject` 或 `Rejection.of` 传入 `wow.` 错误码会被拒绝；绕过它们强行返回 `wow.` 错误码会使命令以 `wow.command.failed`（`500`）失败，保留消息并将所选码记入 `rejectedCode` 扩展字段。

## 用错误码拒绝 {#reject-with-a-code}

在命令函数中传入本地错误码名称及面向人类的说明消息：

<!-- sample: examples/eshop/inventory/inventory-domain/src/main/kotlin/me/ahoo/wow/example/eshop/inventory/domain/stock/Stock.kt#reserve -->

```kotlin
fun onCommand(command: ReserveStock, scope: DecideScope): StockReserved? = when {
    command.orderId in state.reservations -> null
    command.quantity > state.available -> reject(
        Rejections.INSUFFICIENT,
        "Only ${state.available} of ${scope.command.ref.id} are available, not ${command.quantity}.",
    )

    else -> StockReserved(command.orderId, command.quantity)
}
```

消息可包含金额、ID、当前状态等排查信息，调用方应始终依据错误码而非消息文本做分支判断。**严禁在拒绝消息中放入敏感信息**：停放聚合的原因会原样引用该消息并透传至运维路由、控制台与停放 Webhook（[停放的聚合记录什么](./failures#what-a-parked-aggregate-records)）。

若客户端需要结构化上下文数据而无需解析文本，可传入 `extensions`：`Decision.reject(code, message, extensions = …)`。扩展键值对会随命令错误返回，并作为顶层成员写入 HTTP RFC 9457 Problem。

## 带事件的拒绝 {#reject-with-events}

当拒绝本身需要记录状态变化（例如累加密码错误次数以触发锁定，或记录低于保留价的竞拍出价）时，可将事件附着于拒绝一并返回或抛出：

<!-- sample: fragment -->

```kotlin
@OnCommand(produces = [AttemptFailed::class])
fun onCommand(command: Unlock): Unlocked =
    if (command.code == state.code) {
        Unlocked(command.code)
    } else {
        reject(Rejections.WRONG_CODE, "Wrong code.", events = listOf(AttemptFailed(command.code)))
    }
```

- **一等聚合事件：** 这些事件会由聚合演化并与拒绝在同一事件流、下一版本号下原子提交，状态、投影与 Saga 均可感知。须在 `@OnCommand(produces = [...])` 中声明除返回类型外的拒绝事件——未声明事件或生命周期事件（如 `AggregateDeleted`）会使命令以 `wow.command.undeclared-event` 失败且不写入数据（缺少演化函数同样导致失败）。已存有此类事件的历史日志重放不受影响。
- **调用方响应与版本号：** 调用方依然收到带有错误码与状态码的拒绝，结果中的 `version` 为拒绝事件推进后的新版本（纯拒绝则返回决定时看到的版本）。
- **副作用回滚：** 被拒决定中设置的定时调度不会提交，预留键自动释放，`onAppendFailure` 补偿照常执行。
- **重试幂等：** 使用同一请求 ID 重试会作为重复请求直接返回事件流中记录的同一拒绝与版本号。
- **等待终点：** 等待快照、投影或 Saga 的调用方会在拒绝提交（`committed`）后立即收到该拒绝（由执行节点或处理拒绝事件的被等订阅先到达者返回）。这些事件派生的下游 Saga 命令仍会继续执行，但调用方的等待不再追踪它们。
- **创建命令禁止携带事件：** 创建命令对应的聚合尚不存在，因此附带事件会被丢弃（每种命令类型记录一次告警；测试会直接失败并指明命令）。拒绝创建命令时请勿附带事件。

## 在转换器中拒绝 {#reject-in-a-transformer}

`CommandTransformer` 可在命令进入聚合前调用 `reject(code, message)` 直接拒绝请求：

<!-- sample: fragment -->

```kotlin
override suspend fun transform(input: CommandInput): CommandTarget {
    val chargeback = input.body as ChargebackNotified
    if (chargeback.merchantReference.isBlank()) {
        reject(Payment.Rejections.UNKNOWN_PAYMENT, "Chargeback ${chargeback.disputeId} names no payment.")
    }
    return CommandTarget.of(recordChargeback, RecordChargeback(chargeback.disputeId, chargeback.reason), chargeback.merchantReference)
}
```

- **错误码限定：** 本地名会按目标/挂载聚合自动限定（如 `eshop-payment.payment.unknown-payment`）。请在对应聚合根中用 `@ErrorCode` 声明以同步 HTTP 状态码到 Manifest（未声明码默认返回 `422`）。
- **响应与副作用：** 准入层直接返回携带错误码、消息、扩展字段及状态码的拒绝。因未执行聚合决定，附带的事件会被丢弃并记录一次告警；转换器抛出的其他异常均返回不暴露原因的 `500`。
- **已提交请求的重试保持幂等：** 即使转换器在每次尝试时都会运行，同一命令类型（指明同一聚合或不指明聚合）沿用同一 `Wow-Request-Id` 重试时，只要发送方仍有权触及原已提交聚合，就会返回原提交作为重复应答。请为每条独立请求分配各自的 `Wow-Request-Id`，并依据不可变的命令标识而非易变查询定位目标；跨聚合类型与 MongoDB 分区边界见[重试与幂等性](../reference/retry-and-idempotency)。

## 调用方收到什么 {#what-the-caller-receives}

- **HTTP 客户端：** 返回错误码对应的 HTTP 状态码及 `application/problem+json` 响应体，包含 `type: "urn:wow:error:<code>"`、完整 `code` 与 `version`（拒绝事件推进后的版本或决定版本；创建命令拒绝无 `version`）。完整格式见[线上协议](../reference/protocols)。
- **Kotlin 客户端（`CommandClient`）：** 聚合拒绝、准入拒绝以及下游处理函数/Saga 派生命令拒绝均抛出 `CommandRejectedException`，暴露完整 `code`、`error` 与字段 `violations`（[通过结果区分命令本身还是下游失败](./calling-services#when-what-failed-came-after-the-command)）：

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#rejected -->

```kotlin
// An order of no items breaks SubmitOrder's constraints: the ordering refuses it at admission, typed.
val rejected = assertRejected {
    basket.bean<CommandClient>().of(alice).wait(SubmitOrder(emptyList()), "client-alice-2")
}
rejected.code.assert().isEqualTo("wow.command.invalid")
rejected.violations.single().path.assert().isEqualTo("items")
```

- **对端服务：** 直接使用上游 API 生成契约中的编译期常量（如 `EshopOrderingContract.Order.Errors.WRONG_STATUS`）进行比对，无需硬编码字符串。
- **Saga：** 在 `@OnRejected` 处理器中接收拒绝回执并触发补偿（[处理拒绝](./sagas#handle-a-rejection)）。
- **测试：** 通过 `expectRejected(code)`（支持本地名或完整名）断言拒绝，并用常规断言校验拒绝事件与状态（[测试领域代码](./testing#expect)）。注意 `aggregateSpec` 不经过准入层，命令的 Jakarta 约束应在服务端测试中验证（`400 wow.command.invalid`）。

## 命令的失败记录在哪里 {#where-a-commands-failure-is-recorded}

拒绝属于正常业务应答，绝不重试或停放；技术故障则由发起方记录与处理：

| 命令来源 | 发生技术故障时 |
| --- | --- |
| Saga（派生命令） | 在对应聚合上停放该 Saga 订阅，直至重试或跳过 |
| Kafka 命令摄入 | 在命令偏移量处将目标聚合停放于摄入端下 |
| 定时器 | 自身重试耗尽后将聚合停放于 `wow.timers.sends` 下 |
| HTTP 请求或同步调用（`Wow-Call`） | 作为 RFC 9457 Problem 返回调用方（记入指标、日志与链路追踪，不写入失败台账）；当调用方无 Kafka 命令主题且只等待 `accepted` 时，节点会在界限内重试非不可恢复的失败，并把仍未恢复的以 `skipOnly` 停放在 `wow.commands.accepted` 下 |

拒绝与失败分开统计：由 `wow.command.rejections` 按错误码计数，并以 `INFO` 级别记录聚合、命令类型、错误码与请求 ID（[可观测性](../operate/observability)）。

## 决定函数里的远程调用 {#remote-calls-in-a-decide-function}

决定函数在乐观锁版本冲突或未提交命令重试时会重新执行，因此其中的远程调用必须要么**幂等**，要么在 `onAppendFailure` 中**撤销**（[撤销外部动作](./aggregates#undo-an-outside-act)）。实践中通常更建议在决定之前获取外部事实——通过 `CommandTransformer` 补全命令，或交由 Saga 调用后再发送结果。

- **Wow 客户端自动派生幂等请求 ID：** Wow 客户端会根据当前决定命令的聚合类型、租户、`requestId` 及顺序调用序号自动推导发出命令的 `requestId`，使重试自动去重。请保持外部调用按稳定的顺序串行执行（若目标、命令体、并发方式或协程调度器在重试间会改变，则显式传入 `CommandRequest.requestId`）。在 `onAppendFailure` 中撤销的调用应将 `scope.attemptKey()` 设为幂等键，避免下一次尝试命中已撤销调用的缓存结果。完整推导规则见[重试与幂等性](../reference/retry-and-idempotency#derived-request-ids-in-decide-functions-and-service-routes)。
- **错误映射：** 远程调用失败对当前命令的影响，取决于这次调用是否可能已经生效：
  - **确证未提交：** Wow 客户端抛出的 `CommandRejectedException` 只有在证明被调用命令的任何一次尝试都没有提交（被调用命令自身在 `COMMITTED` 阶段被拒绝，或在 `ACCEPTED` 阶段返回 `wow.command.request-voided`），且错误码为领域错误码、`wow.command.invalid` 或 `wow.command.refused` 时，才作为当前命令的拒绝透传；同样能证明未提交的其他框架错误码转为 `wow.command.failed`（`500`，目标错误码记入 `rejectedCode` 扩展）。
  - **可能已提交：** `ACCEPTED` 阶段的其他拒绝、被调用命令提交之后的拒绝（`HANDLED` 阶段，或由它派生的 Saga 命令被拒绝），以及超时或以未知结果结束的 Wow 客户端调用，均返回 `wow.command.unknown`（`503`，`retry: same-request`），使沿用同一请求 ID 的重试不会把这次调用执行两遍。
  - **非 Wow 调用：** 其他客户端的 I/O 错误与第三方异常使当前命令以 `wow.command.failed`（`500`）失败。

## 框架用来拒绝的错误码 {#codes-the-framework-rejects-with}

格式错误、未授权、聚合不存在或版本冲突的命令会在到达决定函数前由准入层拦截并返回 `wow.*` 错误码。类路径存在 Bean Validation 实现时，违反 Jakarta 约束的命令返回 `wow.command.invalid`（`400`），并在 `violations` 中逐项列出属性路径、约束名与消息。全部框架错误码及状态码见[错误码参考](../reference/error-codes)。
