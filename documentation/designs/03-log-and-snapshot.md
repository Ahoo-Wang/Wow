# 03 日志与快照

事件日志给什么保证，快照怎样跟着它。PostgreSQL 与 MongoDB 各自怎样做到这些保证，在[日志的两种存储](03-stores.md)；格式怎么变，在 [08](08-data-protocols.md)。

## 1. 日志的合同

每个上下文一份日志（`EventLog`），事实只写在这里。细则在 KDoc，`EventLogSpec` 对每个后端检查。动它前先明白六条：

- **一次追加写一条流**：一个命令的全部事件，连同它占了、放了的键与传输段，要么全在，要么全无。版本从 1 起，每次恰好加一；创建撞上已有的聚合，就是第 1 版的冲突。
- **两个唯一键**：（聚合，版本）与（租户，请求 ID），都只在一个聚合类型之内；MongoDB 的后一个还只管一个分区（[为什么](03-stores.md)）。两个写者抢同一版、同一请求来了两次，都由它们判。
- **位置是（分区，序号）**，序号的先后就是读到的先后。`tail` 接着一个位置往后读，不漏已提交的，也不越过还可能提交的序号；同一位置再读一遍，读到的一样。订阅的检查点全靠这一条。提交时间、自增 ID、分布式 ID 都当不了位置：先分到的可能后提交，往后读就永远漏掉它。
- **说不准就答 `Unknown`**，由内核去读那个版本来定，不猜成败。确知什么也没写下，才答 `Unwritable`。
- **`head` 与 `frontier` 不是一回事**：前者是最后一条提交，它前面可能还有序号没写成；后者之下再也不会有提交。要分开“已有的”与“以后的”（如订阅从末尾开始），只能用后者。
- **没有改写与删除**。只改由事实算出的访问属性（[10](10-data-access.md)）。`voidRequest` 只占请求键以拦迟到追加，用于过期预留键（[01](01-programming-model.md)）和无 ID 创建拒收（[02](02-write-path.md)）。

### 日志的合同没有可选的部分

后端要么全做到，要么不是日志后端。能力有别，上层就得处处探问，用户到运行时才见缺口。带默认实现的方法也不是可选项：重写 `appendAll`、`readTail`、`heads` 只为省往返；请求键窄于类型的另须按聚合实现 `findByRequestId`。故 Elasticsearch 只存快照与检索用事件副本；Redis 不做后端，自写须过 `StoreTck`。

- 没取：统一的接口，各后端做到多少算多少（9.x），差别藏在里面；拿 Elasticsearch 或 Redis 作日志
- 守住：`EventLogSpec` `StoreTck`
- 来历：D12、D13

### 追加抛了错，什么也没说

确知的由日志作为值返回；抛错一律当 `Unknown`，内核读该版仍空则答“结果不明”且不放唯一键，放键只凭返回值。代价：存储不可达仍抛错的后端，调用方见“结果不明”而非 `wow.storage.unavailable`；答 `Unwritable` 才准。

- 没取：抛错就是没写成，内核当场放键。写成之后才抛的后端，事实还在，它的唯一键却给了别人，没有一处看得出来
- 守住：`LogRulesTest` `KernelThrownAppendTest` `EventLogBatchCases` `KernelClusterTest`
- 来历：#10880

### 追加总要核对前一版在日志里，不靠唯一键，也不靠租约

唯一键拦得住争写同版（[00](00-architecture.md)），拦不住空号：若状态比日志新（旧备份恢复、副本丢尾），不核对就会在 v 后写入 v+2 令历史断档。故 PostgreSQL 在追加语句内校对当前版为前一版，MongoDB 记各聚合上一条、未记则读；不符答 `Conflict`。

- 没取：凭租约换手号省核对。旧主落后已有唯一键挡住，换手号拦不住空号，无租约写入（就地执行、导入 9.x）也没号可带，且 PostgreSQL 核对不多一次往返
- 守住：`EventLogSpec`
- 来历：D249

