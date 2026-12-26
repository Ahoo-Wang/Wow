---
title: 测试服务
description: 在 JVM 内通过 HTTP 测试完整服务：内存主题、Testcontainers 真实存储、模拟对端服务，以及 Manifest 契约基线校验。
outline: deep
---

# 测试服务

领域单元测试可以验证决策与处理器逻辑（[测试领域代码](./testing)），但生产故障往往隐藏在服务装配、HTTP 序列化、跨服务契约以及真实数据库查询中。`wow-test-spring-boot` 能在随机回环端口上快速拉起完整服务，并提供类型化客户端、基于契约的对端模拟器以及 Testcontainers 集成，让你在发布前一次性验证路由、Saga、定时任务、真实存储与 Manifest 兼容性。本页以 eShop 的 ordering 服务为例，演示三个层次的服务测试。

| 层次 | 运行方式 | 验证内容 |
| --- | --- | --- |
| 进程内 | 服务运行在测试 JVM 中，使用内存后端与内存主题 | 服务装配、路由、Saga、等待计划、定时器 |
| 真实存储 | 同上，但连接容器中的 PostgreSQL 与 ClickHouse | 表结构、查询引擎、数仓 Sink |
| 契约检查 | 将构建合并出的 Manifest 与提交基线对比 | 确保不破坏客户端兼容，且所有变更均有基线记录 |

## 在测试中运行服务 {#run-the-service-in-the-test}

使用 `wow-test-spring-boot` 提供的 `wowServer<App>(profiles…)` 在随机回环端口上启动服务，并通过其客户端与之交互：

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#start -->

```kotlin
private val server = wowServer<OrderingServer>(
    "dev",
    properties = mapOf(
        "wow.timers.poll-interval" to "200ms",
        "eshop.ordering.payment-grace-period" to "2s",
    ),
)
```

