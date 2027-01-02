# 01 事件的演进与定时

[编程模型](01-programming-model.md)的另一半：事件写进日志以后的事。旧事件怎样一直读得懂，提交记的是什么时间，定时怎样随事件一起提交。用法见文档站的[事件演进](../docs/zh/guide/event-evolution.md)与[定时](../docs/zh/guide/scheduling.md)。

## 1. 事件怎样演进

日志永久保存，事件类会变，读旧事件是常态。这里只管领域事件；框架格式见 [08](08-data-protocols.md)，9.x 迁移见 [07](07-migration.md)。

- **认名字，不认类**：事件叫 `上下文.聚合.名字`，默认取类的简单名，`@Name` 可以另定。换包不影响历史；改名就用 `@Alias` 留下旧名。命令也一样；派生请求 ID 取首个 `@Alias`（[01](01-programming-model.md)），连续改名只往后追加，不得调序或删掉首个（`checkWowManifest` 拦下）。
- **修订号**：结构变得旧记录对不上了，就抬高 `@Revision`，写一个从上一个修订号升到这一个的 `@Upgrade`。编译器把它们串成链，断档、重复都报错；读日志时逐级升，日志不改。只加带默认值的可选字段，不用抬：旧节点略过它，快照里会写明（[03](03-snapshots.md)）。例外（兼容检查会拦）是发布出去的事件新带 `@Sensitive` 或只写标记的值，必须抬：滚动升级时旧节点不认得标记，会把原值发进主题；不认得的修订号它不发，停放等新节点。修订号比模型新的记录，要解码的（加载、订阅）当场失败；`events` 查询见 [05](05-queries.md) §1。
- **`@Upgrade` 写在两处之一**：写在聚合所在的模块，只升级本服务日志里的旧记录；写在事件类自己身上，就随 api 模块也到达别的服务。一条链可以两处各有一段；同一个修订号写两处，编译报错。
- **修订号只管自己的历史**：事件查询按当前的修订号给出事件，发布的流按发布那一刻的，所以删字段、改类型，抬了修订号也仍算对外的破坏。
- **退役**：不要的事件，删去类，把日志里存的名字（连同旧名）列进 `@AggregateRoot(retiredEvents)`。读到就跳过，那次提交仍占一个版本，同次提交后续事件仍按存下的原始位置算派生请求 ID 与 `invocationKey`。没列的未知名字与太新的修订号一样处理，不悄悄丢；基线里有的，构建时就拒绝。停止产出它的下一版才能退役：滚动升级时旧节点还会写它。
- **状态**的结构变了，抬高的是 `stateRevision`，快照从日志重写（[03](03-snapshots.md)）。

### 事件在一个修订号下读什么，是定死的

Wow 的 JSON 悄悄略去类里没有的名字；旧节点读有些类时，也悄悄略过新字段，快照写不明。所以存过的名字只能以两种方式不再被读：类用 `@JsonIgnoreProperties` 点名放弃，或唯一一个同类型的新属性用 `@JsonAlias` 接管；字段只能加给 Jackson 照常读的类。其余在构建时一律拒绝，要新修订号，哪个版本、哪个标志都放不过；旧基线带旧删除记录也拒。生成器修订号 1 的基线没写类怎样读，别名当作原有并告警。状态不按这条判，定时命令见 §3；请求体里放弃的名字照旧拒绝。

- 没取：按注解的每种组合推断旧记录还读得出什么。三轮评审每轮都找出五到七种漏掉的，每种都悄悄丢值；代价是少数读得出的改动也被拒，如改名后改回
- 守住：`EventReadsTest` `StoredHistoryGateTest`
- 来历：#10338、#10399

### Jackson 会略过的名字，事件与命令的类带着就不能构建

