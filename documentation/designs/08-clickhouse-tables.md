# 08 ClickHouse 的表

ClickHouse 的 Sink 把发布的状态事件写成哪几张表，为什么这样分。每张表的列、怎么部署与重建，写在文档站的 [ClickHouse](../docs/zh/operate/clickhouse.md)，那里的 DDL 由 `PublishedDdlTest` 对着代码守。Sink 怎么跑见 [04](04-sinks.md)，这些表怎么被查见 [11](11-datasets-and-platform.md)，查的时候收哪些 ClickHouse 设置在本页末尾。

## 怎么填

每种聚合一组，全名是 `<上下文>__<聚合>__state` 这样，本页只写末尾的 `_state`。

```text
状态事件 ─插入─▶ _state_events   每次提交一行，留着历史
                  ├─物化视图─▶ _state    每个聚合一行，当前状态 ─视图─▶ _state_flat   只选出带类型的列
                  └─物化视图─▶ _events   每个事件一行
```

- **每张表都由日志推出**，坏了就重填。重放会写出重复的行，由表的引擎按提交的标识合并，合并之前查得到两份，所以查的时候要带 `FINAL`。
- **事件的位置跟着日志走**：`events` 元组存事件在提交里的存储位置 `index`（`StateEventPayload.index`，从 0 数），`_events_mv` 投影 `toUInt32(event.index + 1) AS event_index`。靠前的事件退役后重放，留下的键不变，`FINAL` 下不移位、不多算；退役事件自己的旧行要删表重填或等保留期。守 `ClickHouseSinkIntegrationTest`。
- **重填只有一条路**：删掉表和填它的物化视图，把 `sink.generation` 加一，从日志重放。不从 `_state_events` 灌 `_state`：历史里是每次提交当时的访问属性，撤销过的权限会回来；设了保留期的，早的提交也已经没了。
- **数字另存一份原文**：ClickHouse 的 JSON 函数把数字读成 `Float64`，多的位数就丢了。状态顶层的数字以文本存进 `state_numbers`，精确数的列从那里取。
- **列名只由属性自己决定**，分析师的 SQL 与数据集都按列名引用，加一个属性或访问属性不能让别的列改名。属性名（或去掉开头的 `state_` 之后）是 Wow 的列名，或以 `access_`、`wow_` 开头的，前面加 `state_`；Wow 以后给 `_state` 加列，一律以 `wow_` 开头。守 `FlatColumnsTest` `FlatColumnSpellingsTest`。
- **格式号写在每张表与视图的注释里**（`wow-sink-format:1`），对不上就拒写；`ddl: none` 下在启动时、首次写入前、遇到缺表或库错误后以及基表建好后核对，遇到其他格式同样拒写，但不检查缺少注释或其余结构。同一格式里只加有默认值的列，`ddl: auto` 就地补上。
- **每个次版本冻结一份样本**（`frozen/<x.Y.0>/`，现有 `10.0.0`）：这些表的 DDL 与行、`wow_catalog` 的行、分析目录的发布流与节点存盘的副本，发布后不改，以后的版本都要读得出。副本（`LkgSnapshot`）带 `schemaVersion: 1`，缺了或不认识就告警、不用它；存了多久都照用，不设期限（D251）。守 `ClickHouseFrozenShapeGuardTest` `ClickHouseFrozenSamplesTest` `CatalogFrozenSamplesTest` `PublicationFeedFrozenSamplesTest`。
- **已推进检查点下被删的表与物化视图不重建为空**：表先于检查点存在，本代任一分区检查点大于 0 时，`_state_events`、`_state`、`_events`、`_state_mv`、`_events_mv` 缺一（或整库被删）即在所有 `ddl` 模式下以 `SinkDestinationRemovedException` 暂停分区（不逐条隔离、不停放聚合），依赖它的数据集答 409（以 `EXISTS TABLE` 区分缺失与无权限，无权限视为存在）；集群上 `Distributed` 表本身仍在但分片 `_local` 表被删时同样暂停——先凭本地 `system.tables` 证据（任一已解析 `_local` 或本地 `_state_mv`/`_events_mv`）判断接入节点是否属于该分片，无本地证据时回退查询 `system.clusters`/`system.macros`（开启 `select_from_system_db_requires_grant` 时需相应 `SELECT` 权限），并在确认本节点属分片后核对 `_local` 的 `EXISTS TABLE`（须对 `_local` 也授 `SHOW TABLES`）；远端分片或纯协调节点（`is_local = 0`）按写入/读取报错 `60`/`81` 或全部尝试均为目标表缺失的 `279` 匹配 `Distributed` 目标（混合原因或无关表保持不可用/原样抛出），不把协调节点上本不存在的 `_local` 或无关 `60` 误判为已删。`_state_flat` 与 `wow_catalog` 不存日志行，`auto` 仍重建。守 `ClickHouseRemovedTableIntegrationTest` `ClickHouseRemovedTableNoDdlTest` `ClickHouseClusterRemovedLocalTableTest` `RemovedSinkDestinationTest`。
- **缺了物化视图，插入照样成功，所以 Sink 自己查**：`ddl: none` 下缺的基表等建好再查，唯独已有 `_state_events` 而缺 `_state_mv` 或 `_events_mv` 时，检查点为 0 即拒绝启动、准备与写入，已推进则以 `SinkDestinationRemovedException` 暂停。写入途中视图被删（或删后重建），插入后按存在与 UUID 查出：写入失败并重试，检查点为 0 时 `ddl: auto` 先重建视图，已推进则同样暂停。守 `ClickHouseSinkViewWatchTest` `ClickHouseSinkRemovedTest`。
- **多分片集群上只查所连节点的视图**（纯协调节点上没有）：只在远端分片删掉的 `_state_mv`、`_events_mv` 查不出，落到那片 `_state_events_local` 的插入不再填它的 `_state_local`、`_events_local`；须用 `ON CLUSTER` 删掉该视图并重建，再调高 `sink.generation` 从日志重填。只在那个分片补建，它的 UUID 就与别的节点不同，负载均衡的端点换个节点应答，Sink 就当视图被重建过，写入失败并重试。
- **恢复核对查不完，看是哪种上限**：数据量上限（`158` `TOO_MANY_ROWS`、`307` `TOO_MANY_BYTES`、`396` `TOO_MANY_ROWS_OR_BYTES`）重试也过不去，记为无法核对，健康检查报 `restoreCheck`；时间与内存上限（`159` `TIMEOUT_EXCEEDED`、`160` `TOO_SLOW`、单查询或单用户的 `241` `MEMORY_LIMIT_EXCEEDED`）只说明当时忙，准备阶段抛 `StorageUnavailableException` 暂停分区，重试时再查，直到证明对得上；启动时只告警一次并放行。守 `ClickHouseSinkRestoreCheckTest`。

