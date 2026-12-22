# V10 领域编程模型

日期：2026-10-11（2026-12-06 对齐 `main`）。基线：9.8.0（`v9` 上的 `b5813af56f`）。状态：已实现（实现以代码为准，偏离记在决策的「实现」说明里）。上位文档：[00 目标架构](00-architecture.md)（A3、A4、A6）。相关决定：D7、D8、D9、D22、D36、D37、D38、D39、D49、D136、D138、D140、D149、D372、D390。

## 1. 五类函数

| 函数 | 签名 | I/O | 失败语义 |
|---|---|---|---|
| Decide | `DecideScope.(S, C) -> Decision`，可以是同步、`suspend` 或 Reactor（§4） | 允许：依赖在构造期绑定，副作用的补偿经 `DecideScope` 登记（D49） | 命令被拒绝；不写入 |
| Evolve | `S.(E) -> Unit`（可变）或 `(S, E) -> S`（不可变） | **禁止**：非 `suspend`，上下文里没有依赖 | 模型缺陷：快速失败 |
| React | `(StateEvent[, SubscriptionContext]) -> Unit`，三种调用形态同 Decide | 允许，自行幂等 | 进入失败台账，停放该聚合 |
| Saga | `(StateEvent[, SagaContext]) -> List<Command>`，三种调用形态同 Decide | 允许 | 派生命令请求 ID 确定。同上下文的命令要等到 `COMMITTED`，跨上下文的命令等到持久 `ACCEPTED`（D33），Saga 才算完成；派生命令被拒绝视为处理失败，进入失败台账，除非 Saga 声明该拒绝是预期结果；跨上下文命令的拒绝以回执交给 Saga 的 `@OnRejected` 处理函数（D136） |
| Project | `(StateEvent[, SubscriptionContext]) -> Unit`，三种调用形态同 Decide | 允许，写入按版本守卫 | 同 React |

处理函数的首参有三种，按声明严格分派（D264）：`StateEvent<S>`（每条事件流调用一次）、`StateTypedEvent<S, E>`（标准写法，流中每个事件 E 调用一次，`state` 是整次提交之后的状态）、裸 `E`（前者的简写）；编译器据此推导状态类型、聚合与事件过滤，并写进 Manifest。

- React、Saga、Project 的上下文提供确定性的 `executionId = (订阅, AggregateRef, 版本)`，用户拿它给外部调用做幂等键（KaeX mvp 的 `executionId` 做法）。
- 订阅其他上下文发布的流、而上游关闭了状态时，处理函数声明可空的状态：`StateEvent<OrderView?>`；上游不带状态而 `S` 不可空，启动即失败（D140）。
- `Decision` 有三种：`Events(list)`、`NoOp` 与 `Rejected(Rejection)`。拒绝是一个值；一个返回类型表达全部结局（实现时由「`Decision` 加单独的 `Rejection` 返回」收敛而来）。写法上也可以抛出：`scope.reject(code, message)`（`RejectedException`），以及决定函数里的 `require`（→ `wow.command.invalid`，400）与 `check`/`error()`（→ `wow.command.refused`，409），内核都把它们收敛为同一个 `Rejected`；其他异常是技术故障（D311）；只认这两个类本身、不认子类，远程调用的故障是技术故障，决定函数里调用 Wow 客户端时对方的拒绝即本命令的拒绝，远程调用须幂等（D314）。
- `@OnError` 删除：错误路径就是返回 `Rejection` 的分支；失败后的补偿动作写成 Saga。
- 9.x 的证据：处理器运行时发现、参数无法解析时注入 `null`（B11、B15）；`@OnError` 在重试循环内执行（B4）。

## 2. 状态：可变与不可变都支持

不可变状态的好处是真实的，但它的代价落在每一行用户代码上：嵌套集合的更新要层层 `copy`，像前端 React 的 reducer 一样冗长。按[宪法](constitution.md)的「用户省事，先于 Wow 省事」，这个代价不应由用户承担。逐一看不可变状态带来的好处，内核都能代为保证：

| 好处 | 不可变状态的做法 | 可变状态下内核的做法 |
|---|---|---|
| 失败不污染状态 | 旧值天然不变 | 演化或追加失败时丢弃该实例，从缓存外重新加载（9.3 已实施并验证，Q14）。失败是少数路径，成本只落在失败时 |
| 并发安全 | 值可以共享 | 每个聚合一条车道，同一时刻只有一个协程访问该实例 |
| 每个版本有稳定的视图 | 每个版本是不同的值 | 提交时把状态序列化一次（快照与 Sink 本来就需要），作为该版本的不可变视图；订阅与快照只拿这个视图，不拿活的实例 |

