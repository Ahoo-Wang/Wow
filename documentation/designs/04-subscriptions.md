# 04 订阅

提交之后的事由订阅做：快照、投影、Saga、反应器、Sink。本页写读日志、失败、起点与抄到别处（§1～§4）；跨上下文与发命令（§5）、等待（§6）见[上下文之间与等待](04-contexts-and-waits.md)，处理函数写法见[订阅](../docs/zh/concepts/subscriptions.md)。

## 1. 怎么跑

订阅由名字、过滤器和处理函数组成。名字连同上下文（`SubscriptionId`）即身份，检查点、停放条目与配置记在其下：改名即新订阅，旧名残留启动时告警。内置都叫 `wow.…`，编译器不许处理器用此前缀。

分区的属主（[02](02-routing-and-leases.md) §3 的租约）跑这个分区上的全部订阅：

- **一个分区只读一次**，分给全部订阅。落后的、在途已满的，离开自己追，追平再并入：慢的不拖住快的。
- **同一聚合按版本串行，聚合之间并行。** 顺序只在一个订阅之内；合并多个聚合的投影须按各聚合版本守卫。
- **检查点**是连续做完的最低位置，每分区一个。单分区在途有上限（`wow.subscription.max-in-flight`）；崩溃重做的是在途的加上最近一次存检查点（`wow.subscription.checkpoint-interval`，默认 1 秒）之后做完的。
- **重复是常事。** 换属主时新旧可能同时做同一条；不用令牌拦（[00](00-architecture.md)），靠幂等：检查点只进不退；同订阅对同聚合至多停放一条，留最早版本；投影按版本守卫；对外调用拿 `invocationKey` 作幂等键；Saga 派生请求 ID 由本次执行算出（[01](01-programming-model.md) §1）。

处理函数拿到事件流和提交后的状态。状态先用提交时序列化好的那一份；没有（重放、换了属主），就从上一版、快照或日志算出来，同一聚合同时只算一次，重放长的先排查询的许可。所以订阅哪个上下文的日志，服务就要带着它的领域模型。

### 每个处理函数自成一个订阅

共用检查点时，一个失败重放会连累其余重做。分区只读一次，多订阅几乎不花钱。

- 没取：一个处理器类共用一个检查点
- 守住：`SubscriptionBindingsTest` `SharedTailTest`

### 要讲先后的 Saga 步骤共用一个订阅；移进已在跑的，算破坏

`@OnEvent(subscription = "…")` 同名的函数共用检查点与停放：一次提交派生的命令都提交了（跨上下文的，broker 收下了），才做下一次。各函数的执行 ID 不变。移进新的，从各成员最低的检查点读起，重做的由请求 ID 去重。移进已有的，从它自己的检查点读起，成员落在后面的那一段没人处理，所以兼容检查判为破坏；成员停放的聚合仍由它接管。

- 没取：运行时替迟到的成员单独补跑：要多存一条记录；补出的命令排在别的成员较晚的命令之后，破坏答应的先后
- 守住：`:runtime SharedSagaSubscriptionTest` `LateSharedMemberTakeoverTest` `SharedSubscriptionCompatibilityTest`
- 来历：D584、#7453、#8841

### 每个处理函数各自解码一份状态

状态类可变，处理函数拿副本。解码推迟到首次读 `state`，只看事件的不付费；解不出也在那时抛。

- 没取：几个订阅共用解码好的对象
- 守住：`SharedStateReaderTest`
- 来历：D133、D269

### 落后订阅排队追赶，日志与主题分池，默认各四个

激活先启全部分区。落后不超 512 条的实时订阅立即读；有受存储所限订阅超 512 条时，该分区所有超 512 条的订阅（含 Sink）共等许可（`wow.subscription.max-catch-ups`，默认 4，日志与主题分池），受存储所限订阅追平、暂停或 30 秒无进展即还，等待数计入 `catchUpWaitingPartitions`。