- 测试夹具会将公开端口和内部端口都绑定到回环地址的空闲端口。这本身不代表开发模式——测试服务器与生产部署一样，严格按照激活的 profile 运行。在开发 profile（如上例中的 `dev`）下且未定义存储 Bean 时，节点会使用内存后端，并在内存中提供快照与事件查询（除非将 `wow.query.memory.enabled` 设为 `false`）。若未激活开发 profile，它同样会拒绝生产环境不允许的配置（缺少持久后端、缺少 `CallerResolver`、[未说明由谁授权](../operate/security#say-who-authorizes)、使用内存主题等）。
- 它会缩短节点关闭时的等待超时（`wow.cluster.drain-timeout`、`wow.subscription.stop-timeout`）以加快测试类切换，并将 `wow.wait.max-timeout` 设为 15 秒（`TEST_PROPERTIES`）——因此等待较长 Saga 链的命令超过 15 秒会返回 `wow.wait.timeout`，必要时可在 `properties` 中调大。`properties` 也可覆盖测试专用配置，例如这里用 `wow.timers.poll-interval=200ms` 让定时命令迅速触发。
- 同时可以缩短业务自身的等待时间，例如此处将支付宽限期从 30 分钟缩短为 2 秒。

ordering 的 Saga 会向 inventory 发送命令，因此节点需要命令传输层。在开发 profile 下无需额外配置：除非应用显式配置了传输层，否则 `wow.transport=auto` 会将命令主题与发布流保留在 JVM 内存中。测试套件不会擅自追加 profile，因此未启用开发 profile 时不会自动开启内存主题。如果测试需要在节点启动前预先向主题写入消息（例如让 Saga 从头消费另一个上下文的发布流），或让多个服务器共享主题，可通过 `topics` 参数传入：

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/TestTopicsTest.kt#topics -->

```kotlin
@Test
fun `servers given the same topics should share them, which outlive each`() {
    val topics = InMemoryTopics(4)
    wowServer<BankServer>("dev", topics = topics).use { first ->
        first.bean<InMemoryTopics>().assert().isSameAs(topics)
        runBlocking { first.commands(Caller.ANONYMOUS).wait(OpenAccount("Bea"), "bea") }
        wowServer<BankServer>("dev", topics = topics).use { second ->
            second.bean<SourceTopics>().source.assert().isSameAs(topics)
        }
    }
    eventually("the account's stream published") { topics.messages(ACCOUNTS).size == 1 }
}
```

- 节点会用传入的 `topics` 替代自身主题（等价于 `wow.transport=memory`），且关闭服务器时不会关闭这些主题，使其生命周期长于共享它的各个服务器实例。内存主题仅限开发节点使用：如果未启用开发 profile 却传入了 `topics`，服务器会拒绝启动并提示 `wow.dev-profiles`。
- 通过 `server.bean<InMemoryTopics>()` 可以获取节点当前使用的主题实例（无论是外部传入还是自动创建的），用于检查 Saga 发出的命令与流发布的记录。

随后即可通过类型化客户端驱动服务（[以调用方身份发送与读取](#send-and-read-as-a-caller)）：等待计划能够覆盖的链路直接等待至 Saga 链尾，覆盖不到的异步触发则使用轮询。例如，库存已确认但超时未支付的订单会在定时命令触发时自动取消：

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#grace -->

```kotlin
@Test
fun `an order not paid within its grace period should cancel itself`() {
    submit("order-unpaid")
    confirm("order-unpaid", "mug", "cap")
    order("order-unpaid").status.assert().isEqualTo(OrderStatus.STOCK_CONFIRMED)
    // The order cancels itself by a scheduled command of its own, which no command of the test's waits for.
    eventually("order-unpaid cancelled") { order("order-unpaid").status == OrderStatus.CANCELLED }
    order("order-unpaid").cancelReason.assert().contains("payment grace period")
    assertRejected { orders().wait(PayOrder("p-2", BigDecimal("29.00")), "order-unpaid") }
        .code.assert().isEqualTo("eshop-ordering.order.wrong-status")
}
```

## 以调用方身份发送与读取 {#send-and-read-as-a-caller}

服务器自带的类型化客户端可以直接发送 API 模块中的命令并读取状态，测试中无需手写 URL 路径或拼接 JSON：

- **公开端口**：`commands(caller)` 返回 `CommandClient`，`queries(caller)` 返回 `Queries`，底层均为用户模式下的 `wow-client`。
- **内部端口**：`serviceCommands(serviceName, caller)` 与 `serviceQueries(serviceName, caller)` 以另一个服务的身份调用内部端口，受 `wow.callers.<service>` 权限约束。
- **开发身份请求头**：调用方身份通过 `Wow-User`、`Wow-Owner`、`Wow-Roles`、`Wow-Tenant`、`Wow-App`（`UserCredential.DEVELOPMENT`）传递；在开发 profile（如 `dev`）下，当应用未配置 `CallerResolver` 且未启用 CoSec 时，宿主会自动解析这些请求头（[调用者是谁](./http#who-the-caller-is)）。

以快速入门中的 bank 服务为例：

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/TypedClientsTest.kt#typed-clients -->

```kotlin
@Test
fun `the typed clients should send commands and read states as the caller`() {
    val alice = Caller.owner("alice")
    val commands = server.commands(alice)
    runBlocking {
        // wait answers only a result that succeeded: a rejection is thrown.
        commands.wait(OpenAccount("Alice"), "alice")
        commands.wait(Deposit(100), "alice").version.assert().isEqualTo(2)

        val account = server.queries(alice).snapshots<AccountState>().state("alice")!!
        account.state.balance.assert().isEqualTo(100L)
        account.operator!!.id.assert().isEqualTo("alice")
    }
    assertRejected { commands.wait(Withdraw(150), "alice") }
        .code.assert().isEqualTo("bank.account.insufficient-balance")
}
```

- `wait` 返回命令等待计划的最终结果（可以一直等到 Saga 链完成）。无论是聚合业务拒绝还是准入阶段拒绝（参数无效、未知命令、无权限调用方），都会抛出带错误码的 `CommandRejectedException`；其他异常则抛出 `WowProblemException`。使用 `assertRejected { … }` 可断言拒绝并返回异常对象（若命令未按预期被拒则断言失败），代码块内支持直接调用 `suspend` 函数。
- 系统命令同样按类型发送到指定聚合：例如生命周期命令（`DeleteAggregate().toCommandRequest(id) { type(…) }`）、快照重建（`RebuildSnapshot.of(ids)`），或定时作业命令（`DisableJob`，按作业名发往 `<context>.schedule`）。
- 如果服务器通过 CoSec 或自定义 `CallerResolver` 认证调用方，可传入对应的凭据编码器：`commands(caller, credential)` 与 `queries(caller, credential)`，其中 `UserCredential` 负责将调用方写入目标服务器识别的请求头。在 CoSec 网关后（`wow.cosec.mode: gateway`），可使用 `wow-cosec` 的 `CoSecIdentity` 生成网关转发头：`UserCredential { caller -> CoSecIdentity(caller.subject!!, listOf("buyer"), tenant = caller.tenantId).headers() }`，它会携带调用方的主体、租户，以及应用与空间信息（`app = caller.app.orEmpty()`、`space = caller.scope.spaceId.orEmpty()`）。该能力随模块处于实验阶段（需标注 `@OptIn(ExperimentalWowApi::class)`）。
- 对于等待计划无法覆盖的异步结果（如定时命令触发、外部服务收到调用），可用 `eventually("描述") { 条件 }` 轮询，默认每 100 毫秒检查一次，超时 20 秒。条件块中抛出的异常（包括断言失败）会被视为尚未满足；超时失败时会输出未达成的描述、附加的 `detail`（例如服务日志）以及最后一次失败原因。
- `server.http` 适合直接验证 HTTP 协议细节：路由结构、请求头和 Problem 响应字段。请求同样支持指定调用方（`server.http.post(path, json, caller = alice)`，自动附带开发身份头）。`Answer.problem` 将 `application/problem+json` 响应反序列化为类型化的 `Problem`（包含状态码、错误码、违规字段、被拒命令结果、聚合版本与重试建议）；`Answer.result` 则读取命令结果（无论成功还是来自 Problem）。

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/TypedClientsTest.kt#problem -->

```kotlin
@Test
fun `a problem the server answered should be typed`() {
    server.http.post("/bank/account/carol/open-account", """{"owner":"Carol"}""").status.assert().isEqualTo(200)
    val invalid = server.http.post("/bank/account/carol/deposit", """{"amount":0}""").problem!!
    invalid.status.assert().isEqualTo(400)
    invalid.code.assert().isEqualTo("wow.command.invalid")
    val violation = invalid.violations.single()
    violation.path.assert().isEqualTo("amount")
    violation.code.assert().isEqualTo("positive")

    val rejected = server.http.post("/bank/account/carol/withdraw", """{"amount":1}""").problem!!
    rejected.status.assert().isEqualTo(409)
    rejected.code.assert().isEqualTo("bank.account.insufficient-balance")
    rejected.result!!.status.assert().isEqualTo(CommandResult.Status.REJECTED)
    rejected.version.assert().isEqualTo(1)
    rejected.retry.assert().isEqualTo(RetryAdvice.NONE)
}
```

## 模拟所调用的对端服务 {#fake-the-services-it-calls}

当 Saga 同步调用另一个服务（向其内部端口发命令）时，测试无需真正启动该对端服务：使用 `fakePeer(context)` 即可根据测试类路径上对端 API 模块的契约启动模拟对端，再通过 `wowServer(…, peers = listOf(peer))` 将服务器指向它（自动配置 `wow.peers.<context>.url`）。模拟对端会记录每次收到的调用，包括解码后的命令对象、发起调用的服务名，以及所代表的根命令及其租户、作用域与操作者。以下是 basket 结账调用 ordering 的示例：

<!-- sample: fragment -->

```kotlin
fakePeer("eshop-ordering").use { ordering ->
    wowServer<BasketServer>("dev", peers = listOf(ordering)).use { basket ->
        val alice = Caller.owner("alice")
        runBlocking { basket.commands(alice).wait(CheckoutBasket, "alice") }
        val call = ordering.called<SubmitOrder>()
        call.service.assert().isEqualTo("eshop-basket-service")
        call.operator!!.id.assert().isEqualTo("alice")
        call.scope.assert().isEqualTo(Scope(ownerId = "alice"))
        (call.command as SubmitOrder).items.single().productId.assert().isEqualTo("mug")
    }
}
```

- `called<C>()` 取出类型为 `C` 且尚未消费的首条调用（默认最多等待 20 秒）；`calls` 返回全部记录。
- 模拟对端通过 `answer { call -> … }` 定义响应行为：
  - 默认的 `PeerAnswer.succeeded(id, version, results)` 将命令视为版本 1 提交成功（未指定聚合 ID 的创建命令会分配新 ID），并携带决策返回值；
  - `PeerAnswer.rejected(code, message, status, violations, extensions)` 按对端契约错误表对应的状态码返回拒绝（未声明的领域拒绝默认 422）；
  - `PeerAnswer.failed(code, message)` 按错误目录中的状态码与重试建议模拟对端节点故障；
  - `PeerAnswer.timedOut()` 返回 504 `wow.wait.timeout`，调用方可使用同一请求 ID 重试。
- 与真实内部端口一致，缺少服务名（`Wow-Service`）或根命令（`Wow-Call`）头的请求会被 403 `wow.auth.forbidden` 拒绝。
- 调用方无权发送的命令也会返回 403 `wow.call.command-forbidden` 且不记入调用记录。可通过 `fakePeer(context, callers = mapOf("eshop-basket-service" to listOf("wow.lifecycle.DeleteAggregate")))` 模拟对端的 `wow.callers.<service>.commands` 配置；默认允许所有领域命令，并拒绝所有系统命令（`wow.*`，含生命周期命令），因此调用对端系统命令的 Saga 必须显式声明对端许可。
- 非法 JSON、重复字段或无法反序列化为目标命令类的请求体会返回 400 `wow.command.malformed`。注意模拟对端不执行命令字段约束校验，因此真实对端会以 `wow.command.invalid` 拒绝的请求体在这里会被放行。

## 模拟对端的各类响应 {#answer-as-the-peer-would}

调用其他服务的代码需要处理三种结果：成功（带 `CommandResult.results` 返回值）、业务拒绝（`CommandRejectedException`，含错误码与违规字段 `violations`），以及服务失败（`WowProblemException`，标明是否可重试）。无论是单元测试还是服务测试，都可以按语义构造这三种结果，无需依赖 Wow 内部 API。

在单元测试中，待测代码接收 `CommandClient`，测试侧通过 `wow-test` 提供的 `answeringCommandClient` 注入响应（[测试领域代码](./testing#service-routes)）：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/PeerAnswersTest.kt#code -->

```kotlin
/** Reserves [sku] at the inventory and says how it went: the code under test, which calls a peer. */
suspend fun reserve(inventory: CommandClient, sku: String): String = try {
    val result = inventory.wait(Reserve(sku).toCommandRequest(to = STOCK.ref("acme", sku)))
    "reserved as ${result.results["reservationId"]}"
} catch (rejected: CommandRejectedException) {
    "refused: ${rejected.code} at ${rejected.violations.map { it.path }}"
} catch (problem: WowProblemException) {
    if (problem.retryable) "try again later" else throw problem
}
```

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/PeerAnswersTest.kt#answers -->

```kotlin
val inventory = answeringCommandClient { call ->
    when ((call.request.command as Reserve).sku) {
        "mug" -> call.committed(results = mapOf("reservationId" to "R-1"))
        "x" -> call.rejected(
            "inventory.stock.unknown-sku",
            violations = listOf(Violation.of("sku", "unknown", "No product has this SKU.")),
        )
        else -> call.failed(FrameworkCodes.STORAGE_UNAVAILABLE)
    }
}
runBlocking { reserve(inventory, "mug") }.assert().isEqualTo("reserved as R-1")
runBlocking { reserve(inventory, "x") }.assert().isEqualTo("refused: inventory.stock.unknown-sku at [sku]")
runBlocking { reserve(inventory, "cup") }.assert().isEqualTo("try again later")
```

- `call.committed(version, ref, results)` 返回成功结果及其决策返回值。
- `call.rejected(code, message, ref, violations, extensions)` 会让 `send` 与 `wait` 像真实客户端一样抛出 `CommandRejectedException`。
- `call.failed(code, message)` 会让 `send` 与 `wait` 抛出代表调用失败的 `WowProblemException`（使用同一请求 ID 重试可能恢复）。如需自定义状态码或重试策略，可直接在 lambda 中抛出自定义的 `WowProblemException`。
- `stream` 会将每种结果（包括拒绝和失败）原样发到流中，与真实客户端的行为完全一致。
- `call.requestId` 为调用携带的请求 ID。决策函数发出的未指定请求 ID 的调用，会自动获得与真实节点一致的确定性推导 ID：每次重试保持相同，若后续重试改变了调用内容则令命令失败（[撤销对外部的操作](./aggregates#undo-an-outside-act)）；其他位置发出的调用则保留其原有请求 ID（或为空）。两种异常也会记录该请求 ID（`requestId`），未提供时为 `null`，而经 HTTP 的客户端会记录其自行生成的 ID：如需测试带 ID 重试，请为请求指定一个 ID。

在完整服务测试中，`fakePeer` 会通过 HTTP 返回同样的三种响应，由服务端的客户端自动解析还原：

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/FakePeerTest.kt#answers -->

```kotlin
shipping.answer { PeerAnswer.succeeded(results = mapOf("trackingNo" to "TN-1")) }
runBlocking { commands(alice).wait(ShipParcel("1 Main St"), "parcel-1") }
    .results["trackingNo"].assert().isEqualTo("TN-1")

shipping.answer {
    PeerAnswer.rejected(
        "shipping.parcel.no-address",
        violations = listOf(Violation.of("address", "unknown", "No such street.")),
    )
}
assertRejected { commands(alice).wait(ShipParcel("9 Nowhere"), "parcel-2") }
    .violations.single().path.assert().isEqualTo("address")

shipping.answer { PeerAnswer.failed(FrameworkCodes.STORAGE_UNAVAILABLE) }
val failed = assertThrows<WowProblemException> {
    runBlocking { commands(alice).wait(ShipParcel("1 Main St"), "parcel-3") }
}
failed.retryable.assert().isTrue()
```

## 在真实存储上运行 {#run-it-on-real-stores}

内存后端仅用内存引擎处理快照和事件查询，也不会写入数仓。要验证真实存储的表结构、存储自身的查询引擎以及数仓 Sink，需要通过 Testcontainers 拉起真实数据库来运行服务。`me.ahoo.wow.service` 插件会自动注册独立的 `integrationTest` 测试套件（不包含在 `check` 中，使常规单元测试保持轻快且不依赖 Docker）：源码位于 `src/integrationTest/kotlin`，通过 `./gradlew integrationTest` 执行。该套件运行在 JUnit Jupiter 上，自动继承模块源码及 `testImplementation` 依赖；Testcontainers 等额外依赖需在构建脚本中自行声明：

```kotlin
testing {
    suites {
        named<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
                implementation("org.testcontainers:testcontainers-postgresql")
            }
        }
    }
}
```

构建脚本在插件应用之后执行，因此应使用 `named` 配置插件注册好的套件，而不要重复注册（同名套件会导致构建失败）。如果构建脚本在应用 Wow 插件之前就已声明了名为 `integrationTest` 的测试套件或源码集（例如来自约定插件或根构建），插件会原样保留而不重复注册。

在测试中启动容器并将服务指向它们：

<!-- sample: examples/eshop/ordering/ordering-server/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingAnalyticsTest.kt#containers -->

```kotlin
private val postgres = PostgreSQLContainer("postgres:17-alpine").also { it.start() }
private val clickhouse = ClickHouseContainer(DockerImageName.parse(CLICKHOUSE_IMAGE)).also { it.start() }
private val server = wowServer<OrderingServer>(
    "postgres",
    "clickhouse",
    "dev",
    properties = mapOf(
        "spring.datasource.url" to postgres.jdbcUrl,
        "spring.datasource.username" to postgres.username,
        "spring.datasource.password" to postgres.password,
        "wow.clickhouse.endpoint" to clickhouse.httpUrl,
        "wow.clickhouse.username" to clickhouse.username,
        "wow.clickhouse.password" to clickhouse.password,
        "wow.log.partitions" to 4,
    ),
)
```

- `postgres` profile 定义了 `DataSource`，宿主因此自动选用 PostgreSQL；`clickhouse` profile 则启用数仓 Sink。
- 存储启动时会自动初始化表结构（`wow.ddl: auto`），全新容器开箱即用。
- `wow.log.partitions=4` 缩减日志分区数，测试场景无需默认的 64 个分区。

## 检查契约 {#check-the-contract}

Gradle 插件 `me.ahoo.wow.service` 会合并服务各模块的 Manifest，并在 `checkWowManifest` 任务（随 `check` 运行）中将其与提交的基线文件 `manifest/baseline.json` 对比。如果在同一兼容线（服务的主版本）内引入了破坏客户端的变更，构建会失败并列出每处破坏性变更及其路径；存在未录入基线的变更或缺少基线文件同样会失败（未设置 `CI` 环境变量时，`checkWowManifest` 会自动写出缺失的基线文件但仍使构建失败，以便你审阅并提交后重跑；设置了 `CI` 时则直接失败而不写文件）。导致服务无法读取自身历史数据的变更（如直接删除未停用的事件）在任何兼容线和版本下都会被拒绝。确认是有意变更后，运行 `updateWowManifestBaseline` 更新基线（基线记录兼容线而非具体小版本）；该任务同样拒绝记录兼容线内的破坏性变更以及不可读历史变更（除非传入 `-Pwow.manifest.discardHistory` 明确放弃历史数据；而改变[已存储事件的反序列化结构](./event-evolution#a-field-given-up-or-renamed)则一律拒绝）。请将更新后的基线随代码一同提交，方便评审清晰看到面向客户端的契约变化。破坏性变更的判定规则见[一份契约](../concepts/contract#compatibility)。

## 跨服务测试 {#test-across-services}

相互调用的多个服务同样可以在同一进程中联调：在测试 JVM 内分别启动各服务，将一方的 `peers` 指向另一方的内部端口即可驱动完整链路。eShop 的 `:eshop-e2e` 模块即采用该方式两两联调；其全链路套件则将五个服务分别运行在独立 JVM 中，连接容器化的 PostgreSQL、Kafka 与 ClickHouse。