所以 V10 两种写法都支持，**可变是默认的惯用写法**：`evolve` 以状态为接收者、直接修改字段；喜欢不可变的用户把 `evolve` 写成返回新状态的函数，KSP 按签名识别。测试 DSL 对两者一样：given 事件，when 命令，then 事件与状态。

**可变状态的代价**（对抗验证 F4）：没有任何东西阻止 decide 或 after 钩子直接修改状态，这样的修改不经过事件，内存状态会悄悄偏离日志，重启后又「自愈」，极难排查（9.x 同样存在）。V10 的防线：测试 DSL 在每次 decide 前后比较状态的序列化结果，发现修改就让测试失败（`Kernel` 的 `verifyDecidePurity`，测试 DSL 默认开启；宿主不提供配置项）。编译器对 decide 直接给状态赋值报警告的设想未实现，登记为 10.x 候选。

## 3. 两种写法，一个模型

```kotlin
// Decider DSL：Kotlin 一等写法
val cart = aggregate<CartState>("example", "cart") {
    initial { CartState(it) }
    decide<AddCartItem> { state, cmd ->
        if (state.items.size >= MAX) Decision.reject("example.cart.full", "购物车已满")
        else Decision.events(CartItemAdded(cmd.productId, cmd.quantity))
    }
    evolve<CartItemAdded> { e -> items[e.productId] = e.quantity }   // 可变：this 是 CartState
}

// 注解：由 KSP 编译成同一个模型
@AggregateRoot
class Cart(private val state: CartState) {
    @OnCommand
    fun onCommand(cmd: AddCartItem): CartItemAdded = /* ... */
}

class CartState(val id: String) {
    val items = mutableMapOf<String, Int>()

    @OnSourcing
    fun onSourcing(e: CartItemAdded) { items[e.productId] = e.quantity }
}
```

两者都编译成同一个 `AggregateModel`：命令表、演化表、身份规则、创建语义、守卫。注解写法由 KSP 在编译期生成绑定代码，运行时不扫描、不反射（D37）。Java 用户照样写注解：KSP 能分析 Java 源文件，构建里加上 Kotlin Gradle 插件与 KSP 即可；不想引入 Kotlin 插件的 Java 项目，用 Builder 写 Decider（D8）。V10 的注解是重新设计的，不沿用 9.x 的注解；9.x 代码由迁移 Skill 改写（[07](07-migration.md)）。

**注解写法怎样绑定**（H4 的结论，D49）：

- 命令处理函数的第一个参数是命令体 `X`，或者被准入的命令 `Command<X>`；后者带着准入得到的请求事实：所有者、空间，框架填写的标准事实（`app_id`、`remote_ip`、`user_agent`，任何请求头都不能设置它们；`app_id` 只在 CoSec 以该应用的角色授权了本次请求时记录，D232、D236），以及宿主列入请求头白名单的事实；调用方应用另作 `Caller` 的标准属性 `app` 供授权策略判断。（D55 之后没有命令指纹，同一请求 ID 只比较命令类型名。）
- 其后的参数是领域服务，成为生成的工厂函数 `xxxModel(context, 服务…)` 的参数，由宿主在构建模型时绑定一次；`DecideScope` 类型的参数传入本次决定的作用域。依赖因此在构造期绑定，运行时不按类型解析。
- 返回给调用方的附加结果（9.x 的 `CommandResultAccessor`）经 `DecideScope.putResult` 写入，随提交结果返回，不持久化，所以重复请求得到的回答不含它。
- 创建语义三态：`@CreateAggregate` 必须新建，`@AllowCreate` 新建或已有皆可，其余只作用于已有聚合。
- 非 private 的函数都会被找到（Java 的包级可见函数也算），生成代码与聚合根同包。
- 9.x 框架类型（`CommandMessage`、`ServerCommandExchange`、`CommandResultAccessor` 等）不能出现在 V10 的签名里，编译期报错，由迁移 Skill 改写成上面的形式。

**V10 注解集**（D67）。H4 为了度量覆盖率，直接绑定了 9.x 的注解；V10 的注解集从 38 个收敛为下表，KSP 只认它们，9.x 注解由迁移 Skill 映射：