- 没取：整分区阻塞与共享 2 许可（挡实时订阅，慢主题饿死本地）；不限或 8（演练 50/s：2/4 均 0 失败，p99 2–3.7 s 对 4.5–10.2 s；8 败 48 条；不限败 772–2,495 条；紧池可调回 2）
- 守住：`CatchUpPermitsTest` `CatchUpIsolationTest` `BacklogActivationTest` `NodeSubscriptionHealthTest`
- 来历：D399、#6407、#11569

### 租约、成员与预留按节点的时钟过期，不取数据库的时间

时间只取宿主 `Clock`：存储经 `StoreConfig.clock` 拿到，预留由 `:spi` 判。节点偏差只会让两节点短暂重做同分区；接手过期预留前先作废原请求（[01](01-programming-model.md) §7），只要求偏差远小于租约时限。

- 没取：以数据库的时间判过期：消掉的偏差本来就写不坏数据，却让测试拨不动时间
- 守住：`LeaseStoreSpec` `ReservationHoldsSpec`
- 来历：D53

### 处理函数没有拦截器，也不排先后

拦截器能改参数、吞错、跳过调用，检查点与停放就不再单由处理结果决定。横切各走固定口：追踪指标走 `Observer`（只读，抛错不改结果）；命令检查、授权、改写走 `CommandValidator`、`CommandAuthorizer`、`CommandTransformer`；失败分类走 `FailureClassifier`。订阅彼此独立，要先后就写 Saga 链。

- 没取：9.x 的过滤器链与 `@Order`
- 守住：`KernelObservationTest` `CompositeObserverTest`
- 来历：D188、D186

## 2. 失败了怎样

每次失败先分类（`FailureClass`）。Wow 自己认得的最先，然后是处理函数的 `@Retry`，再问 `FailureClassifier`：应用的，各技术模块的，最后是内置的。

| 类别 | 怎么办 |
|---|---|
| 不可恢复 | 立即停放这个聚合，不自动重试 |
| 可恢复，没人认得的也算 | 原地按预算重试，用尽就停放 |
| 公共故障：存储、broker、下游连不上 | 停下这个订阅的分区去探测 |
| 过载 | 放慢它，退避重试，用尽才停放 |

一次处理跑过 `wow.subscription.stalled-after`，健康检查与指标就报这个分区停滞。原地重试限单次时长（默认 5 分钟：短过 Kafka 报失败的约 3 分钟，断连就会逐个停放），也限总时长 `max-in-place-duration`（默认 5 分钟，含退避，不计真故障），挂住的函数一次超时即停放（#10337）。读日志、存检查点失败则一直重试：握着租约又不读，分区就没人管了。

**停放**是在台账（`FailureLedger`）里记下订阅、聚合、版本和原因，检查点越过它后面的条目。“原因”只写类名、无值说明、拒绝理由，或丢失 `accepted` 命令的类型、ID 与失败类，不带命令体与敏感值。`FailureDescriber` 认得的失败，消息会引用出错的值，节点日志也不写它；认不得的（处理函数自己的）才留原文。

条目到期自动重试，间隔翻倍，用尽等人处理。停放版前还有未处理的（导入、重启后），先等；处理时才计次。三种不自动重试：

- `wow.timers.sends`、`wow.access.walk` 与 `wow.snapshot.rewrite`（按存储分）。
- 不可恢复的，`wow.receipts.<上下文>` 的拒绝也算。
- 只能跳过的（`skipOnly`）：主题已读不到的，以及 `wow.commands.accepted`（由发送方再发）。

停放由 `parkingId` 认出；操作者传 `failedAt`（跳过必传），不符即拒；改写、删除带它与读前修订号，不动新停放与新扣住的。

停放结束仍需留痕的留在原行，不算停放（`list`、`count`、`hold` 不见、操作者不可动），用完即删：跳过段 `[from, through]`，检查点过 `through` 即清（日志 Saga 另满 7 天）；等跨上下文回执（[§5](04-contexts-and-waits.md)），有答复或满 7 天即清。

