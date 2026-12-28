# 01 编程模型

用户怎样写领域，内核替他保证什么。事件写进日志以后的事，在[事件的演进与定时](01-events-and-schedules.md)；跨聚合的唯一（预留键）在[预留键](01-reservations.md)；一条命令怎样准入、排队与追加，在 [02](02-write-path.md)。用法见[领域指南](../docs/zh/guide/aggregates.md)。

## 1. 五类函数

| 函数 | 做什么 | 能不能有 I/O | 不成时 |
|---|---|---|---|
| 决定（`@OnCommand`） | 看状态与命令，产出事件、“没有变化”或拒绝 | 能 | 当场答给调用方：拒绝，或故障 |
| 演化（`@OnSourcing`） | 把一个事件用到状态上，只看状态、事件和它所在的提交 | 不能 | 模型的缺陷，当场失败 |
| 投影（`@Projection`） | 写读模型，自己按版本守卫 | 能 | 重试，再停放这个聚合 |
| 反应器（`@Reactor`） | 对外做事，自己保证幂等 | 能 | 同上 |
| Saga（`@Saga`） | 由提交引出命令 | 能 | 同上 |

没有错误处理函数（9.x 的 `@OnError`）：拒绝是决定的一种结局，失败后的补偿写成 Saga。

**决定**可能重来（版本冲突、调用方重试），所以它对外做的事要么幂等，要么能撤。`DecideScope.onAppendFailure` 登记怎么撤，确知没提交或命令被拒绝就跑（带着事件提交的拒绝也算，[02](02-write-path.md)）；结局不明、进程死了都不跑，不许漏的事还得自带过期，[预留键](01-reservations.md)就是这样。撤与 `afterAppend` 动作只试一次，失败记日志并计数。`putResult` 的附加结果只随这一次提交答给调用方，不存，重复的请求拿不到；要能再取的，写进事件。

**after 钩子**（`@AfterCommand`）是决定的一部分：看到的状态与命令函数相同，还没演化；它的事件接在后面，同一条流一起提交；它拒绝或失败，命令函数的事件也不写。内置的生命周期与定时命令，点了名才跑它。

**订阅处理函数**的第一个参数定它被叫几次：`StateEvent<S>` 每次提交一次，`StateTypedEvent<S, E>` 或 `E` 每个这样的事件一次。编译器从这个类型得出读哪些聚合与事件，写进 Manifest。状态都是整次提交之后的，不给逐个事件的中间状态。

- 对外调用的幂等键是 `invocationKey`；`executionId` 在同一提交的几个事件里相同。
- Saga 引出的命令都提交了，这次处理才算完；跨上下文的，broker 收下就算。被拒绝的交给 `@OnRejected`，没有就停放（[04](04-subscriptions.md)）。

### 拒绝可以抛出；`check` 与 `error` 是故障，不是拒绝

`reject(code, message)` 与返回 `Decision.reject` 一样；函数因此能直接返回事件的类型，内核照着核对产出。领域自己代码里的 `require` 答 `wow.command.invalid`：只认 `IllegalArgumentException` 本身，子类是故障，JDK 与库抛的也是，看抛出处的包名认。`IllegalStateException` 一律是故障（500）：运行时分不出它来自 `check`、`error()` 还是某个库，不变式坏了不能冒充业务上的拒绝。决定里调别的 Wow 服务，对方的拒绝就是本命令的拒绝，故障与超时是故障。

- 没取：`check` 答 409（原来的做法）；拒绝只能返回，返回类型就说不出产出哪些事件
- 守住：`ThrownRejectionsTest` `KernelAfterHookRejectionTest`
- 来历：D311 D314 #8442 #8839 #8850

### Saga 一次处理里发给同一目标的几条同类命令，各要带业务键

派生命令的请求 ID 由执行、目标、命令稳定名（首个 `@Alias`，无则当前名，或系统名）与业务键（`CommandRequest.requestId`）算出，重投时保持不变。只发一条不用给键；多条里有没给的，处理失败并停放。逐个事件调用的函数另带事件在存下流里的位置（含已退役事件）；定时与取消按定时的键认，同键未给业务键时才按先后编号。

- 没取：按第几条编号：重投时构建顺序一变，两条命令就互换 ID；按正文区分：正文变了会多做一次
- 守住：`DerivedIdentityTest` `DerivedRequestIdsGoldenTest` `RedeliveredAfterEvolutionTest` `DerivedRequestCompatibilityTest`
- 来历：D480 ①、D346、#6794、#10334

## 2. 状态

### 状态默认可变，不可变的好处由内核给

不可变时，嵌套的集合每改一处就层层 `copy`，代价落在每一行业务代码上；它的好处内核都能给：尝试失败就丢弃对象，重新加载；一个聚合同时只有一条命令在跑；每个版本提交时序列化一次，快照与订阅只拿这份视图，拿不到活的对象。返回新状态的演化函数照样认，编译器按签名分辨。

代价是决定函数能绕过事件直接改状态，内存就与日志不一致。测试 DSL 在每次决定前后比一次状态，改了就失败；运行中不查。

- 没取：只支持不可变；运行中也比，每条命令多序列化两次状态
- 守住：`DecidePuritySpecTest` `KernelStateCacheTest`
- 来历：D7

## 3. 从注解到模型

服务的领域用注解写。编译器给每个模块生成三样：各聚合的模型工厂与订阅的绑定（`ProcessorBinding`）、列出它们的 `ModelProvider`、Manifest 片段。宿主只从 `ModelProvider` 找模型，不用反射（[00](00-architecture.md)）。