### 分区数定了就不改，聚合先落到 4,096 个槽位

聚合按上下文、类型、租户与 ID 哈希落入 4,096 槽，再对分区数取余。哈希与槽数是格式的一部分，变则全量重排；故分区数须为 2 的幂且整除 4,096，建日志时定死。日后翻倍时，聚合只留在 p 或移至 p + P，日志不预留字段。为何默认 64 及改法见 [07](07-migration.md)“换分区数”。

- 没取：分区数任选，直接对哈希取余，改一次就全部重排；先留“父分区”与“纪元”两栏，没有代码用，设想的做法后来也不成立
- 守住：`PartitionerTest` `EventLogEntryCases`
- 来历：D28、D240、D246、#10301

## 2. 怎么存，怎么追加

一个聚合类型的日志可以放到另一个存储（`wow.aggregates.[<ctx>.<agg>].log.store`）。每个存储上的日志各有自己的序号，它的检查点、台账、定时器与预留键跟着过去；分区数与租约仍是上下文的。内存后端只供开发与测试。

### 能另放的是整个类型，一个类型的日志不按分区拆到几个库

PostgreSQL 的请求键在整个类型里唯一，靠的是一个类型只在一个库里；预留键也是，检查点、台账与定时器都跟着日志。一个库写得了多少，见 [07](07-migration.md)；不够时怎么办，见文档站 [PostgreSQL](../docs/zh/operate/postgresql.md) 的“多个数据库”。MongoDB 的分片集群不在此列：对 Wow 它仍是一个库，按分区散开日志的是它自己（[03](03-stores.md)）。

- 没取：在 PostgreSQL 上另记哪个分区在哪个库。写入、尾随与上面几样都要跟着它走，请求键与预留键要跨库判重
- 来历：#8882

### 日志与快照都按聚合类型分表，分区与序号仍按上下文

这样查询、索引、授权、备份与 CDC 都能只对一个类型。混在一张表里，PostgreSQL 不保证先筛类型再转换字段，按数字查一种聚合，会在另一种的行上报错。分区、序号、租约与检查点仍是一个上下文一份：读分区时按序号归并各表，表从登记表里找全，不靠节点认识哪些类型。代价：同一个请求 ID 用到另一个类型上认不出，会再提交一次，算调用方误用。

- 没取：一个上下文一张表；每个类型各有分区，租约、检查点与命令主题都随类型的数目翻倍
- 守住：`EventLogEntryCases` `KernelRequestLookupTest` `SnapshotStoreSpec` `PostgresFrozenShapeGuardTest` `MongoFrozenShapeGuardTest`
- 来历：D161、D162

### 追加一律排队成组，空闲时也不由调用方直接提交

每分区一条车道、仅一组在途：空闲即刻提交已排队的，不等凑批；忙时成组带上，多分区并成一次调用以摊薄固定开销。成组只省往返，各流结局独立，同聚合多条按前缀提交。全后端如此无开关，代价是低并发略慢几个百分点。

- 没取：车道空闲时由调用方自己提交，有并发才排队。成对量过，PostgreSQL 上一个场景的饱和吞吐只剩 0.697 倍
- 守住：`PartitionAppendQueueTest` `PartitionAppendQueueMergeTest` `EventLogBatchCases`（只守成组，不守“没有直接提交”）
- 来历：D248、D275、D280、D309

## 3. 快照

快照（`SnapshotRecord`）是一个聚合最新的已提交状态，加上版本、归属、删除标记、首末两次提交的时间与操作人、访问属性。两个用处：加载状态时从它加日志尾部算起；作默认的读模型，不写投影就能按字段查。

