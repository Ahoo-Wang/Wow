---
title: 拒绝与错误码
description: 用声明的错误码拒绝命令，为它指定 HTTP 状态和结构化数据，并以调用方、对端、Saga 或测试的身份读取它。
outline: deep
---

# 拒绝与错误码

被聚合拒绝的命令是一种业务结果，而不是程序的错误。聚合返回一个带稳定错误码的拒绝，除非拒绝带有事件，否则什么都不写，并告诉调用方原因。本页说明怎样声明错误码，以及每种调用方收到什么。

## 拒绝，还是失败 {#reject-or-fail}

决定函数可以用三种方式拒绝命令，结果都一样：什么都不写（拒绝可以带事件，见[下文](#reject-with-events)），用 `onAppendFailure` 登记的补偿会执行，调用方拿到错误码和消息，用同一个请求 ID 再发一次会重新决定，所以只要状态没有变化，它仍会被拒绝；带事件的拒绝则按记录下的结果回答。另一个上下文经命令主题发来的命令，在崩溃之后也可能被它的接收端再次读到。该聚合在主题上的下一条命令要等到接收端的检查点越过这次拒绝，所以其间主题上没有命令提交，再次读到的命令按它被拒时的状态决定。经其他途径到达该聚合的提交不受约束（端口上对未经主题路由的类型的请求、Saga 或定时器在进程内派生的命令、来自另一个节点的转发）：在这样的提交之后再次读到的命令，按它看到的状态决定，与再次发送的命令一样（[持久的命令摄入](../operate/kafka#durable-command-intake)）。无论命令从哪里来，拒绝都不会重试，也不会停放任何东西。消息会展示给调用方，要写给他们看。

| 决定函数 | 调用方得到 |
| --- | --- |
| 返回 `Decision.reject(code, message)` | 该错误码及其状态（默认 422） |
| 调用 `reject(code, message)`（`me.ahoo.wow.api.decide` 的顶层函数，或作用域的），或抛出 `RejectedException(Rejection.of(code, message))` | 与返回拒绝相同 |
| 在聚合自身代码中调用 `require`、`requireNotNull` 或直接抛出 `IllegalArgumentException` | `wow.command.invalid`（400） |
| 调用 `check`、`checkNotNull`、`error`（`IllegalStateException`），或抛出其他任何异常 | 命令以 `wow.command.failed`（500）**失败**：什么都不写，原因记入日志且不透传其消息，重试也同样失败 |

只有应用领域代码（决定函数、后置钩子、状态或命令所在包及其子包，它们的共享服务包或 `.domain`/`.api` 层根包，以及组织内的共享值对象根包）直接抛出的精确 `IllegalArgumentException` 才算拒绝：它们的子类（例如 `NumberFormatException` 或某个库自己的异常类）、任何 `IllegalStateException`（`check`、`checkNotNull`、`error`）以及取消都是失败。失败是程序或它的服务的缺陷，绝不是对调用方请求的回答。Wow 对自身 API 用法的检查抛出的正是这样的子类，所以函数碰上它时命令失败：返回的事件里有 null、空的 `Decision.events()`、错误码为空或属于框架的拒绝，或者 Wow 拒绝的定时值（空的键或命令类型、没有表达式或时区的 cron、早于提交的延迟）。

异常类与抛出源同时决定归类：在领域包根之外抛出的 `IllegalArgumentException`——包括 JDK（`URI.create`、`UUID.fromString`）、Kotlin 标准库（`Duration.parse`）、框架或第三方库——都会让命令以 `wow.command.failed`（500）失败并记录日志，绝不会把库内部的原始消息泄漏给调用方、回执、等待者或停放原因。同样，`check`、`checkNotNull` 与 `error` 在运行时均编译为 `IllegalStateException` 且一律按失败处理，避免不可达分支（`error("unreachable")`）或内部不变量破损被误当成业务拒绝。当聚合的当前状态拒绝命令时，请用声明过的 `@ErrorCode` 显式调用 `Decision.reject` 或 `reject`。不要用 `catch (e: Exception)` 包住 `reject` 或 `require`：那会吞掉拒绝，命令照常继续。

决策函数调用另一个系统时，由它决定那次调用的失败对命令意味着什么：捕获失败，再用聚合的错误码拒绝。应用的 problem 映射器（[HTTP API](../reference/http#mapped-failures)）绝不回答命令的失败：那是命令的结果。

请求在聚合的当前状态下、或对它的调用方无法满足时拒绝：结账时为空的购物车、要发货却未支付的订单、库存不足、不拥有该购物车的买家。调用方要根据原因行动，或聚合状态拒绝命令时，优先使用声明过的错误码（`Decision.reject` 或 `reject`）；消息就足够的简单参数守卫适合 `require`。

只关乎命令本身形状的规则，例如数量不为正、名称为空白、订单没有条目，不是拒绝：它是命令类上的 Jakarta 约束，网关在聚合决定之前以 `wow.command.invalid`（400）拒绝该命令（[编写聚合](./aggregates#check-its-shape)）。于是聚合只为需要它状态的规则声明错误码。

| 规则需要 | 放在哪里 | 调用方得到 |
| --- | --- | --- |
| 只有命令本身 | 命令上的 Jakarta 约束（`@field:Positive`、`@field:NotBlank`、`@field:NotEmpty`、`@field:Valid`） | `wow.command.invalid`（400）及其 `violations` |
| 聚合的状态或调用方 | 带 `@ErrorCode` 的 `Decision.reject` | 该错误码及其状态（默认 422） |

## 声明错误码 {#declare-the-codes}

错误码是一个标注了 `@ErrorCode`、类型为 `String` 的 `const val`，放在嵌套于根类中的一个 `object` 里：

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

- **名字。** 不带点的错误码是本地名。编译器和内核用上下文和聚合来限定它，所以调用方、回执、HTTP 回答和 Manifest 看到的永远是完整的错误码：`eshop-ordering.order.wrong-status`。带点的错误码按写法就是完整的，用于上下文中各聚合共用的错误码，例如 `eshop-ordering.closed`。
- **状态。** `status` 是用这个错误码拒绝时回答的 HTTP 状态，范围 400 到 599；默认 422。请求与聚合的状态冲突时用 409，请求指向聚合没有的东西时用 404，调用方无权提出这个请求时用 403。
- **说明。** `description` 说明这个错误码的含义。Manifest 会连同错误码一起发布它。
- **规则。** 初始值是一个字符串字面量。错误码是以点连接的若干段，每段是一个字母或数字后接字母、数字、`_` 和 `-`（`[A-Za-z0-9][A-Za-z0-9_-]*`），局部名是一段：`wrong-status`、`eshop-ordering.closed`、`shop.404`。其他写法，比如以点结尾或有空段的，编译器在该属性处拒绝，因为生成的契约按每一段给常量取名。错误码不能以 `wow.` 开头，这是框架的前缀；一个模块里每个错误码只声明一次。`Decision.reject` 与 `Rejection.of` 同样拒绝 `wow.` 开头的错误码；若某个模型绕过它们，仍以这样的错误码拒绝命令，命令会以 `wow.command.failed`（500）失败：消息保留，它选的错误码放在扩展 `rejectedCode` 里。

## 用错误码拒绝 {#reject-with-a-code}

命令函数用错误码的本地名和一条给人看的消息返回拒绝：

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

消息可以写任何对人有帮助的内容：金额、ID、聚合所处的状态。调用方依据错误码做判断，绝不依据消息。消息里不要放敏感值：停放聚合的原因会原样引用它，运维路由、控制台和停放 webhook 都会带出这个原因（[停放的聚合记录什么](./failures#what-a-parked-aggregate-records)）。

`Decision.reject(code, message, extensions = …)` 附加结构化数据，客户端读取它们而不必解析消息：一个从名字到 JSON 值的映射，例如阻碍命令的那些东西的 ID。命令的结果把它们放在错误里，HTTP 回答把每一项写成 problem 的一个成员。

## 带事件的拒绝 {#reject-with-events}

拒绝可以记录这次拒绝改变了什么：一次计入锁定的失败尝试，一次低于保留价、为拍卖历史而保留的出价。把事件随拒绝一起传入，返回或抛出都一样：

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

- **它们是聚合的事件。** 聚合用它的溯源函数溯源这些事件，它们与拒绝在同一个事件流中、以下一个版本提交，和任何决策的事件一样：投影、Saga 和状态都会读到。聚合没有溯源函数的事件会让命令失败，什么都不写。它们在函数的 `@OnCommand(produces)` 中声明，和决策的事件一样；返回类型已写明自己的事件时（`Unlocked`），`produces` 列出其余的事件，例如 `AttemptFailed`。Manifest 随后把它们列入命令可能提交的事件；函数未声明的拒绝事件会让命令失败（`wow.command.undeclared-event`），在节点上和测试中都一样。已经存有这种事件的日志照常重放：事件只被溯源，不会再被决策。生命周期事件永远不在其中：携带 `AggregateDeleted` 或其他生命周期事件的拒绝会让命令失败（`wow.command.undeclared-event`），什么都不写，因为只有事件决策才改变聚合的生命周期。
- **调用方仍然收到拒绝**，带着错误码和状态。结果的 `version` 是事件到达的版本。不带事件的拒绝什么都不写，它的 `version` 是决策所见的版本。
- **被拒绝的决策所安排的会被撤销。** 它的调度不会提交，它的预留会释放，`onAppendFailure` 登记的其他补偿也会执行，和不带事件的拒绝一样。
- **重试得到同一个拒绝。** 用同一个请求 ID 再发一次命令，回答的是事件流记录的那个拒绝，标记为重复，版本相同。
- **等待在拒绝处结束。** 等待快照、投影或 Saga 的调用方，在拒绝提交后即得到回答，回答是位于 `committed` 的拒绝（事件流中是 `committed` 事件），无论哪一方先到达它的等待：执行命令的节点，还是等待所指、处理了这些拒绝事件的订阅，后者回答的是同一个拒绝。Saga 从这些事件派生的命令照常执行，等待不再跟随它们。
- **创建命令不能带事件。** 它的聚合还不存在，所以带事件被拒绝的创建命令什么都不写，也没有版本；节点对每种命令类型警告一次，它的测试会失败并指出该命令。拒绝创建命令时不要带事件。

## 在转换器中拒绝 {#reject-in-a-transformer}

`CommandTransformer` 以同样的方式拒绝它接收的命令，发生在任何聚合决定之前：调用 `reject(code, message)`。例如一个没有指明支付的回调：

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

- **错误码属于聚合。** 本地名以请求发往的聚合（挂载命令所挂载的聚合）限定：`eshop-payment.payment.unknown-payment`。像聚合的其他错误码一样，在该聚合根中用 `@ErrorCode` 声明它，Manifest 就会连同状态列出它；所在上下文没有列出的错误码以 422 应答。
- **调用方收到这个拒绝。** 准入以该错误码、它的消息和扩展拒绝命令，与应答决定函数的拒绝相同；通过 HTTP 时使用该错误码的状态。
- **什么都不写入。** 没有聚合做出决定，所以拒绝携带的事件被丢弃，每种命令类型警告一次。
- **已经提交的请求再次发送时不会被拒绝。** 转换器在每次尝试时都会运行，而它读取的内容可能在第一次之后变了：它查找的名字现在属于另一个聚合，或者不属于任何聚合。只要发送方仍能触及提交所在的聚合，沿用同一请求 ID 的重试仍以那次提交应答，标记为重复，无论转换器现在拒绝它、什么也没找到，还是找到了另一个聚合或另一种命令。命令类型相同、指明的聚合相同（或都没有指明）的请求就是重试，不比较命令体。所以两个都没有指明聚合、只在命令体里写了不同目标的请求，沿用同一请求 ID 就是同一个请求：第二个以第一个的提交应答 `SUCCEEDED`、`duplicate: true`，而不是 `409 wow.command.request-id-reused`，并且什么也不改变。请给每个请求自己的请求 ID。有两种重试识别不到：转换器现在选了另一种类型的聚合；以及在请求键只在分区内唯一的 MongoDB 上，第一次尝试尚未提交时转换器选了另一个分区的聚合。这样的重试可能再提交一次，所以应让转换器按命令本身不会改变的内容查找聚合。

转换器抛出的其他任何异常都会使请求失败：一个不说明原因的 500，原因由节点记录在日志中。

## 调用方收到什么 {#what-the-caller-receives}

**在 HTTP 上**，拒绝以错误码的状态回答，响应体是 `application/problem+json`，其 `type` 是 `urn:wow:error:<code>`，`code` 成员是完整的错误码。它的 `version` 成员是拒绝所回答的聚合版本：事件到达的版本，否则是决策所见的版本；创建命令的拒绝没有。完整的形状见[线上协议](../reference/protocols)。

**在 Kotlin 中**，命令客户端抛出 `CommandRejectedException`，它的 `code` 是完整的错误码，`error` 是整个错误，`violations` 是命令违反的字段，聚合的拒绝和准入时的拒绝都一样。处理这次提交的函数，或者 Saga 派生的命令被拒绝时，抛出的也是它；[结果能区分它们](./calling-services#when-what-failed-came-after-the-command)，这时命令本身已经提交：

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#rejected -->

```kotlin
// An order of no items breaks SubmitOrder's constraints: the ordering refuses it at admission, typed.
val rejected = assertRejected {
    basket.bean<CommandClient>().of(alice).wait(SubmitOrder(emptyList()), "client-alice-2")
}
rejected.code.assert().isEqualTo("wow.command.invalid")
rejected.violations.single().path.assert().isEqualTo("items")
```

**对端**用常量而不是字符串来比较错误码。api 模块生成的契约以完整的名字列出其上下文的每个错误码，例如 `EshopOrderingContract.Order.Errors.WRONG_STATUS`，所以依赖 ordering 的 api 的对端，读到的值与 ordering 拒绝时用的值相同。

**发出这条命令的 Saga** 在它的 `@OnRejected` 处理函数中收到拒绝，并决定怎样补偿：见[编写 Saga](./sagas#handle-a-rejection)。

**测试**用 `expectRejected(code)` 期望它，本地名或完整名都可以，并用通常的检查来检查拒绝的事件和它们留下的状态：见[测试领域代码](./testing#expect)。`aggregateSpec` 运行内核而不经过准入，所以命令的约束在服务器上测试：违反约束的请求回答 400 `wow.command.invalid`，带违反项的路径和约束。

## 命令的失败记录在哪里 {#where-a-commands-failure-is-recorded}

拒绝是一种回答，绝不是失败：无论命令从哪里来，都不会重试或停放。失败由发出命令的一方记录：

| 命令来自 | 失败时 |
| --- | --- |
| Saga（派生的命令） | 在该聚合上停放 Saga 的订阅，直到被重试或跳过 |
| Kafka 命令摄入 | 在命令所在的偏移量处，把目标聚合停放在摄入之下 |
| 定时器 | 在它自己的重试之后，把聚合停放在 `wow.timers.sends` 之下 |
| HTTP 请求或同步调用（`Wow-Call`） | 作为 problem 返回调用方；指标、日志和链路追踪会记录，失败台账不记录 |

拒绝与失败分开计数，由 `wow.command.rejections` 按错误码计数，并以 INFO 级别记录日志，带聚合、命令类型、错误码和请求 ID：见[可观测性](../operate/observability)。

## 决定函数里的远程调用 {#remote-calls-in-a-decide-function}

版本冲突后，以及调用方重试一个没有提交的命令时，决定函数会再执行一次，所以其中的远程调用要么保留下来、在每次尝试中都是同一个调用，要么被撤销（[撤销对外部的操作](./aggregates#undo-an-outside-act)）。保留下来的调用是幂等的：Wow 的客户端从正在决定的命令的聚合类型和租户、它的请求 ID 和调用的顺序推导所发命令的请求 ID，只要调用保持顺序，重复的调用就是同一个请求，即使准入为重试给不带聚合 ID 的创建命令另一个 ID 也是如此。在同一次执行内（跨它的版本冲突），重新决定时请求了别的东西（另一个目标、命令类型或命令体）的调用会让命令失败；而在调用方重试时，目标只比较命令类型，并以首次调用的提交应答，所以目标或命令体可能变化的调用需要自带一个 `CommandRequest.requestId`。推导依据的是请求 ID 而不是命令 ID：调用方重试时保留请求 ID，到达时却带着新的命令 ID。在 `onAppendFailure` 中撤销的调用以 `scope.attemptKey()` 作为它的 `CommandRequest.requestId`，这样下一次尝试，或者调用方在被拒绝之后的重试，就不会拿它撤销过的调用来回答；`CommandRequest.requestId` 可以给任何调用一个自己的键。同一次决定里并发发出的命令，其序号没有稳定的顺序，所以要逐个发送，或者在重发必须去重时传入 `CommandRequest.requestId`；第三方调用需要自己的幂等键，在 `onAppendFailure` 中撤销的调用用 `attemptKey()`。返回 `Mono` 或 `Flux` 的决定函数，在它返回或等待的 `mono { … }`、`flux { … }` 里调用客户端时同样推导；标注 `@Blocking` 的决定函数在自己线程上的 `runBlocking { … }` 里调用客户端时也一样；从另一个作用域启动的协程里、或者在 `runBlocking` 切换到的调度器上调用，则什么都不推导，要显式传入请求 ID。通常更好的做法是在决定之前把远程的事实带进来：用 `CommandTransformer` 补全命令，或者让 Saga 调用后再发送结果。Wow 客户端调用抛出的 `CommandRejectedException` 会被当作本命令的拒绝：目标的错误码是领域错误码、`wow.command.invalid` 或 `wow.command.refused` 时带上它；目标的其他框架错误码回答为 `wow.command.failed`（500），目标的错误码放在扩展 `rejectedCode` 中；目标失败、超时或返回未知结果则是失败，任何客户端的 I/O 错误、超时以及第三方库抛出的 `IllegalStateException` 或 `IllegalArgumentException` 也是。

## 框架用来拒绝的错误码 {#codes-the-framework-rejects-with}

有些命令根本到不了聚合的函数：命令格式不对、调用方无权发送、聚合不存在，或者期望版本不匹配。这些都用框架自己的错误码拒绝，它们都以 `wow.` 开头。命令体违反 Bean Validation 约束时，以 `wow.command.invalid`（400）拒绝，problem 会列出每一处违规及其属性路径、约束和消息；应用的类路径上有 Bean Validation 实现时，宿主会检查这些约束。

[错误码](../reference/error-codes)列出了框架的每个错误码及其状态。