### Sink 只写一张基表，其余由物化视图生成

一次插入就填好历史、当前状态与事件三张表，重试带同一个去重令牌，三张都不重复。Sink 分别写的话，写成一张、断在下一张，就对不上。基表每次提交存一份完整状态，所以也查得到任一版本的状态；`publishState = false` 的聚合也存，那只管发给别的上下文什么，不存的话，由状态算出的列会读成 0、`false` 与空文本。代价是占空间：可以按聚合设 `history.ttl`，或用 `history.enabled: false` 只留当前状态，那时没有基表与事件表，直接写状态表。

- 没取：Sink 分别写状态表与事件表，要插入两次，也没有历史状态
- 守住：`ClickHouseSinkIntegrationTest` `ClickHouseSinkSchemaTest` `ClickHouseSinkStateTest`
- 来历：D164，改 D142

### 带类型的列在插入时算好，不在视图里现算

状态存 JSON，分析要带类型的列。访问属性与顶层标量因此做成 `_state` 上的 `MATERIALIZED` 列：`_state_flat` 只选出它们，数据集策略直接比 `access_<名字>`，20 列每行插入多花约 2 µs。代价是属性换类型须重写整表，故 Sink 拒写，要删表重填；加属性只是加一列。

- 没取：由视图在查询时从 JSON 里取，每次查询逐行解析：带访问策略的计数，耗时是不带的 4.60 倍，改成列以后 3.69 倍；所有列合成一个元组，加一个属性就要重写全部列，20 列每行只省约 1.5 µs，到 50 列（逐列 7.5～8.5 µs）再议；用 `JSON` 类型，按值推断，精确小数与可空管不住；另建一张带类型的表，状态存两份
- 守住：`ClickHouseSinkSchemaTest` `ClickHouseSinkTest` `PublishedDdlTest`
- 来历：D406、D412