| 注解 | 用途 | 取代 9.x 的 |
|---|---|---|
| `@BoundedContext` | 声明限界上下文 | 同名 |
| `@AggregateRoot` | 聚合根；状态类可分离，其构造函数可为 `()`、`(id)` 或 `(id, tenantId)`（D203） | 同名 |
| `@OnCommand`、`@OnSourcing` | 非约定命名的命令函数、溯源函数（约定名 `onCommand`、`onSourcing` 不需要注解） | 同名 |
| `@CreateAggregate`、`@AllowCreate` | 创建语义三态（`Creation`） | 同名 |
| `@Unaddressed` | 请求可不指明聚合、由转换器找到目标的命令；Manifest 同时列出不带 ID 的路由（D182、D210） | — |
| `@AfterCommand` | after 钩子（D39） | 同名 |
| `@Name`、`@Revision`、`@Alias` | 命令与事件的名字、事件的 revision 与旧名（D22、D55） | `@Name`、`Revision` |
| `@Projection`、`@Reactor`、`@Saga` | 订阅处理器的种类 | `@ProjectionProcessor`、`@EventProcessor`、`@StatelessSaga` |
| `@OnEvent` | 订阅处理函数，唯一一个；种类由所在类的注解决定，每个函数编成一个订阅（[04](04-subscriptions.md) §1）；`aggregates = ["ctx.agg"]` 可指向其他上下文（D138） | `@OnEvent`、`@OnStateEvent`、`@OnMessage` |
| `@Sends` | Saga 处理器声明派生、定时或同步调用的命令：`@Sends(derives = [...], schedules = [...], calls = [...])`，四种 Saga 处理器均可标注，Saga 之外编译期拒绝，运行时强制（D372 S12） | — |
| `@OnRejected` | Saga 处理所发命令被拒绝的回执，参数 `CommandReceipt.Rejected<C>`（或同时标 `@OnRejected` 与 `@OnCommitted` 接收密封类型 `CommandReceipt<C>`）与 `SagaContext`（D136、D372 S11/S16：四种 Saga 处理器共用一个 `SagaContext`） | — |
| `@OnCommitted` | Saga 处理所发命令提交成功的回执，参数 `CommandReceipt.Committed<C>`（或 `CommandReceipt<C>`）与 `SagaContext`（D192、D372 S16） | — |
| `@Upgrade` | 事件的升级函数：`@Upgrade(event = X::class, from = n)`，把 revision n 的 JSON 升到 n + 1；KSP 校验链从 1 到当前 revision 不断档、不重复（§8，D82） | 9.x 的 `EventUpgrader` |
| `@AggregateRoot(retiredEvents)` | 已删去类的事件名（日志里存的名字；不带点为聚合内的名字，带点为完整名 `context.aggregate.Name`），读取时跳过：溯源不因它改变状态，订阅越过、不停放（D219） | 9.x 的 `DroppedEvent` |
| `@Access` | 状态上声明的访问属性（字段或无参函数），进入 Manifest，由服务的 `AccessPolicy` 在读写两侧统一求值并下推（D390，[数据权限](2026-11-02-data-permission-design.md)） | 9.x 的 `StateAggregateTagsExtractor` 与 ABAC 标签 |
| `@AggregateId` | 创建命令体上显式声明聚合 ID 的字段（D437、D483）；普通命令仍不放身份字段 | 9.x 的 `@AggregateId`（仅创建命令） |
| `@OccurredAt` | 导入类创建命令上显式声明的业务创建时间字段（D422） | — |
| `@InternalCommand` | 声明不开放公开 HTTP 路由、不进 OpenAPI/TS 客户端的内部命令，仅允许进程内、Saga、定时器与内部端口调用（D388） | 9.x 的 `@CommandRoute(enabled = false)` |
| `@ServiceRoute` | 声明上下文级自定义服务路由（非聚合命令/查询路径） | — |
| `@DependencyName` | 领域服务依赖参数的限定名 | — |
| `@Blocking` | 阻塞调用，派发到虚拟线程（§4） | 同名 |
| `@Description`、`@Summary` | 写进 Manifest 的说明 | 同名 |
| `@WowSpi` | 标注可替换的端口（位于 `wow-annotations`，D282） | 同名 |
| `@MountedCommand` | 挂载到别的聚合上执行的命令（D182） | — |
| `@OnSchedule` | 定时触发的处理函数，作用域含 `JobScope.SHARDED`（D198、D372 S17） | 9.x 的定时任务 |
| `@Retry` | 订阅处理函数的重试、超时与 `systemic` 系统性故障分类预算，写进 Manifest，可被 `wow.subscriptions.[…]` 覆盖（P.3、D372 S15/S18） | `@Retry` |
| `@ErrorCode` | 声明领域拒绝的错误码，写进 Manifest（HTTP 状态映射） | 同名 |
| `@ExperimentalWowApi`、`@InternalWowApi` | API 稳定性标记（位于 `wow-annotations`，D216、D282） | — |