Manifest 说读得到、Jackson 却略过或重放覆写的名字均在构建时停下：`@JsonIncludeProperties`（含映射类及展开成员外）漏列的旧名或展开成员名、这种列表下的映射与 any-setter，record 里忽略的同名旧名，any-setter 旁未列入 `@JsonIgnoreProperties` 的忽略属性，以及类写出却不读的旧名。日志与定时在这些名下存的值会悄悄丢掉或改写，从改动看不出来，所以构建时停下；命令不论定时与否都查。

- 没取：用关键字写进 Manifest，改动时才拒绝。换 Jackson 不动类照样丢值；构建时拒绝拦不到人，真实服务零处（对照：`@AggregateRoot` 在 286 个文件里）
- 守住：`EventReadsTest` `PassedOverNamesTest` `ScheduledCommandReadsTest`
- 来历：#10338、#11000

### 事件与命令的 any-setter 只收 `JsonNode` 或 `Any?`

状态、事件与命令在构建时已拒绝开放类、展开成员与引用包装（`UnsupportedShapes`）；对声明了 schema 放行的类，开放类写成 `additionalProperties: true` 而不比对 `@JsonAnySetter` 的值类型，若收具体类型会绕过兼容检查。所以事件与常规命令（不含挂载/系统命令与状态）的 `@JsonAnySetter` 只放行 `String`/`Any?` 键配 `JsonNode` 或 `Any?`（仅纯 JSON 值），否则改用普通 `Map<String, V>` 属性。

- 没取：把值类型写进 `additionalProperties` 的 schema（破坏 `allOf`、读写对称、`@JsonAppend` 与 OpenAPI）；放行标量/列表/值类（允许暗中收窄）
- 守住：`AnySetterValuesTest` `UnsupportedShapesTest`
- 来历：#11115

### 升级函数可以写在事件类上，随 api 到消费方

别的服务换上新契约后，仍要读得懂主题里旧修订号的记录。写在事件类自己身上（伴生对象，或 `object` 事件本身）的 `@Upgrade` 跟着 api 的 jar 走，生产方与消费方用同一个函数，主题、Manifest 与 REST 都不用变。只有依赖那个 api 的 JVM 消费者受益；由 Manifest 生成的消费者只读当前修订号。

- 没取：一律停放，让人改用 `PublishedEvent` 自己读（消费方先升级、从头读主题，都会永久停住）；把升级步骤写成数据放进契约；在 Manifest 里记最早可读的修订号（要改对外的结构，而只有兼容检查用得着，记在基线即可）
- 守住：`TravellingUpgradesTest` `PeerUpgradeBindingsTest` `EventMatrixTest`
- 来历：#7644、D635

### 事件、命令、状态与聚合根不带类型参数

日志、编解码与 Manifest 只按类给载荷起名，一类一名、一份 schema。类型参数在重放或转发后就丢了：决定时是 `Money`，重放回来是键值。所以构建时拒绝，每种载荷写具体类；泛型基类配具体子类、具体类里的泛型属性照常可用。

- 没取：按“类加类型参数”命名载荷，要改日志与 Manifest 的格式，它们从 10.0.0 起冻结
- 守住：`GenericPayloadClassTest`
- 来历：D603、#9062

## 2. 提交的时间

决定与演化都不读时钟。常规命令决定读 `DecideScope.now`，它就是这次提交的时间；演化函数从第二个参数 `EventStream` 读回同一个值，重放时也一样。手动运行的作业或定时器带模拟 `now` 时，只有 `DecideScope.now` 与到点校验读它，提交与写入时间仍取节点时钟，历史才说得出真正何时提交；状态要用那一刻的，记入事件。节点间时钟有偏差，后一版的提交时间可以早于前一版，照记不改。守 `:kernel SnapshotClockSkewTest`。

### 一次提交有两个时间：事情发生的，与写进日志的

两者平常相同。从别的系统导入的创建命令，可以用 `@OccurredAt` 声明发生的时间：提交时间与 `firstEventTime` 就是它，查询与数仓读的也是它。写入的时间另记在 `wow.commit.written-at` 头里，定时、按时间起读的订阅与落后多少都按它算。何时导入是业务事实，写进导入事件。