- **它是缓存，不是事实。** 内置订阅 `wow.snapshot` 从日志写它，不在追加的事务里。读不到、读不懂、读超时，都改读日志。
- **只有更高的版本才覆盖**，重放、旧属主迟到都不会把它写退。
- **用它之前核对它属于这段历史**：它那一版的提交时间、归属与操作人，要与日志里的相同；不同就是日志恢复到旧备份之后留下的，弃用并重放。命令、订阅、历史状态与等到某一版的读取都这样核对；`wow.snapshot` 遇到同版本不符时就地重写，读最新状态与快照查询本身不逐条核对（#10329）。守 `StaleSnapshotVerificationTest` `StaleSnapshotSubscriptionTest`。
- **访问属性不由少读了事件字段的状态派生**：末条流带着本模型的就照抄，否则空着，策略不放行。守 `PartialSnapshotAccessTest`。
- **换到没用过的存储，分两步**：先把它配成这个类型的查询副本，填完再设成它自己的。一步换过去也会回填，但填完前默认的等待可能等不到。换回以前用过的，或类型退回后又回来，启动时自动换一代重填，填完前查询答 `rebuilding`（[03](03-stores.md)）。

### 快照跟到每个聚合的最新版本，不隔几版写一次

它是默认读模型，命令默认也等它写好才返回：隔几版写既查不到新提交，也让默认等待落空。写放大靠合并压住：排队中的同聚合只写最新版（前几版等待者一并完成），多聚合成批写。只写不查、状态大的可用 `@AggregateRoot(snapshot = false)` 关闭，默认等待退回 `COMMITTED`。

- 没取：按版本间隔写快照（9.x 的 `SnapshotStrategy`），省下写入，换来查询落后几版
- 守住：`SnapshotSubscriptionTest` `SnapshotWritesTest`
- 来历：D4、D69、D195

### 状态修订号或访问模式变了才重建，在原表上就地改写

改演化语义、字段类型或访问模式时升 `stateRevision` 或 `accessRevision`，触发原表就地重建。每个快照存储都实现 `rebuilds`：表控制行以 `(stateRevision, accessSchema, epoch, marks)` 整行 CAS 推进；快照行带 `claim_epoch` 与 `stale_version`，保存后留有 `stale_version` 答 `WrittenPending`，拒绝留重建答 `RefusedPending`。后台按租约扫 `pending`（纯访问变化走状态重算 `Derived | Replay | Skip`），四字段 `SnapshotTag` CAS 改写，起止均无异质成员且 `(epoch, marks)` 未变后收尾。表名不变，查询与 CDC 不断；指纹只判能否当起点，不触发重建。

- 没取：指纹一变就重建；另建新表切换；访问遍历耦合改写快照，或无纪元护栏盲收尾
- 守住：`SnapshotStoreSpec` `SnapshotMaintenanceTest` `SnapshotEpochFenceTest`
- 来历：D172，改 D54

### 少读了事件字段的快照自己写明，只有同样不读的节点接着用

旧节点读不到新事件带默认值的新字段，状态不同，指纹一样。略过的字段就记在指纹后面，发布的状态也一样；类点名放弃的，读快照时去掉。也略过每一个的节点才从它开始，否则读日志。事件读进的类都不读这个名字，就算略过；类说不清读哪些（如 Map），或事件有升级函数，要先略过一次。写下就标过时，由读得全的节点重写；读不全的不盖同版本里略得更少的，访问属性不同也不盖，不收尾，让出租约，隔 1–15 分钟再试。流与数仓到下次提交前仍旧。

- 没取：事件一变就弃用全部快照，可加带默认值的字段本来就兼容；旧节点不写快照，默认的等待会落空，新建的聚合也查不到
- 守住：`IncompleteSnapshotRebuildTest` `LeftOutFieldSnapshotTest` `ReadFieldsTest`
- 来历：#10399

### 状态指纹由类算出，连多态值的子类型一起

指纹问 Jackson 会怎样写这个状态，不看 schema：10.x 里 schema 还会改，改一次就作废一批快照；导入 9.x 也无 Manifest。对象、枚举与子类型都不写类名；多态值与自带类型 ID 的具体类，写明 ID 位置、属性及各类 ID 与结构，不看列出顺序。值类与引用子类写作所指之值；容器子类写明键与元素。未列子类型的只写基类。算法在 10.x 内不变；只是安全网，不代修订号，不触重建。

