# 08 数据协议

存下的、发出的、节点间传的结构，为什么是这个样子，改它时守什么。JSON 怎么写、怎么读（§6）在 [JSON 与数字](08-json.md)，Sink 写进数仓的表在 [ClickHouse 的表](08-clickhouse-tables.md)。逐个字段与 JSON 样例写在文档站的[线上协议](../docs/zh/reference/protocols.md)，样例由 `ProtocolSamplesTest` 对着代码守；日志在各存储里的栏目今天还没有公开的页面（#10342）。日志与快照怎么存见 [03](03-log-and-snapshot.md)。

| 结构 | 走哪里 | 格式号记在 |
|---|---|---|
| `EventStreamRecord` 与 `Transport`；`SnapshotRecord` | 日志；快照 | 存储自己的格式记录 `wow_format`，一张表一条；Elasticsearch 写在索引的 `_meta` 里 |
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

加一个字段，先定它在哪一层：谁、何时、因何提交的，进事实；只有投递时用得着的，进传输段。命令的 `headers` 会原样进事实，所以准入只收名单上的请求事实，追踪 ID 不放那里。

传输段由运行时编成字节，日志原样存、原样还，从不解读，所以以后加字段不用改后端，守 `EventLogEntryCases`。等待里没有内部地址，原因见 [04](04-contexts-and-waits.md)。发布出去的记录也带着它，但不带占了、放了哪些键。

## 2. 名字

存下与发出的都用模型给的名字，不用类名：类改名、换包，历史照样读得出。模型里的名字也要改时，用 `@Alias` 留下旧名。

- **命令与事件的类型名**是 `上下文.聚合.名字`，Manifest 里只写最后一段；Wow 自己的以 `wow.` 开头。Saga 派生请求 ID 同样用命令的稳定名（首个 `@Alias`，无则当前名，或系统名）与事件在存下流里的位置，不用 JVM 类名。
- **聚合引用**写成文本是 `上下文.聚合/租户/ID`，各段里的分隔符与 `%` 转义，两个引用不会是同一段文本。算分区用的键不转义，是另一段文本，不能互相代替。
- **提交**的标识是 `引用@版本`，下游按它去重。一次提交里的事件没有自己的 ID；要指到某一个，用提交加它的序号：进程内从 0 数，ClickHouse 的 `event_index` 从 1 数。
- **表、集合与 Elasticsearch 的索引**名为 `<种类>__<上下文>__<聚合>`，超过 63 个字符就截短，加哈希。上下文与聚合怎么折成名字，只有 `NameRules.storagePart` 一处：转小写，别的字符换成 `_`。两个相邻的分隔符、折叠后同名的聚合都拒绝，所以 `__` 只会是连接符，两个聚合不会落进同一张表。PostgreSQL 的索引与约束同表名撞得上，也用 `__` 接后缀，截短时后缀保持完整。守 `StorageNamesTest`。

## 3. 命令

走命令主题的与转发给属主的，是同一个形状 `CommandWire`。

- 等待计划只留在发起的节点，命令只带没走完的那几跳，放在传输段里。
- `caller` 给收的一方判策略与授权用（[安全](10-security.md)），从不进日志。

### 同一个请求 ID 是不是重试，只比聚合与命令类型名

请求 ID 只在同一租户、同一聚合类型里比，到了别处就是另一个请求。再来时，命令类型或聚合换了，就拒绝（`wow.command.request-id-reused`），MongoDB 只认得出同一分区里的聚合；都没变，就当重试，答第一次的结果，哪怕命令体不同。碰不到第一次那个聚合的，只答“不存在”。所以一次业务请求一个 ID，是调用方的契约。没给 ID 的创建与转换过的命令另有办法（[02](02-write-path.md)）。

- 没取：存命令体的哈希来比。命令体在写路径上不必序列化，为它每条命令多做一次序列化与哈希：内核一条约 3.5 µs，写事件的 JSON 加算哈希就占 2.9 µs，没有分开量。命令加一个字段，部署前后哈希就不同，重试被误判成换了用途
- 守住：`KernelRequestReuseTest` `KernelRecentRequestsTest`
- 来历：D46、D55、D561、#8545

## 4. 事件流