- 没取：在状态里另设创建时间，同一件事就有两个答案，界面与数仓都得绕开系统字段；用请求头声明，任何命令都能带，声明在命令类上则只有模型点名的能用；为导入时间加系统字段，那是为特例加通用字段
- 守住：`KernelOccurredAtTest`
- 来历：D422

## 3. 定时

一个定时是聚合的一件事：键、规则（`at`、`after`、`cron`）、到时发出的命令和它的目标。同一聚合里再设同一个键，就是改期。

- **设**：决定函数用 `DecideScope.schedule`，提交里多一个系统事件 `wow.schedule.ScheduleSet`，取消是 `wow.schedule.ScheduleCancelled`。Saga 用 `SagaContext.schedule`，引出系统命令 `wow.schedule.SetSchedule` 或 `wow.schedule.CancelSchedule`，由目标聚合自己提交。
- **存**：内置订阅 `wow.timers` 照日志写 `TimerStore`，它跟着设定时的那种聚合的日志放。每次写都带提交的版本，所以重放不会把定时拨回去，也不会让发过的复活。删除聚合就取消它此前设下的，恢复也不带回来；删除的那次提交自己设的（如到点清理）照留。存下的命令没有修订号：类加了字段，滚动升级时旧节点设定或触发都不应用那个值（直接丢弃；由定时器跨上下文发往旧目标入口时被拒绝），本服务 Manifest 调度的命令在构建报告与控制台提醒升完再用（#10339）。
- **发**：由设它的那个聚合所在分区的属主发，目标在别处就转过去。先用条件写认领，再发，再记结果；属主死了，认领到期后由下一个属主重发。请求 ID 由设定它的请求、键、目标与到期时间算出，同一次到期重发几遍，目标只决定一次。`Misfire.COALESCE` 合并错过槽位时精确落到最新到期时间，`skipped` 计数在 `ScheduleContext.MAX_SKIPPED`（100,000）处停止并表示“至少跳过这么多”，不估算也不在已存事件中加字段（#10355）。
- **决定**：目标按自己的时钟等到点，按那时的状态决定，不会提前。被拒绝是正常的守卫，不重试，也不进 `@OnRejected`。技术故障退避重试，用尽了先由 `FIRING` 转为 `PARKING`（`dueAt = now + claimTtl`），写完失败台账再落成 `PARKED`（[04](04-subscriptions.md) §2）；写台账前或落 `PARKED` 前崩溃，`dueAt` 到期后由分区属主认领补齐台账与 `PARKED`，不重发命令；`parked(target)` 同时返回 `PARKING` 与 `PARKED` 条目，运维重试或跳过不会误删正在停放的台账条目。
- **周期的作业**（`@OnSchedule`）不另起一套：每个作业是内置聚合 `<上下文>.schedule` 的实例：默认整个服务一个；`JobScope.TENANT` 每个租户一个，可各改规则；`JobScope.SHARDED` 每个日志分区一个，由分区的属主跑。到点提交 `JobTicked`，由作业自己的订阅处理，重试、停放与接手都和别的订阅一样。遇上不认得它的节点，`SHARDED` 实例自动停用（下次有节点拿到分区会重新启用）；其余不提交停用，由健康检查 `schedules` 点名，见下。

到期未发的定时由 `wow.timer.overdue` 报出：本节点可读分区中最早到期者等了多久（含退避重试中的），正常无逾期为 0；读定时器持续失败且无已知逾期时不报 0，由健康检查 `loops` 的 `reads of <context>` 点名（[02](02-routing-and-leases.md) §3）。`wow.timer.delay` 发出才记；超过 `wow.timers.expires-after` 的不算。

### 定时与领域事件同一次提交，定时器存储只是派生的

设了定时而事件没提交，或事件提交了而定时没设上，都是丢事实。写成系统事件，两者就同成同败；定时器存储可以删掉，照日志重建。

