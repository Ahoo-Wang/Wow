# 03 快照与历史状态

接着[日志与快照](03-log-and-snapshot.md)写：快照怎样跟着日志重建与维护（§3），以及怎样按版本或时刻重放历史状态（§4）。事件日志的合同在[日志与快照](03-log-and-snapshot.md)，PostgreSQL 与 MongoDB 各自怎样实现在[日志的两种存储](03-stores.md)。

## 3. 快照

快照（`SnapshotRecord`）是一个聚合最新的已提交状态，加上版本、归属、删除标记、首末两次提交的时间与操作人、访问属性。两个用处：加载状态时从它加日志尾部算起；作默认的读模型，不写投影就能按字段查。

- **它是缓存，不是事实。** 内置订阅 `wow.snapshot` 从日志写它，不在追加的事务里。读不到、读不懂、读超时，都改读日志。
- **只有更高的版本才覆盖**，重放、旧属主迟到都不会把它写退；唯一例外是经 `stale_version` 与四字段标签守卫的 `SnapshotRebuildStore.retract`：重建把超前于已恢复日志的行退回到日志版本（仍保留 `stale_version`，待二次重放确认后再清除），日志无此聚合流时不自动删行而停放进台账，仅运维重试调用 `retract(null)` 删除并复读日志。
- **用它之前核对它属于这段历史**：它那一版的提交时间、归属与操作人，要与日志里的相同；不同或超前就是日志恢复到旧备份后留下的，弃用重放，并通过 `SnapshotRejected`（`wow.snapshot.rejections`，带存储、类型与原因）报出。命令、订阅、历史状态与等到某一版的读取都核对；与日志不同库的快照存储上，不带最低版本的最新状态读取与纯访问重建重算（`rederived`）也先核对日志，同库不增额外开销。快照查询不逐条核对；恢复日志时删表并抬代数是必做的步骤，启动时的核对只是漏做时的安全网：Elasticsearch 核对最新一条、独立 PostgreSQL/MongoDB 在空日志有行时拒启（先提示核对日志存储的配置），其余由 `SnapshotAudit` 启动后后台按 `committedAfter` 扫一次（无法连上的 Elasticsearch 也交给它重试），从日志最新提交之前 60 秒扫起，因为提交时间在尝试开始时就读，先开始的可能后追加；审计完前查询标 `unknown`，检出不符后标过时并改表为 `rebuilding` 由重建退回或停放；待机节点还没核对过，与日志不同库的一律标 `unknown`。已知边界：审计进度只在内存，不往 `wow_checkpoint` 加键，恢复后收了新提交、审计没跑完就停，或另一节点在新提交之后才启动，都不再找窗口内的行（命令与独立存储上的状态读取碰到仍会核对修复）；依赖提交时间，超过 60 秒的尝试、`@OccurredAt` 与时钟偏差仍可漏检；两套部署不可共用同一快照存储。守 `StaleSnapshotVerificationTest` `StaleSnapshotStateReadsTest` `StaleSnapshotRefreshesTest` `StaleSnapshotRejectionReportingTest` `SnapshotRetractRebuildTest` `SnapshotAuditTest` `RestoredSnapshotStoreTest` `PostgresRestoredLogHostTest` `MongoRestoredLogHostTest`。
- **访问属性不由少读了事件字段的状态派生**：末条流带着本模型的就照抄，否则空着，策略不放行。守 `PartialSnapshotAccessTest`。
- **换到没用过的存储，分两步**：先把它配成这个类型的查询副本，填完再设成它自己的。一步换过去也会回填，但填完前默认的等待可能等不到。换回以前用过的，或类型退回后又回来，启动时自动换一代重填，填完前查询答 `rebuilding`（见[谁在写哪张快照表，记在检查点里](#谁在写哪张快照表记在检查点里)）。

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

旧节点读不到新事件带默认值的新字段，状态不同，指纹一样。略过的字段记在指纹后，发布的也是；类点名放弃的，读时去掉。也略过每个的节点才从它开始，否则读日志。类不读这名就算略过；类说不清（如 Map）或事件有升级函数，要先略过一次。写下就标过时，由读得全的节点重写；读不全的，访问属性不同也不盖同版本里略得更少的，不收尾，让出租约，隔 1–15 分钟再试；`leftAlone()` 与 `wow.snapshot.incomplete` 报出，到 15 分钟 `maintenance` 为 `DEGRADED`。

- 没取：事件一变就弃用快照，可加默认值字段本就兼容；旧节点不写快照，默认等待落空，新聚合查不到
- 守住：`IncompleteSnapshotRebuildTest` `LeftOutFieldSnapshotTest` `ReadFieldsTest` `MaintenanceHealthTest` `IncompleteSnapshotMetricsTest`
- 来历：#10399

### 状态指纹由类算出，连多态值的子类型一起

指纹问 Jackson 会怎样写这个状态，不看 schema：10.x 里 schema 还会改，改一次就作废一批快照；导入 9.x 也无 Manifest。对象、枚举与子类型都不写类名；多态值与自带类型 ID 的具体类，写明 ID 位置、属性及各类 ID 与结构，不看列出顺序。值类与引用子类写作所指之值；容器子类写明键与元素。未列子类型的只写基类。算法在 10.x 内不变；只是安全网，不代修订号，不触重建。

- 没取：由 schema 算；把生成器找子类型的代码搬进 `:spi` 共用，它要按声明顺序并管拒绝，改由测试核对一致
- 守住：`StateJsonTest` `StateShapePolymorphicTest` `StateShapePropertyTest` `StateShapeValueClassTest` `StateShapeContainerSubclassTest` `StateShapeConcreteSubtypeTest` `SubtypeFieldSnapshotTest` `StateFingerprintParityTest`
- 来历：#10489 #11157 #11050 #11249

### 快照对不上而重放时，在后台重写这一份

指纹、略过字段、解码失败或与日志分叉对不上，加载与历史读取（含重放超限）就交出聚合进有界队列，满则丢、下次再交；持 `<context>#model` 成员资格（`membership.held`）时重读表确认归属并以 `SnapshotTag` CAS 写回（运维按聚合重建同理；重放后仍解不出则记标签防风暴）。超前于日志末尾的不重放，标过时并标表重建，由 `SnapshotRebuildLoop` 经 `retract` 退回再确认。先写查询副本再写自身，失败重来；日志吃紧让路，记 `*` 的不写。声明了访问属性的，最新读取遇它也在上限内重放重算。

- 没取：每聚合只写一次（滚动升级旧节点会留下）；只写全字段（类搬走仍每次重放）
- 守住：`DiscardedSnapshotTest` `SnapshotRefreshesTest` `StaleSnapshotRefreshesTest` `QuietSnapshotRefreshTest` `KernelStateReadsUnfittingAccessTest`
- 来历：#10332

### 一个聚合类型只有一份快照存储，检索用的副本另外点名

命令与状态读取只认类型自己的那一份（`wow.snapshot.store`，可按类型换）。`query.snapshot.store` 指向别处时，那里由它自己的订阅写一份副本，只供查询，坏了不碍命令。默认的等待不等副本；要查到刚写的，就等 `queryable`。Elasticsearch 也可作唯一的那份：命令按 ID 读，读不到就重放日志。

- 没取：一个类型列几个存储，再指定主存储（做过，已删）。只有检索副本用得着，却要人人多学几个键
- 守住：`QuerySnapshotCopyTest` `QueryableWaitTest` `HostStoresTest`
- 来历：D423

### 谁在写哪张快照表，记在检查点里

类型退回又回来、存储换走又换回、落后副本升为默认，订阅都只从当前位点往前走，缺口看不出来。节点加入前在默认日志组的检查点 `snapshot-stores:<context>` 里为每张表每个写者记一个只增计数（奇在写、偶不写），没有该类型的版本也记。不写变写就重填，副本从停处起；另有节点不写此表或该存储订阅未追平，就不标追平。回填按存储取名；首启认现状，由订阅填、还没填完、另有活节点不写的表除外：重填。

- 没取：另建表或记进快照表控制行；无此类型的版本写不到
- 没取：人工抬代数；缺口不报，无从知晓
- 守住：`SnapshotWritersTest` `SnapshotWritersNodeTest` `SnapshotWritersGuardsTest`
- 来历：#10376

### 快照表被删就停用，由人抬高 `generation` 才重建

存储在第一次认领时建表并留下记录，此后不再建。记录在、表不在，就是被人删了：记上 `removed`，不再读写，查询答 `wow.query.dataset-unavailable`，命令从日志重放。要重建，抬高 `snapshot.generation`（查询副本是 `query.snapshot.generation`），从头回填。`ddl: none` 下查询同样拒绝，只是不写记录；没有记录的才答空；重建要先停节点、自己建表。PostgreSQL 上存储有表、`query-data-source` 看不见，也拒绝。

- 没取：缺表就自动补建，空表会把有的答成没有；每次读写前先查，健康的表也多跑一趟（只有 `none` 的 MongoDB 查询这样：语句不报缺，也没有维护去找）
- 守住：`SnapshotStoreSpec` `SnapshotRemovedTableTest` `PostgresSnapshotTableRemovedTest` `RemovedSnapshotTableSpec` `PostgresUnseenTableTest`
- 来历：D497、#7276、#7285、#10345

## 4. 历史状态

某一版、某个时刻的状态和逐次追溯，都从日志重放；快照不晚于所求的那一点时，从它开始，只读其后的尾部。按时刻读，停在第一条晚于它的提交，不按提交时间重排；从快照开始时，只看快照那一版的时间。提交时间不保证随版本递增：换属主时时钟往回跳，答案会差出那一段。历史断档就报错，不当作没有那一版（守 `BrokenHistoryTest`），答 `wow.aggregate.history-incomplete`。每次重放的条数有上限（`wow.query.state.max-replay`），占的是查询的名额，不挤命令的连接。