V10 注解在 V10 的 `wow-api` 模块里按上表原样定义（D85 修订 D79）：包名与 9.x 相同（`me.ahoo.wow.api.annotation`），所以同名注解的全名不变、迁移只需换依赖，但不再带 9.x 独有的属性（如 `AggregateRoot.commands`、`OnEvent.value`）；没有模块同时依赖新旧两边，类路径上不会冲突；V10 模型上出现下列已删除的注解，编译报错并指向迁移 Skill。

实现细节（Ahoo-Wang/Wow#4250）：`@Alias` 的值不带点表示同一聚合内的旧名，带点表示完整类型名；`@Projection`、`@Reactor`、`@Saga` 没有属性，处理器名取 `@Name` 或类名，处理函数以 `@OnEvent` 等注解标注，不按函数名查找；`ExecutionId` 的文本 `订阅:ref@version` 是幂等键；`SagaContext.command` 按 `executionId`、目标（类型、租户与 ID，未指定 ID 的创建记作 `unassigned`）、命令类型，以及该执行内同一目标同一类型的出现序号，生成确定的命令 ID 与请求 ID（回执处理函数的补偿另含回执所属的命令 ID），并带上因果（D346）；生成的工厂函数最后一个参数 `configure` 是通用扩展口。订阅处理器的绑定（D149）：KSP 生成与运行时无关的 `ProcessorBinding`（类型在 `wow-kernel`，领域模块仍只依赖它），经 `ModelProvider.processors(dependencies)` 暴露，由 `wow-runtime` 适配成订阅。

删除且没有对应物：`@OnError`（改用 Saga 补偿）、`@VoidCommand`、`@PreparableKey`（改用 `DecideScope.reserve`）、`@Order`、`@EntityObject`、`@ValueObject`、`@Generated`、`@OwnerPolicy`、`@Spaced`、`@AggregateRoute`、`@CommandRoute`（路由由 Manifest 物化，[05](05-read-and-contract.md) §3）。

**命令体里不放调用身份**（D68，由 D422、D437 补充）：命令字段上的 `@TenantId`、`@OwnerId`、`@AggregateVersion` 删除。租户、所有者、空间来自认证主体（[05](05-read-and-contract.md) §3），聚合身份在 `Command.ref`（来自路径或命令消息本身），命令体只放业务数据；仅创建命令可用 `@AggregateId` 声明由命令体提供的创建 ID（D437），导入类创建命令可用 `@OccurredAt` 声明业务创建时间（D422）。不带 ID 的创建命令由服务端生成。迁移 Skill 从 9.x 命令里删去旧的身份字段，并把读取它们的代码改为读 `Command<X>.ref`。

## 4. 调用形态与快速路径

很多处理函数是纯计算：一条命令只凭当前状态就能算出事件，一个投影只是把字段搬进内存结构。它们不该为协程付费。

**三种调用形态，编译期选定。** KSP 按签名为每个处理函数生成一种调用，运行时没有任何判断：

| 形态 | 识别方式 | 生成的调用 |
|---|---|---|
| 同步 | 普通函数 | 直接调用：没有续体分配，没有调度器切换，在车道的工作线程上内联执行 |
| `suspend` | `suspend` 修饰 | 在当前协程里调用，只在函数真正挂起时让出线程 |
| Reactor | 返回 `Mono`、`Flux`、`Publisher` | 经 `wow-reactor` 转换（§5） |

**同步不等于不阻塞。** 同步函数默认被视为非阻塞的纯计算，内联在共享工作线程上执行。做阻塞 I/O 的同步函数（例如用 JDBC 写投影）必须标 `@Blocking`（沿用 9.x 的注解与语义），生成的调用把它派发到阻塞调度器；JVM 基线升到 21 后（D29），阻塞调度器用虚拟线程。未标注却阻塞的函数会卡住同一工作线程上的其他聚合，由观测接缝统计处理耗时并告警。

