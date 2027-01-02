# 08 数据协议

存下、发出与节点间传的结构及其缘由和规矩。JSON（§6）与命令结果（§7）见 [JSON 与数字](08-json.md)，数仓表见 [ClickHouse 的表](08-clickhouse-tables.md)，字段与 JSON 样例见[线上协议](../docs/zh/reference/protocols.md)（`ProtocolSamplesTest` 守）；日志存储栏目见[日志的存储格式](../docs/zh/reference/protocols.md#日志的存储格式-stored-log-format)（存法见 [03](03-log-and-snapshot.md)）。

| 结构 | 走哪里 | 格式号记在 |
|---|---|---|
| `EventStreamRecord` 与 `Transport`；`SnapshotRecord` | 日志；快照 | 各存储 `wow_format`（每表一条）；Elasticsearch 在 `_meta`，同层 `wow_rewrite` 记 `{fields, covers, claim}`，无欠不写；候选版写的 `task` 只读不写（[05](05-queries.md)） |
| `StateEventRecord`、`CommandWire`、回执 | Kafka，都装在 `Envelope` 里；转发给属主的 `CommandWire` 装在 `ForwardCommand` 里 | 信封；转发的看 `ForwardCommand.FORMAT` |
| `CommandResult` | HTTP、SSE、等待信号、转发的答复、成功的回执 | 自己带 |
| `ForwardCommand`、`ForwardReply`、`WaitSignal`、`ClusterMembers`、`ParkedNotification` | 内部端口；`WaitSignal` 与 `ClusterMembers` 也跨服务 | 自己带 |
| `CallWire` | 服务间同步调用的 `Wow-Call` 请求头 | 自己带 |

## 1. 三层

| 层 | 有哪些 | 规矩 |
|---|---|---|
| 事实 | 事件流 `EventStreamRecord`，连同提交占了、放了哪些键 | 只写一次；只有“现在谁能看”一栏会改，见[数据权限](10-data-access.md#数据权限) |
| 视图 | 状态、快照、索引、Sink 的表 | 由事实推出，可以丢掉重建 |
| 传输段 `Transport` | 没走完的等待、追踪 | 只为投递，对错都不靠它；领域代码与查询看不到，重放与迁移时丢掉 |

加字段先定层次：谁、何时、因何提交进事实；仅投递用进传输段。命令 `headers` 原样进事实，准入只收名单上的请求事实，不收追踪 ID。

传输段由运行时编成字节，日志原样存还、从不解读，加字段不改后端（守 `EventLogEntryCases`）。等待不含内部地址（见 [04](04-contexts-and-waits.md)）。发布记录带传输段，不带占放键记录。

## 2. 名字

存下与发出皆用模型名，不用类名：改名换包仍可读历史，模型改名用 `@Alias` 留旧名。

- **命令与事件的类型名**是 `上下文.聚合.名字`，Manifest 里只写最后一段；Wow 自己的以 `wow.` 开头。Saga 与自定义路由的派生请求 ID 同样用命令的稳定名，不用 JVM 类名（Saga 规则见 [01](01-programming-model.md)；[自定义路由](../docs/zh/guide/service-routes.md)只给没带请求 ID 的命令派生，同目标同类命令按发送顺序区分）。
- **聚合引用**写成文本是 `上下文.聚合/租户/ID`，各段里的分隔符与 `%` 转义，两个引用不会是同一段文本。算分区用的键不转义，是另一段文本，不能互相代替。
- **提交**的标识是 `引用@版本`，下游按它去重。一次提交里的事件没有自己的 ID；要指到某一个，用提交加它的序号：进程内从 0 数，ClickHouse 的 `event_index` 从 1 数。
- **表、集合与 Elasticsearch 索引**名为 `<种类>__<上下文>__<聚合>`。折名唯一入口是 `NameRules.storagePart`（小写，余换 `_`）；拒绝相邻分隔符与折叠重名，使 `__` 仅为连接符且不撞表。超 63 字符由 `StorageNames.limited` 截短，以 `__0` 加 8 位十六进制哈希收尾：各段都以字母开头，截短名不会是别人的全名。PostgreSQL 索引与约束也用 `__` 接后缀，截短保后缀完整；查询索引的派生名用同一规则。哈希相同或上下文折叠重名，仍落到同一个名字的，启动时由 `ModelRegistry` 拒绝。守 `StorageNamesTest`、`StorageNamesCollisionTest`、`ModelRegistryStorageClashTest`。

## 3. 命令

走命令主题的与转发给属主的，是同一个形状 `CommandWire`。

- 等待计划只留在发起的节点，命令只带没走完的那几跳，放在传输段里。
- `caller` 给收的一方判策略与授权用（[安全](10-security.md)），从不进日志。

### 同一个请求 ID 是不是重试，只比聚合与命令类型名

请求 ID 仅在同一租户与聚合类型内比；换了已知命令类型或聚合即拒绝（`wow.command.request-id-reused`，MongoDB 只认同分区聚合；任一侧命令名不在本版模型且不同时判不出，见 [02](02-write-path.md)），未变则作重试答首次结果（不论命令体）。碰不到首次聚合只答“不存在”。一次业务请求一个 ID 是调用方契约；无 ID 创建与转换命令见 [02](02-write-path.md)。

- 没取：存命令体的哈希来比。命令体在写路径上不必序列化，为它每条命令多做一次序列化与哈希：内核一条约 3.5 µs，写事件的 JSON 加算哈希就占 2.9 µs，没有分开量。命令加一个字段，部署前后哈希就不同，重试被误判成换了用途
- 守住：`KernelRequestReuseTest` `KernelRecentRequestsTest`
- 来历：D46、D55、D561、#8545

## 4. 事件流

- **`scope` 是这次提交之后聚合归谁**，不是发命令的人：投影、授权与快照直接读它，不必回放。只有 `OwnerTransferred` 与 `SpaceTransferred` 会改它，内置转移命令与领域决定都可产出。守 `KernelScopeTest`。
- **`operator` 是在谁名下提交的**，审计以它为准：主体的 ID、他自己的租户、是不是到别处行事（`actedElsewhere`）。派生、补偿与定时的命令继承根命令的操作人；没有人发起的，写 `system:<组件>`。
- **`causation` 是因何提交**：`correlationId` 是整条链的根命令，`causationId` 是直接的上游，对 Saga 派生的命令就是它处理的那次提交。调用方直接发来的没有，它自己就是根。等待链按根命令关联。
- **`appendId` 是哪一次追加写下的**：流、快照与状态事件都带，必填。只供 Wow 认自己的提交与历史（[为什么](03-log-and-snapshot.md)）；读者去重仍凭 `ref@version`，查询看不到它。Saga 与定时发来的，流、作废与占用另记 `sourceAppendId`：它处理的或[设定时的那次提交](01-events-and-schedules.md)，也看不到。
- **定时、删除与转移也是事件**：与领域事件同一次提交；定时器的存储、`deleted` 标记与快照里的定时都由它们推出，可以重建（[01](01-events-and-schedules.md)）。快照按键存定时；Elasticsearch 存成数组 `[{key, rule}]`，非数组即视为不可读、照日志重放（[05](05-queries.md)）。
- **`access`、`access_as_of`、`access_as_of_epoch`**：事件流当前访问属性、版本与认领纪元（`Int`，`0` 无认领，认领从 `1` 递增）；快照行存 `claim_epoch`、`stale_version`。
- **框架自己要记的少数几样写在 `headers` 里**，以 `wow.` 开头，不另开栏：随拒绝一起提交的拒绝、声明了发生时间的提交实际写入的时间、转换之前的命令，以及转换出的创建的 ID 是不是准入取的（`wow.transformed-assigned`，没有就是转换器指明的）。调用方不能写这些名字。
- **预留不在日志里**，是 `wow_reservation__…` 的 `reservation` 一栏里的一段文本，只有 `:spi` 读写（`ReservationRow`）：`conf` 是按哪次提交归谁（`tenantId` `id` `version`），`holds` 是还没确认的占用（`id` `tenantId` `aggregateId` `requestId` `version` `expiresAt`，可有 `sourceAppendId`）。空的不写，不认识的成员原样留着；存储只比文本，所以 PostgreSQL 用 `text`，不用会改写它的 `jsonb`。

### 预留键是提交的事实，只存摘要

一次提交占了、放了哪些键，写在事件流的 `key_changes` 里：`hold`（占用的 id，占了键才有）、`reserved`、`released`。过期的预留归不归已提交的事实，`wow.reservation` 确认与释放哪些，都只凭它定，而传输段可以丢。键常是邮箱或用户名，日志又[不擦除](10-data-access.md)，所以一进框架就把范围（类型、租户、命名空间）与键一起取 SHA-256，日志与预留里都没有原文；这是假名化，不是匿名化。存储不解读这一栏：读不懂的，只停放那一个聚合，过期的预留也不放给别人。

- 没取：放在传输段（原来的做法）；存原文，写进去就去不掉；加秘密的盐，丢了盐就判不出重复，盐也永远不能换
- 守住：`KernelReservedKeyTextTest` `PostgresReservedKeyTextTest` `MongoReservedKeyTextTest`
- 来历：D50 D225 #10479

## 5. 状态事件

`StateEventRecord` 是提交加提交后状态，订阅与发布皆以此为单位；线上 JSON 中 `accessEpoch` 紧随 `accessVersion`（缺省 `0`）。它位于 `wow-spi`，后端不依赖运行时；状态提交时序列化一次，Kafka 与 ClickHouse 照文本写出，用得着树的才解析。事件的存储位置不等于它在 `events` 里的次序时（同一提交里前面的事件已退役）多带 `index`（从 0 起），别的上下文据此派生的请求 ID 与退役前一致。

### 发布的是提交连同提交后的状态

别的上下文拿到一条记录就看得懂，不必回查上游或先收齐历史。事件发布前升到当前修订号；事件体与状态是嵌入的 JSON 对象，下游按路径取值。代价是每条都带状态；太大的聚合用 `@AggregateRoot(publishState = false)` 关掉。它写进 Manifest，读的一方启动时就知道：处理函数要状态而上游不带，拒绝启动。

- 没取：只发事件，读的一方得回查上游或自己回放；由发布方的运行时配置决定带不带状态，从契约里看不出来；载荷写成转义的字符串
- 守住：`EnvelopeCodecTest` `PublishedSinksTest`
- 来历：D58、D140、D156

## 8. 信封与节点间的消息

**Kafka 信封** `Envelope` 包着三种消息：状态事件、命令、回执。下游按 `id` 去重，至少收到一次。格式、种类与类型在头里再写一遍，不解析值就能筛。Wow 写的每条都带这些头，并以聚合引用为键：以后的版本写的、这个节点读不懂的，凭它们只停放那一个聚合，不停整个分区。

**回执**以触发它的聚合为键，放进命令 `replyTo`（`{context, subscription, ref, version, partition, committed}`）的 `partition`（发起方日志所分，加分区不挪），载荷必带显式 `outcome`（`committed` 或 `rejected`，缺省或未知按格式错停放，不猜形状），并带命令的 `sourceAppendId`。缺或为负则读不懂，无该分区停放命令，比日志少拒启。

**等待信号** `WaitSignal` 带着一跳的 `CommandResult`，直接发给发起的节点。按等待、跳、命令和来源去重：一次等待里会有几条派生的命令到达同一跳，少比一样就会丢掉一个。

**转发的答复**里，`refused` 恒表示未执行，发送方才敢就地执行（[02](02-routing-and-leases.md)），新拒绝码亦然。内部端口答 401、403、404 同理，已执行绝不如此答。读不懂算结果不明。

### 状态事件放进日志分给聚合的分区，记录自己写明

按键的哈希放，主题一加分区，一些聚合后来的记录就落进新分区，由别的节点先处理，先后乱了。所以发布方照日志的 `Partitioner` 指定分区，与命令主题一样；头 `wow-partitions` 写明日志有几个分区，读的一方凭它认位置，没有这个头的记录停放。主题可以加分区，聚合不搬家，新加的空着，不多出并行；但总数仍须是整除 4,096 的 2 的幂，否则订阅停着不读。分区比日志少，发布的节点拒绝启动。命令主题不能加。

- 没取：文档写明先停发布、读完再加分区，但 Kafka 谁都能加，Wow 只能告警；由读的一方按版本等齐，要跨节点记每个聚合读到哪版，每条多一次存储往返
- 守住：`TopicGrowthOrderTest` `TopicPlacementTest`
- 来历：D480、#6783

## 9. 格式版本与演进

读到不认识的格式号就拒绝，绝不当成自己的去读；哪种 `ddl` 都一样，别的节点后来才登记的表，也先核对再读。守 `StoreTck`。领域事件的演进是用户的事，用修订号与升级函数（[01](01-events-and-schedules.md)）；这里说的是 Wow 自己的结构：

- **同一格式只加可省成员**：旧读者忽略、新读者定缺省义；有默认值不写 `null`。删改分两小版本：先会读、后才写。命令体（含 `DeleteAggregate`、`SetSchedule` 等系统命令）旧节点拒绝未知成员（[§6](08-json.md#6-json)），新成员须可空默认 `null`、标 `@JsonInclude(NON_NULL)`（端口上连未知 `null` 也拒），全量升级后才写值。
- **枚举加新值，看是哪一类**。结果的状态、阶段与函数种类，不认识的读作 `UNKNOWN`，绝不当成功或业务拒绝：状态不认识，Saga、定时器、作业与命令主题的接收端按“结果不明”带原请求 ID 重试，答给调用方的（HTTP、进程内与两种客户端）也是 `wow.command.unknown`；阶段不认识，就丢掉这一跳，等的人超时。没有 `UNKNOWN` 可退的（定时规则的种类、`Misfire`、`TimerStatus`），先读后写。`Recoverable` 与 `SnapshotFill` 在 10.x 里不加值。
- **契约是 JSON，不是 Kotlin 的构造函数**：公开的线上与存储类型是普通类，构造函数标 `@InternalWowApi`，经工厂创建，加字段才不改公开的签名。`data class` 的 `copy` 与 `componentN` 会变，只留给字段就是身份的几个，如 `AggregateRef`、`Scope`。守 `SurfaceRulesTest`。只在节点间用、标了 `@InternalWowApi` 的（`ForwardCommand`、`ClusterMembers`、`CallWire` 等）没有公开的签名，可以是 `data class`。
- **启动与激活核对版本**：先查租约活成员、加入后再核：跨主版本或次版本差过一即拒绝并点名，预发布按自身次版本算，缺或不可读仅告警。版本取 `META-INF/wow/version.properties`，运行中不停。守 `VersionSkewTest`。
- **形状由冻结样本守**：各后端的 `*FrozenShapeGuardTest`、`KafkaFrozenWireGuardTest` 与 `FrozenWireShapesGuardTest`。10.0.0 前格式号恒为 1，改动就地改并同步重写样本，不留旧形状代码，候选版数据从空库重建。发布后按[准则](principles.md)第十条只增不改。

### 节点间的协议不作公开接口冻结，只保证相邻次版本互通

节点间协议只需滚动升级时新旧互通：`10.N` 与 `10.N+1` 可同跑、相邻次版本服务可互调，一次升一个次版本，差更远启动拒绝。内部路由与 `Wow-` 请求头在 10.x 只增不删；不认识的 `Wow-` 头，内部端口忽略、公开端口拒绝。`Partitioner`、`Hrw` 等各节点须同算的函数也是协议一部分。不兼容变化留待下个主版本迁移，运行时只读当前格式。

- 没取：当公开接口冻结，10.x 里要改它的事（如分区在线分裂）就做不成；不作承诺，滚动升级就没有了
- 守住：`NodeWireCompatibilityTest` `InternalWireCompatibilityTest` `UnknownStatusCompatibilityTest` `VersionSkewTest`
- 来历：D22、D48、D59、D574、#8637、#10495