台账记没有调用方在等的工作：

| 命令来源 | 技术故障用尽重试后 | 记在谁名下 |
|---|---|---|
| Saga 派生 | 停放触发它的聚合 | 该 Saga 订阅 |
| 命令主题 | 停放目标聚合，带命令位置 | `wow.commands` |
| 定时 | 停放目标聚合 | `wow.timers.sends` |
| 只等 `accepted`，不经主题 | 限时内同请求 ID 重跑，仍失败记 `skipOnly`，不挡其他命令 | `wow.commands.accepted` |
| 其他 HTTP、同步调用 | 不停放：调用方已得错，停放会挡别人 | 指标与日志；调用方为 Saga 则由它停放 |

拒绝是业务结果，不重试，不算失败。Saga 拒绝见 [§5](04-contexts-and-waits.md)；经命令主题来而未到聚合就被拒收，或仅台账摄入越过的（`wow.command.unhandled`，无回执），计入 `wow.command.refusals` 一次；授权器无答复则照故障重试、停放。

### 停放只记停在哪一版，不抄走后面的条目

日志能按聚合读，恢复时从那一版读起，做完再放开：台账只随停放的聚合数变大，先后不乱。扣住一条，先记到停放上，修订号加一，检查点才越过。停放被别处删了，就在原处重新停放，检查点不等重放。

- 没取：后面的条目也存进台账：停得越久越大；重试时再广播一次，不相干的函数也收到（9.x）。扣住、跳过了什么只由节点记着：一崩就漏，或重做
- 守住：`SubscriptionParkingTest` `HeldEntriesTest` `LostLedgerAnswerTest` `DurableSkipTest` `FailureLedgerSpec`

### 台账在出错服务自己的存储里，ops 只汇总

停放须与检查点同可靠，不依赖他服在线。各服务把台账发给 `ops`，扫描补发新增、变更与未确认条目，未变条目按 24 小时错峰对账（ops 主题重现即重发，重建库最多等 24 小时），不自发 `ops` 条目；已解决未送又重启的留在 ops，等人点一次。运维命令（`wow.ledger.*`）发回属主，非属主留请求。

- 没取：台账放 ops；经 Kafka Sink 发布；每次扫描重发未变条目（放大负载）
- 守住：`LedgerPublisherTest` `LedgerPublisherReconcileTest` `LedgerCommandsTest`
- 来历：D14、D141、D304、#10711

### 公共故障停下订阅的整个分区，不逐个停放聚合

下游断了，逐个停放只留下一大批要人恢复的条目，所以整个分区停下，一次只放一条试；停下后的失败不花重试次数，成功一次就继续。几个聚合短时间内一起失败也算；处理函数自己的毛病看起来也一样，所以推断出的停顿有上限（`wow.subscription.systemic.max-inferred-pause`），到了就各自停放。处理函数自己超时的，两样都不算，停下时也照花自己的次数；存储语句超时的，只算进推断。

- 没取：一律按聚合重试，用尽就停放；存储语句超时也算公共故障：总超时的聚合会让分区反复停下，自己却永不停放
- 守住：`SubscriptionPauseTest` `InferredPauseBoundTest`
- 来历：D243、D548、#8467

### 过载不算公共故障，不暂停分区

下游只是忙（命令答 `wow.command.busy`、等待超时、查询并发满、带 `Retry-After` 的 429）时，停下整个分区只会让完成的更少。所以它单独一类 `FailureClass.BACKPRESSURE`：这一条按退避加随机抖动重试，至少等到 `Retry-After`；实时与停放重试各自限速，每次背压减半、成功放开；次数用完只停放该聚合。

- 没取：派生命令等待超时也当公共故障：压测里负载一过上限，暂停让完成数塌得更深
- 守住：`SubscriptionBackpressureTest` `PartitionThrottleTest`
- 来历：D263

## 3. 从哪里开始读