**内核本身也只在真正的 I/O 处挂起。** 状态缓存命中、处理函数为同步时，一条命令从车道取出到追加之前全是直线调用，唯一的挂起点是追加；内核实现不得在这条路径上插入 `withContext` 或调度器切换。冲突重试时会重新调用 decide，所以纯计算的同步 decide 让重试也几乎没有成本。

H3 的基准分别测同步与 `suspend` 处理函数，作为这条快速路径的验收。

## 5. Reactor 写法：只做适配

协程是内核与 SPI 的唯一模型（D9）。用户的编程模型仍然可以用 Reactor，由独立模块 `wow-reactor` 适配，内核不感知：

- **处理函数**：Decide、React、Saga、Project 可以返回 `Mono`、`Flux` 或 `Publisher`。KSP 在编译期识别返回类型，生成经 `wow-reactor` 转换的调用；类路径上没有 `wow-reactor` 时编译报错。
- **调用方**：`wow-reactor` 目前只提供处理函数的 Reactor 适配（`awaitResult`），没有 `ReactiveCommandGateway`、`ReactiveQueryGateway`；调用网关用协程。Java 用户可以用它，或用 `CompletableFuture` 形式。
- **边界**：只适配用户编程模型。SPI（日志、快照、租约）只有协程形式；存储实现者需要桥接 Reactor 驱动时，自己在实现里用 kotlinx-coroutines-reactor。
- **上下文**：`ReactorContext` 在适配时传递，返回 `Mono` 的处理函数仍能读到它。

## 6. 内核提供的部分

- **after 钩子**（D39）：Decide 的一部分，用于在命令函数之后追加事件（例如对一组命令统一补一个事件）。按 include/exclude 匹配命令类型，按声明顺序执行；看到的状态与命令函数相同（尚未演化）；它的事件拼在命令函数的事件之后，组成**同一条**事件流，随后一起演化、一次追加。调用形态与 Decide 相同（§4），可以做 I/O；任何一个失败，整条命令失败，不写入。语义与 9.x 的 `@AfterCommand` 一致；由 `Kernel` 在命令函数之后依次执行（DSL 的 `after`、`afterSuspending`、`afterBlocking`）。
- **生命周期事件**：删除（`DeleteAggregate`）、恢复（`RestoreAggregate`）、转移所有者（`TransferOwner`）、转移空间（`TransferSpace`），是每个聚合都有的系统命令与系统事件，由内核提供 decide 与 evolve，作用于快照元数据（[03](03-log-and-snapshot.md)）；用户可以覆盖（原 `ApplyTags` 已随 D390 删除，访问属性由领域命令改变）。
- **定时事件**（D198）：`wow.ScheduleSet`、`wow.ScheduleCancelled` 同为每个聚合都有的系统事件，由 `DecideScope.schedule` / `cancelSchedule` 或 Saga 发来的系统命令 `wow.schedule.Set` / `Cancel` 产生；规则 `at`、`after`、`cron`，周期由触发器推进；上下文级作业用 `@OnSchedule`，所属聚合为内置的 `<ctx>.schedule`（可按租户）。
- **身份**：`AggregateRef(上下文, 聚合, 租户, ID)`，由准入决定一次（[02](02-write-path.md)）。
- **授权**：在准入里，与查询准入共用策略接口；内核不做授权。

## 7. 跨聚合的唯一性：预留键

「用户名在租户内唯一」这类约束跨越聚合实例，单个聚合的版本唯一键管不到。9.x 用 `PrepareKey` 解决：在 Mongo 或 Redis 上持久地预留一个键，支持预留、重新预留、回滚与过期（`infra/prepare`）。V10 保留这个能力（D38）：