### 精确的数按格式定列，装不下就拒绝这次提交

列按 Manifest 的 `format` 定：定点数 `Decimal(76, 38)`，大整数 `Int256`；标注的小数位数只管显示。ClickHouse 装不下一个数不报错，所以 Sink 发送前自己查（`HeldNumbers`）：定点数至多 29 位整数、38 位小数，合计才不绕回；状态里任何一层有超出 64 位的整数，它的 JSON 函数就整段读不出，别的列全成空。代价：更大的 `BigInteger` 进不了数仓，以后放宽不用重填；256 位定点数相乘除会溢出而不报错，所以 Wow 编的 SQL 转成双精度再算。

- 没取：按显示的小数位数定列（切掉位数）；没标的 `BigDecimal` 用 `Float64`（合计不精确）；写 `NULL`（合计少了它，答复不说）
- 守住：`FlatColumnRefusalTest` `ExactFlatColumnsTest`
- 来历：#10400

### 同一次提交的几行，留访问属性较新的那行

访问属性随提交自己的行写下，提交改了它，新的一行就带着。模型换了属性或算法，或有提交没带属性，才由[访问遍历](10-data-access.md#数据权限)（`AccessWalking`）读出现在的行，换上新属性再写一行。两行谁先到不一定；按插入先后留，迟到的旧行就会把旧属性盖回去，直到这个聚合下次提交。所以行里记下属性所属版本（`access_as_of`）与遍历纪元（`access_as_of_epoch`），`UInt128` 版本列 `replacing_order` 依次比提交版本、属性版本与遍历纪元。

- 没取：只按提交版本合并，或用布尔标记区分盖章（同版本两次遍历仍取决于插入先后）
- 守住：`ClickHouseAccessWalkIntegrationTest` `ClickHouseSinkAccessStampTest`
- 来历：D636、#9825

### Wow 对表的说明写进 `wow_catalog`，不写在注释里

分析目录以数仓元数据为准，一物理表一来源。表归属、作用域、敏感路径、期望列（`columns`）与 `_state` 子路径类型（`path_types`）由 Sink 追加并带表 uuid，采纳与可读列见[宽表的来源](11-datasets-and-platform.md#宽表从定义到页面)。写入者由 ClickHouse 填并入排序键，边界在 `INSERT` 权限。Sink 定期刷新 `written_at`；写失败告警、后台重试并报 `DEGRADED`（无此表仍 `UP`）。

- 没取：写注释（可改、重建丢、`ddl: none` 不可写）；各服务发命令登记；全列哈希（加列失配）；不记列清单
- 守住：`CatalogTrustTest` `SourceCatalogColumnTrustSpec` `ClickHouseCatalogIntegrationTest`
- 来历：D241、D639

### ClickHouse 数据集只接受名单里的资源设置

`wow.clickhouse.dataset.settings.<name>` 只收 `ClickHouseDatasetOptions` 列出的：内存、行数、线程、带宽与并发。会改变答案的设置列不全，漏掉一个，数据集就悄悄算错；不在名单里的，连它的默认值也在启动时拒绝。要加一项，先确认它取任何值都不改变读到哪些行、答什么。`*_overflow_mode` 只能是 `throw`，每条语句都带上：超限就失败，不拿一部分当全部。

- 没取：只拦已知不安全的设置：用过，每审一轮都又找到没列上的
- 代价：不改变答案的性能设置（如 `max_block_size`）也不收，写进 ClickHouse 用户的 settings profile
- 守住：`ClickHouseDatasetSettingsTest` `ClickHouseDatasetSettingsServerTest`
- 来历：D634 #9827

### `Distributed` 表带 `FINAL` 要求分片键对齐本地排序键

`FINAL` 按本地表排序键在各分片内合并，Sink、查询后端与分析目录共用 `DistributedFinal` 判定：本地表可查且为合并引擎时，分片键须为纯确定性表达式且仅引本地排序键列，方按 `FINAL` 读；普通存储引擎直接读；`Merge`/`Buffer`/`Alias` 转发类表、其余 `Distributed` 表及底层 `_state` 不合格或缺失的 `_state_flat` 一律拒绝。

- 没取：对任意 `Distributed` 或转发类表照常读/拼 `FINAL`，分片键与排序键不一致或底层引擎未知时结果不完整
- 守住：`ClickHouseTableSupportsFinalTest` `ClickHouseSinkEngineTest` `DistributedSourceDatasetIntegrationTest`

### 数据集半连接与分析目录表连接一律带 `GLOBAL`

`ClickHouseDatasetAccess` 半连接输出 `GLOBAL IN` 与 `allow_push_predicate_ast_for_distributed_subqueries = 0`，目录表连接输出 `GLOBAL INNER/LEFT JOIN`（`ARRAY JOIN` 除外）。`deny` 仅拦多片 `Distributed` 右表（288），本地右表或同名本地 `_state` 会静默按分片重查；单机下 `GLOBAL` 为空操作并保剪枝。代价：发起节点物化分发右表（含裸 `Distributed` `describe` `LIMIT 0`）；套在 `Distributed` 上的视图外层过滤不下推（100 行过滤分片 `read_rows` 1→100，至 26.8 LTS 仍需保留）。

- 没取：按引擎判断（漏视图且冻结 SQL 不随拓扑变）；`distributed_product_mode = 'global'`（不改本地右表）；改写 `_local`（须共分片证明）
- 守住：`ClickHouseDatasetAccessSqlTest` `ClickHouseShardedAccessTest` `DatasetCompilerTest` `DatasetShardedJoinTest`
- 来历：#11260

### 元数据查找以 `ObjectLookup` 区分不存在与无权可见

`system.tables` 省略无权限的表。元数据查找统一经三值 `ObjectLookup`（`Present`/`Absent`/`Hidden`），缺行时用 `EXISTS TABLE` 区分 0/81（缺失）与 497（不可见）：`wow_catalog` 不可见时分析目录拒绝该库并提示授 `SELECT`（不缓存、不拖累他库）；`_state_flat` 底层 `_state` 不可见时按 `DIRECT` 放行并告警一次（授 `SHOW TABLES` 可不读数据校验；若 `_state` 为 `Distributed` 且 `_state_local` 不可见则仍拒并提示对 `_state_local` 授 `SHOW TABLES`）。

- 没取：把 `system.tables` 无行一律当作表不存在，导致缺授权的 `wow_catalog` 被静默跳过或 `DEFINER` 视图误拒
- 守住：`ObjectLookupTest` `ClickHouseCatalogVisibilityTest` `ClickHouseCatalogVisibilityIntegrationTest`

### 数据集查询共用按 TTL 缓存的不可变 `ClickHouseDatasetRelation`

查询后端与 schema 适配器共用一份不可变关系快照（含主表、访问 `_state` 与视图底层 `_state` 的 `StateRead`；`Hidden` 一并缓存，新授权在 `metadataTtl` 内生效；表不存在的只记 5 秒，`metadataTtl` 更短就按它，建好的很快看得见）：主表无列或 `Hidden`（含非 Sink 表）与不内联访问的不可读 `_state` 均在编译期答 409；查询期 497 直接答 409（日志记服务端指出的内层表名，公开消息不露库表名），60/81 刷新后若 `View`/`MaterializedView`/`Distributed` 本身仍在或底层 `_state`/`_state_local` 缺失则答 409，普通表仍抛原错。

- 没取：后端与适配器各自缓存表元数据并靠可变标记传递隐藏状态，既重复探测又易把内层来源缺失当成 500
- 守住：`ClickHouseDatasetRelationsTest` `ClickHouseDatasetVisibilityIntegrationTest`