- 没取：决定时直接写定时器存储，与提交不是一回事，中间崩溃就只剩一半；Kafka 的延迟主题、外部的调度器，同样不与提交同成同败，还多一个部件；让应用自己定期扫描，每个领域各写一遍
- 守住：`KernelScheduleTest` `TimersSubscriptionTest` `ScheduledCommandsTest` `TimerStoreSpec`
- 来历：D166 D198 D307

### 定时发的命令记着设定它的那次提交，对不上就停放

日志丢了设定的那次提交，同一个请求再提交一遍，算出的请求 ID 一样，目标却还留着上一段历史的：当成重复，命令就悄悄丢了。所以命令另带 `sourceAppendId`，即那次提交的 `appendId`；目标记的不是它，或没记，就什么也不执行，头一次就停放，写明两边。重试照样停放，跳过就取消整个定时，周期的要重新设。手动 `fire-timer` 在本上下文内答 `FAILED`；跨上下文发出即答 `EXECUTED`，对不上由目标入口停放。只在 `SourceCommits` 比。

- 没取：把 `appendId` 算进请求 ID：丢过提交后，同一条命令会悄悄执行两遍；沿用第几次到期：重建定时器后次数会变
- 守住：`SourceCommitsTest` `TimerRunnerSourceConflictTest` `ScheduledSourceCommitSpec` `SourceCommitRulesTest`

### 定时存着的命令读什么，也是定死的

存下的命令也悄悄略去类里没有的名字，又没有修订号与升级函数。所以被定时过的命令，存过的名字照事件的规则判（§1），而且一直有效：点名放弃，或唯一一个新属性接管；其余在构建时拒绝，出路是为新结构另立一个命令。放弃的名字按原类型也不许回来；基线里 `storedCommands` 只留曾被定时过的命令清单，带旧字段结构的基线在构建时拒绝并给出迁移步骤。

- 没取：删掉的字段照旧放行，只拦它换个类型回来，那时值已经悄悄丢了；放弃的名字按原类型放回来，就得推断哪种组合还读得出，事件那边已经不这样做
- 守住：`ScheduledCommandReadsTest` `StoredCommandsTest`
- 来历：#10338、#8837

### 基线只留放弃的名字，不再记早先的字段形状

类已通过 `$defs` 里的 `x-wow-given-up` 点名放弃的字段，基线直接保留即可：按原类型也不许复用，升修订号才清空。类点不出名字的三处——删掉的计算属性、降成普通类的类型标识、整支移走的子类字段——由基线的 `lostNames` 补记；曾被定时过的命令只在 `storedCommands` 留空条目。带旧式 `eventTombstones` 或 `storedCommands` 字段结构的基线在构建时拒绝并打印迁移步骤。

- 没取：按路径语法把早先删除字段的完整 schema 记进基线（旧的 `eventTombstones` 与 `storedCommands` 形状表），或为旧基线加一层长期兼容读法
- 守住：`LostNamesTest` `EventTombstonesTest` `StoredCommandsTest` `OnceScheduledCommandsTest`
- 来历：#10491（取代 D582、D587，保留 D585）

### 不认得非分片周期作业的节点不提交停用，留待重试并在健康检查报出

实例状态不记作用域，只记 `SHARDED` 的分区号，旧节点分不出 `TENANT` 与 `SYSTEM`；若直接提交 `JobDisabled` 并取消定时，回滚后每个租户的作业都会永久停掉。不提交、保持定时退避重试且不停放，恢复后 `misfire` 与 `skipped` 照旧成立；彻底移除作业前由运维停用。

- 没取：在 `JobDisabled` 里加字段标明“节点不认得”，会改动已存事件格式，且启动时也扫不出各个租户的实例
- 守住：`ScheduleJobModelTest` `ScheduleJobsNodeTest` `UnknownJobTicksTest`
- 来历：#10420