- **`scope` 是这次提交之后聚合归谁**，不是发命令的人：投影、授权与快照直接读它，不必回放。只有 `OwnerTransferred` 与 `SpaceTransferred` 会改它，内置的转移命令和领域自己的决定都可以产出这两个事件。守 `KernelScopeTest`。
- **`operator` 是在谁名下提交的**，审计以它为准：主体的 ID、他自己的租户、是不是到别处行事（`actedElsewhere`）。派生、补偿与定时的命令继承根命令的操作人；没有人发起的，写 `system:<组件>`。
- **`causation` 是因何提交**：`correlationId` 是整条链的根命令，`causationId` 是直接的上游，对 Saga 派生的命令就是它处理的那次提交。调用方直接发来的没有这一栏，它自己就是根。等待链按根命令关联。
- **定时、删除与转移也是事件**：与领域事件同一次提交；定时器的存储、`deleted` 标记与快照里的定时都由它们推出，可以重建（[01](01-events-and-schedules.md)）。
- **`access`、`access_as_of` 与 `access_as_of_epoch`**：事件流上的当前访问属性，连同它对应的版本与认领纪元（普通 `Int`，`0` 表示无认领，认领从 `1` 起单调递增）。快照行对应保存 `claim_epoch` 与 `stale_version`。
- **框架自己要记的少数几样写在 `headers` 里**，以 `wow.` 开头，不另开栏：随拒绝一起提交的拒绝、声明了发生时间的提交实际写入的时间、转换之前的命令，以及转换出的创建的 ID 是不是准入取的（`wow.transformed-assigned`，没有就是转换器指明的）。调用方不能写这些名字。
- **预留不在日志里**，是 `wow_reservation__…` 的 `reservation` 一栏里的一段文本，只有 `:spi` 读写（`ReservationRow`）：`conf` 是按哪次提交归谁（`tenantId` `id` `version`），`holds` 是还没确认的占用（`id` `tenantId` `aggregateId` `requestId` `drawn` `version` `expiresAt`）。空的不写，不认识的成员原样留着；存储只比文本，所以 PostgreSQL 用 `text`，不用会改写它的 `jsonb`。

### 预留键是提交的事实，只存摘要

一次提交占了、放了哪些键，写在事件流的 `key_changes` 里：`hold`（占用的 id，占了键才有）、`reserved`、`released`。过期的预留归不归已提交的事实，`wow.reservation` 确认与释放哪些，都只凭它定，而传输段可以丢。键常是邮箱或用户名，日志又[不擦除](10-data-access.md)，所以一进框架就把范围（类型、租户、命名空间）与键一起取 SHA-256，日志与预留里都没有原文；这是假名化，不是匿名化。存储不解读这一栏：读不懂的，只停放那一个聚合，过期的预留也不放给别人。

- 没取：放在传输段（原来的做法）；存原文，写进去就去不掉；加秘密的盐，丢了盐就判不出重复，盐也永远不能换
- 守住：`KernelReservedKeyTextTest` `PostgresReservedKeyTextTest` `MongoReservedKeyTextTest`
- 来历：D50 D225 #10479

## 5. 状态事件

`StateEventRecord` 是一次提交加上提交之后的状态，订阅与发布都以它为单位。线上 JSON 中 `accessEpoch` 紧跟在 `accessVersion` 之后（旧样本缺省读作 `0`）。它放在 `wow-spi`，因为写它读它的后端不能依赖运行时。状态在提交时序列化一次，Kafka 与 ClickHouse 照那段文本写出，用得着树的才解析。

### 发布的是提交连同提交后的状态

别的上下文拿到一条记录就看得懂，不必回头请求上游，也不必先收齐历史。事件发布前升到当前修订号；事件体与状态是嵌入的 JSON 对象，下游按路径取值。代价是每条记录都带一份状态；状态太大的聚合用 `@AggregateRoot(publishState = false)` 关掉。它写进 Manifest，所以读的一方启动时就知道：处理函数要状态而上游不带，拒绝启动。

- 没取：只发事件，读的一方得回查上游或自己回放；由发布方的运行时配置决定带不带状态，从契约里看不出来；载荷写成转义的字符串
- 守住：`EnvelopeCodecTest` `PublishedSinksTest`
- 来历：D58、D140、D156

## 7. 命令结果

内核的结局只在进程内用。对外只有一个结构 `CommandResult`，说的是等待链上的一跳；两种客户端也用它。哪种结局对应哪个状态，见[线上协议](../docs/zh/reference/protocols.md)。

### 拒绝与失败答 problem+json，整个结果嵌在 `result` 下

通用的 HTTP 工具认得 RFC 9457；Wow 的客户端从 `result` 读出与成功时相同的结构。拒绝要带给程序看的数据，放在 `extensions`，写成同名的扩展成员，客户端不必去拆 `detail` 里的文字；与 problem 自己的成员重名的不写，并告警一次。

- 没取：把结果的字段摊平在 problem 里，`status` 与 RFC 9457 的整数状态码撞名
- 守住：`ProblemTest` `TypeScriptProblemMembersTest`
- 来历：D60、D101、D211

## 8. 信封与节点间的消息

**Kafka 信封** `Envelope` 包着三种消息：状态事件、命令、回执。下游按 `id` 去重，至少收到一次。格式、种类与类型在头里再写一遍，不解析值就能筛。Wow 写的每条都带这些头，并以聚合引用为键：以后的版本写的、这个节点读不懂的，凭它们只停放那一个聚合，不停整个分区。回执以 Saga 处理的那次提交所属的聚合为键，那个聚合引出的回执因此有先后。

**等待信号** `WaitSignal` 带着一跳的 `CommandResult`，直接发给发起的节点。按等待、跳、命令和来源去重：一次等待里会有几条派生的命令到达同一跳，少比一样就会丢掉一个。