有检查点就接着读，没有才看起点；检查点比日志的头还大（日志恢复过），拒绝启动。检查点不能往回拨，要重读就换名字（Sink 调高 `sink.generation`）：投影以新名字从头读，追平后把读流量切过去，再删旧的。

起点只管首次读时已有的分区。后来加的是空的（回执与发布的流都留在日志的分区，[08](08-data-protocols.md) §8），从头读，全停时加的、新节点先见的也是：各订阅已知分区数记在 `topic-partitions:<topic>`。主题重建见 [§5](04-contexts-and-waits.md)。

### 没写起点的：投影从头；Saga 与反应器从服务接入那条流的地方

投影补齐历史；Saga 与反应器读本日志从末尾，不重做旧事。读别的上下文：分区无人读过就从头，已有则从末尾（Manifest 写 `JOIN`）。首批由 `CheckpointStore.begin` 一次存齐。检查点只在别的服务名下（改了名），拒启。`@OnEvent(start)` 与 `wow.subscriptions.[…].start` 可另定；定为时刻的，扫过分区才找得到：不拦启动与别的订阅，找到才存，之前不算追平。

- 没取：读别的上下文一律从头：给已接入的服务加一个处理函数，就把整段历史再做一遍
- 守住：`:compiler SubscriptionManifestTest` `JoinEarlierIncarnationTest` `PaymentJoinsLaterTest` `:runtime FirstCheckpointAtomicityTest` `RenamedServiceTest` `InstantStartActivationTest`
- 来历：D154、D194、D347

## 4. 抄到别处：Sink

Sink 是内置订阅，只管写；写成才推检查点，重写按 `ref@version` 去重。`PreparableSink`（ClickHouse、ES）须 `prepare()` 成功才取条目与存 >0 检查点，失败停分区重试；启动前问 `startupRefusal()`，确知目标有误拒启，读不到只警告。检查点 >0 后目标被删不重建，以 `SinkDestinationRemovedException` 停分区、查询答 409，直至调高 `sink.generation`。

| Sink | 写什么 |
|---|---|
| Kafka，`wow.transport-sink.<聚合>` | 发布的流，给别的上下文与外部系统（§5）：事件先升到当前修订号，敏感值先遮罩（[10](10-data-access.md)） |
| ClickHouse，`wow.clickhouse-sink@2.<聚合>` | 数仓与数据集的源；各表见 [08](08-clickhouse-tables.md) |
| Elasticsearch，`wow.elasticsearch-sink.<聚合>` | 事件流的副本，供全文检索；从不存日志 |
| CoCache，`wow.cocache-sink.<聚合>` | 最新状态的缓存，供别的服务按 ID 读，先遮罩；属主在缓存里报敏感指纹（租约 30 秒），遮法不同的版本并存时只驱逐不写 |

数仓与检索存原值，读时才遮；第三方 `Sink` 收到的也是，写到外面须先遮。

待写的记录限内存：节点的 Sink 平分堆的一成，满了先等再读状态，不占处理超时。守 `SinkHeldBytesTest`。

历史盖章只守一条：各 Sink 的检查点都越过的流，日志里才抬到认领的纪元，更晚的等自己的条目。目标没盖完，条目、停放或遍历游标不动，崩了由接手的重来。等不到，或本节点少读了字段，就重试、停放，不当盖过：否则被撤销的人还看得见旧历史。守 `AccessRuleRInterleavingTest` `PartialStateAccessStampingTest`。

### 写到的地方比日志活得久：它自己写明最后来自哪次提交

日志回滚后，状态视图缓存仍答丢失历史并拒新提交。每分区存最后提交标记：先于状态写、不退回、不过期、同前缀。启动前核对日志（`MarkingSink`），缺失拒启；读不到不挡启动，断连逐分区轮询；查出丢失单记错误并停该分区。

- 没取：写入被拒时再比较，只查得出又有提交的聚合；每个类型一个条目，慢的分区会用旧提交盖掉新的
- 守住：`SinkHistoryTest` `SinkOutageTest` `LostHistoryTest` `StateViewMarksTest`