- 领域服务是工厂函数的参数，宿主建模型时绑一次，执行时不再按类型找。
- 生成的代码不认识运行时，领域模块依赖内核就够。它调用的声明改了，就抬高 `ModelProvider.BINDING`：别的版本编出来的模块启动时就被拒绝。
- `aggregate { }`（Decider DSL）造出的是同一个 `AggregateModel`，给测试、内置的聚合与直接嵌入内核用。编译器读不到它，没有 Manifest，也就没有路由与客户端，所以服务的领域不用它写。

### Kotlin 是唯一推荐的语言，Java 不作支持

领域、测试与调用 Wow 的代码都用 Kotlin 写。Java 源码不拒绝，也不承诺什么；编译器读得懂 Java 类，因为 Kotlin 领域会用到库里的 Java 类型。

- 没取：留着 Java 门面，只在文档里不推荐：声明与文档说法不一，还要维护到 10.x 结束；加检查拒绝 Java 源码：没有它要防的错，还会误伤用到这种类型的领域
- 守住：`InheritedAggregateIdTest` `JavaNullabilityTest`（只守读得懂 Java 类型）
- 来历：D657、#10308

## 4. 调用形态

编译器按签名给每个函数选定一种调用，运行时不再判断。

- 普通函数当作不阻塞的纯计算，就地在共享的工作线程上执行；`suspend` 函数挂起时才让出。状态在缓存里时，普通函数的命令从车道取出到追加前不挂起、不换线程。
- 会阻塞的（如 JDBC）标 `@Blocking`，每次调用一条虚拟线程。没标却阻塞，会卡住同一线程上的别的聚合。
- 签名还定整条命令怎么走：查不查重、有没有时限、成不成批，见 [02](02-write-path.md) §1。
- 返回 `Mono`、`Flux` 的，由 `wow-reactor` 等出结果；类路径上没有它，编译报错。它只适配处理函数的返回值，调用方与各端口只有协程。

## 5. 身份与归属

命令体只放业务数据。租户、所有者、空间与操作人由准入从调用方得出（[02](02-write-path.md)），决定函数从 `Command<X>` 读；只有聚合 ID 可以写在命令体里。

### 命令体可以用 `@AggregateId` 给出目标 ID

目标 ID 本来就在业务数据里时，不必另写转换器，也不必在路径里再写一遍；创建命令和其他命令都能用。属性名记进 Manifest 的 `idProperty`，没有命令类的发送方也能从 JSON 读出目标。另外又给了 ID 而不一致的，拒绝。目标由转换器找的（`@Unaddressed`、`@MountedCommand`），和 ID 就是所有者的，不能标。

- 没取：命令体一律不放 ID，每种命令写一个 `CommandTransformer`；像 9.x 那样见到名叫 `id` 的属性就当目标：是不是目标，名字说不清。创建命令有 `id` 却没标，编译时拒绝，否则会悄悄建出新聚合；其他命令只告警，没有目标的发不出去
- 守住：`AggregateIdManifestTest` `UnmarkedAggregateIdTest` `BodyIdAdmissionTest`
- 来历：D68 D378 D437

### 每个所有者只有一个的聚合，ID 就是所有者

如购物车，标 `@AggregateRoot(idSource = OWNER)`。有所有者的调用方走不带 ID 的路由，指的就是自己的那个：准入取他的所有者作 ID，从不生成新的；指名别人的碰不到。没有所有者的（如员工、服务）要写明 ID。所以领域代码不用再查归属，所有者也不能转移。

- 没取：客户端把用户 ID 填进路径，领域代码自己核对：漏查就越权，不带 ID 的创建还会生成第二个；另存所有者到聚合的对照：多一份要保持一致的数据
- 守住：`OwnerIdAdmissionTest` `KernelOwnerIdTest` `KernelFixedOwnerTest` `IdSourceManifestTest`
- 来历：D370

### 调用方的应用是请求的属性，不进聚合的身份与归属

多数领域不按应用分开；放进 `AggregateRef` 或 `Scope`，唯一键与分区哈希就多背一段用不着的东西。所以它只是请求事实 `app_id` 与 `Caller.app`，由解析器填认证过的值；要按应用分开的领域（如视图存储）自己编进业务键。派生命令只继承 `RequestFacts.PROPAGATED` 里的事实：应用说明为谁而做；`remote_ip` 与 `user_agent` 只说明那次请求从哪来，不继承。

- 没取：给 `Scope` 加一栏应用；写进 Manifest（构建时不知道谁来调用）；派生时整份复制请求头
- 守住：`CommandIntakeTest` `RejectionBindingTest` `CommittedBindingTest`
- 来历：D232

## 6. 生命周期

删除、恢复、转移所有者、转移空间，是每个聚合都有的系统命令，由内核决定。它们改的是内核在状态旁边记着的归属与“已删除”，不是用户的状态；状态也要跟着变的，就为那个系统事件写演化函数。`@AggregateRoot(lifecycle)` 只收窄内核受理哪几条命令，不限制领域自己的命令产出这些事件。所有者固定的（`ownership = TENANT`，或 ID 就是所有者）除外：没有 `TransferOwner`，自己的命令也不许产出 `OwnerTransferred`。

### 自定义的删除与恢复，是自己的命令产出系统事件

`CloseCart(reason)` 在同一次提交里产出 `CartClosed` 与 `AggregateDeleted`。删没删只看系统事件的名字，读日志的一方不必认识领域的类。要作用于已删除的聚合，命令标 `@OnCommand(onDeleted = true)`，这样才能产出 `AggregateRestored`。

- 没取：领域事件实现标记接口就算删除（9.x）；在注解模型里给 `DeleteAggregate` 等系统命令写决定函数，编译时拒绝，只想附加事件的用 `@AfterCommand(include)`。DSL 仍可覆盖它们，系统事件只许产出那条命令自己的
- 守住：`LifecycleCompositionTest` `KernelCompositionTest`
- 来历：D336