- 作为 `@WowSpi` 端口，由日志后端（PostgreSQL、MongoDB）实现，与日志同库，不引入新的存储依赖。
- 在 Decide 里经 `DecideScope` 使用（Decide 允许 I/O）：先预留，再产出事件；命令被拒绝或追加失败时，回滚本次命令做的预留。
- 用法：`suspend` 的 decide 调用 `DecideScope.reserve(命名空间, 键)`，返回 false 即键已被其他聚合占用；预留归聚合所有（`AggregateRef`），所以 Saga 改名时知道该释放谁的键。
- 回滚建立在一个通用机制上：`DecideScope.onAppendFailure { … }` 登记「追加没有成功时」要执行的补偿，Decide 里做的任何外部副作用都可以用它（KaeX mvp 的 `CommandUnitOfWork`）；预留键是它的第一个使用者。
- KaeX mvp 曾为稳住核心把 `PrepareKey` 整体移除，那是范围取舍，不是否定这个能力；9.x 用户在用，所以 V10 保留（D38）。
- 释放与转移（例如改名）由领域事件驱动的 Saga 完成，失败进入失败台账。
- **崩溃不泄漏预留**（R8）：`onAppendFailure` 只在进程活着时执行；在预留之后、追加之前崩溃，补偿永远不会跑，键会被永久占住。所以 Decide 里做的预留先是「待确认」状态并带短过期时间（9.x 的 `PrepareKey` 本来就有过期），追加成功后由 `afterAppend` 确认为永久；崩溃留下的只是一个会自动过期的待确认预留。
- **提交过的预留不会过期丢键**（D50）：追加成功、确认之前崩溃（或确认失败），待确认预留会过期，键被别人拿走，而占用它的事实已经提交。所以本次尝试的预留随事件流写入日志条目的传输元数据，内置订阅 `wow.reservation`（D372 S9）按条目确认（幂等）；`afterAppend` 只是快路径。确认与释放都带事实的流版本（D281）：释放只放掉没有被后来事实再次确认的键，所以订阅重放旧的改名不会放掉聚合此刻依赖的键；另一个所有者遇到过期的待确认预留时，不直接接手：先按持有（hold 带请求 id）在日志里查这次尝试，带着这个键提交了就为它确认、拒绝请求者，没有提交才按原样接手（#8436）。查不到提交时，接手前先在持有者的请求键下写作废记录（D558，#8491）：查的时候还在途、之后才落盘的追加撞上作废记录，什么都不提交，命令得到 `wow.command.request-voided`；作废时发现请求已提交，就照查到提交处理。键仍被别人占用时（两个事实都提交了这个键），记错误日志并计数 `wow.reservation.losses`。
- **附加结果不持久化**（D51）：`putResult` 只随本次提交返回给调用方；重复提交得到「已提交」而不含附加结果，需要可重取的结果应写进事件。

## 8. 领域事件的演进

日志永久保存，领域事件结构必然演进，所以「读旧事件」是领域模型的常态，不是框架的兼容债（9.x 的 `EventUpgrader` 就是这个需求）。

- 事件类型声明 `revision`（`@Revision`）；结构变化时，用户写一个从上一个 revision 到当前 revision 的升级函数（`@Upgrade`，D82），由 KSP 串成链，读日志时按 revision 升级。
- **事件类型的身份是名字，不是全限定类名**：`上下文.聚合.事件名`（默认取类的简单名，可用 `@Name` 固定），所以移动包路径不影响读取历史事件；重命名类时若用 `@Name` 保留原名也不影响历史，若同时改名则须用 `@Alias` 保留旧名以继续读取历史事件（KaeX 检查表 C9）。
- Manifest 记录每个事件类型的当前 revision；升 revision 只豁免服务自己的存储，事件或状态的 schema 一旦有外部读者（事件查询、快照查询、发布流的订阅者），删字段、改类型仍判为破坏（审查 A4-5）。
- 退役的事件类型（删去了类）在 `@AggregateRoot(retiredEvents)` 里声明，读取时跳过，不解码（D219）；未声明的未知事件名照旧报错。一个改过名（`@Alias`）又退役的事件，新旧名字都要列出。Manifest 在聚合下记录退役的事件名（`retired`，审查 A4-12）：兼容门把「删除且其名字与旧名都已退役」判为加法，删除而未退役判为破坏，从 `retired` 里移除名字也是破坏；迁移工具的映射核对接受映射到退役名。
- 与迁移层的分工（D22）：**框架**格式的不兼容变化只在迁移层处理；**领域**事件的 revision 属于用户模型。
- **加法不是格式变化**（R5-1）：「运行时只读当前格式」若理解为任何改动都要迁移，框架格式在主版本之间就冻结了。所以只有不兼容的变化才升格式版本、进迁移层；新增带默认值的可选字段、新增枚举值之外的扩展点，是同一格式版本内的加法，新旧代码都能读。

## 9. 边界说明

- 构建：10.0 只支持 Gradle（KSP 与 Gradle Worker 里的 Manifest 补全，D239 ②）；纯 Maven 项目不在 10.0 范围内。Java 用户可用注解写法（配合 KSP）或 `AggregateModelBuilder`。