- 没取：由 schema 算；把生成器找子类型的代码搬进 `:spi` 共用，它要按声明顺序并管拒绝，改由测试核对一致
- 守住：`StateJsonTest` `StateShapePolymorphicTest` `StateShapePropertyTest` `StateShapeValueClassTest` `StateShapeContainerSubclassTest` `StateShapeConcreteSubtypeTest` `SubtypeFieldSnapshotTest` `StateFingerprintParityTest`
- 来历：#10489 #11157 #11050 #11249

### 快照对不上而重放时，在后台重写这一份

指纹或略过字段对不上，加载与历史读取（含重放超限）就交出聚合进有界队列，满则丢、下次再交；仅在持有 `<context>#model` 成员资格（`membership.held`）时运行，改写前重读表确认归属并以 `SnapshotTag` CAS 写回（运维按聚合重建同理）。先写查询副本再写自身快照，中途失败下次重来；日志吃紧让路，记作 `*` 的不写。类型声明了访问属性的，读最新状态遇它也在上限内重放，按现算的属性判，不信它存的。

- 没取：每聚合只重写一次（滚动升级旧节点会留下）；只写读全字段的状态（类搬走仍每次重放）
- 守住：`DiscardedSnapshotTest` `SnapshotRefreshesTest` `QuietSnapshotRefreshTest` `KernelStateReadsUnfittingAccessTest`
- 来历：#10332

### 一个聚合类型只有一份快照存储，检索用的副本另外点名

命令与状态读取只认类型自己的那一份（`wow.snapshot.store`，可按类型换）。`query.snapshot.store` 指向别处时，那里由它自己的订阅写一份副本，只供查询，坏了不碍命令。默认的等待不等副本；要查到刚写的，就等 `queryable`。Elasticsearch 也可作唯一的那份：命令按 ID 读，读不到就重放日志。

- 没取：一个类型列几个存储，再指定主存储（做过，已删）。只有检索副本用得着，却要人人多学几个键
- 守住：`QuerySnapshotCopyTest` `QueryableWaitTest` `HostStoresTest`
- 来历：D423

### 快照表被删就停用，由人抬高 `generation` 才重建

存储在第一次认领时建表并留下记录，此后不再建。记录在、表不在，就是被人删了：记上 `removed`，不再读写，查询答 `wow.query.dataset-unavailable`，命令从日志重放。要重建，抬高 `snapshot.generation`（查询副本是 `query.snapshot.generation`），从头回填。`ddl: none` 下查询同样拒绝，只是不写记录；没有记录的才答空；重建要先停节点、自己建表。PostgreSQL 上存储有表、`query-data-source` 看不见，也拒绝。

- 没取：缺表就自动补建，空表会把有的答成没有；每次读写前先查，健康的表也多跑一趟（只有 `none` 的 MongoDB 查询这样：语句不报缺，也没有维护去找）
- 守住：`SnapshotStoreSpec` `SnapshotRemovedTableTest` `PostgresSnapshotTableRemovedTest` `RemovedSnapshotTableSpec` `PostgresUnseenTableTest`
- 来历：D497、#7276、#7285、#10345

## 4. 历史状态

某一版、某个时刻的状态和逐次追溯，都从日志重放；快照不晚于所求的那一点时，从它开始，只读其后的尾部。按时刻读，停在第一条晚于它的提交，不按提交时间重排；从快照开始时，只看快照那一版的时间。提交时间须随版本递增：换属主时时钟往回跳，答案会差出那一段。历史断档就报错，不当作没有那一版（守 `BrokenHistoryTest`），答 `wow.aggregate.history-incomplete`。每次重放的条数有上限（`wow.query.state.max-replay`），占的是查询的名额，不挤命令的连接。