**转发的答复**里，`refused` 永远表示没有执行，发送方凭它才敢就地执行（[02](02-routing-and-leases.md)）；以后新加的拒绝码也必须是这个意思。内部端口对转发答 401、403、404 时，发送方也当作没有执行，所以执行过的绝不能这样答。读不懂的答复算结果不明。

### 状态事件放进日志分给聚合的分区，记录自己写明

按键的哈希放，主题一加分区，一些聚合后来的记录就落进新分区，由别的节点先处理，先后乱了。所以发布方照日志的 `Partitioner` 指定分区，与命令主题一样；头 `wow-partitions` 写明日志有几个分区，读的一方凭它认位置，没有这个头的记录停放。主题可以加分区，聚合不搬家，新加的空着，不多出并行；但总数仍须是整除 4,096 的 2 的幂，否则订阅停着不读。分区比日志少，发布的节点拒绝启动。命令主题不能加。

- 没取：文档写明先停发布、读完再加分区，但 Kafka 谁都能加，Wow 只能告警；由读的一方按版本等齐，要跨节点记下每个聚合读到哪一版，每条记录多一次存储往返
- 守住：`TopicGrowthOrderTest` `TopicPlacementTest`
- 来历：D480、#6783

## 9. 格式版本与演进

读到不认识的格式号就拒绝，绝不当成自己的去读；哪种 `ddl` 都一样，别的节点后来才登记的表，也先核对再读。守 `StoreTck`。领域事件的演进是用户的事，用修订号与升级函数（[01](01-events-and-schedules.md)）；这里说的是 Wow 自己的结构：

- **同一格式里只加可省的成员**：旧的读者忽略它，新的读者说清它缺失时是什么意思；有默认值的成员不写成 `null`。删掉或改变含义分两个次版本：先让节点都会读，下一个次版本才写。命令体例外，`DeleteAggregate`、`SetSchedule` 等系统命令也在内：旧节点拒绝不认识的成员（[§6](08-json.md#6-json)），所以新成员只能可空、默认 `null`，节点都升级了才写值。还要标 `@JsonInclude(NON_NULL)`，没设就不写出：Kotlin 客户端与 Saga 的同步调用走的是端口，那里连 `null` 也拒绝。
- **枚举加新值，看是哪一类**。结果的状态、阶段与函数种类，不认识的读作 `UNKNOWN`，绝不当成功或业务拒绝：状态不认识，Saga、定时器、作业与命令主题的接收端按“结果不明”带原请求 ID 重试，答给调用方的（HTTP、进程内与两种客户端）也是 `wow.command.unknown`；阶段不认识，就丢掉这一跳，等的人超时。没有 `UNKNOWN` 可退的（定时规则的种类、`Misfire`、`TimerStatus`），先读后写。`Recoverable` 与 `SnapshotFill` 在 10.x 里不加值。
- **契约是 JSON，不是 Kotlin 的构造函数**：公开的线上与存储类型是普通类，构造函数标 `@InternalWowApi`，经工厂创建，加字段才不改公开的签名。`data class` 的 `copy` 与 `componentN` 会变，只留给字段就是身份的几个，如 `AggregateRef`、`Scope`。守 `SurfaceRulesTest`。只在节点间用、标了 `@InternalWowApi` 的（`ForwardCommand`、`ClusterMembers`、`CallWire` 等）没有公开的签名，可以是 `data class`。
- **启动与激活核对版本**：先查租约活成员、加入后再核：跨主版本或次版本差过一即拒绝并点名，预发布按自身次版本算，缺或不可读仅告警。版本取 `META-INF/wow/version.properties`，运行中不停。守 `VersionSkewTest`。
- **形状由冻结样本守**：各后端的 `*FrozenShapeGuardTest`、`KafkaFrozenWireGuardTest` 与 `FrozenWireShapesGuardTest`。10.0.0 发布前，格式号一直是 1，要改就就地改，在同一个 PR 里重写样本，不转换，也不为旧形状留代码；候选版存下的数据不延续，从空库开始。发布以后按[准则](principles.md)第十条，样本只增不改。

### 节点间的协议不作公开接口冻结，只保证相邻次版本互通

节点间协议只需滚动升级时新旧互通：`10.N` 与 `10.N+1` 可同跑、相邻次版本服务可互调，一次升一个次版本，差更远启动拒绝。内部路由与 `Wow-` 请求头在 10.x 只增不删；不认识的 `Wow-` 头，内部端口忽略、公开端口拒绝。`Partitioner`、`Hrw` 等各节点须同算的函数也是协议一部分。不兼容变化留待下个主版本迁移，运行时只读当前格式。

- 没取：当公开接口冻结，10.x 里要改它的事（如分区在线分裂）就做不成；不作承诺，滚动升级就没有了
- 守住：`NodeWireCompatibilityTest` `InternalWireCompatibilityTest` `UnknownStatusCompatibilityTest` `VersionSkewTest`
- 来历：D22、D48、D59、D574、#8637、#10495
