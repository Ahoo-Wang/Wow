# 11 数据集与平台

数仓表怎样成为数据集、宽表怎样编译与发布，以及访问与遮罩取舍。各平台服务职责见[平台的服务](11-platform.md)，查询见[查询与客户端](05-queries.md)，权限见[数据权限与敏感值](10-data-access.md)，助手工具见[AI 工具](11-ai-tools.md)；用法见[数据集与分析目录](../docs/zh/data/datasets.md)与[从服务发布数据集](../docs/zh/guide/datasets.md)。

## 数据集

数据集是只读表或视图加声明（字段、作用域、敏感列），与快照同引擎，准入、策略、预算与遮罩一致；运行时增换退，不进 Manifest。

| | 服务自己的文件 | 分析目录发布的 |
|---|---|---|
| 谁写 | 写服务的人，随服务部署 | 分析师，在目录里起草与发布 |
| 装得下什么 | 一张表或视图 | 几个服务的表关联成的宽表 |
| 列的保护从哪来 | 后端说出这张表里是什么（`QueryDatasetSources`） | 目录按 `wow_catalog` 算好，随发布带来 |
| 看得到哪些行 | 作用域的列；表里是受策略管的聚合时，绑定它，照它的策略 | 主表作用域的列；受策略管的来源，照各自的策略 |

文件须重声明模型列（[例外](exceptions.md)第 3 条）。后端支持 ClickHouse 与 PostgreSQL（默认关），多后端须填 `storage.backend`。

绑定聚合时，策略读谓词编译为对当前访问记录（ClickHouse `_state`）的半连接；仅读 Sink 同聚合 `_state_flat` 或 `"deduplicate": "FINAL"` 的 `_state` 时直比访问列（否则旧行含旧属性仍半连接）。全放行不查；缺记录不可见，不支持的后端（PostgreSQL）不返行。读 Sink 表漏绑定或错租户列拒启。

## 宽表从定义到页面

```mermaid
flowchart LR
  T[(数仓的表)] --> S[来源] --> D[定义] -->|发布时编译| V[(视图 _v1 … _vN)]
  D --> P[发布]
  P -->|读快照| N1[目录自己的节点]
  P -->|HTTP 发布流| N2[别的服务的节点]
  N1 & N2 -.查.-> V
  N1 & N2 --> B[BFF，可选] --> W[浏览器]
```

- **来源**：一物理表一来源，列取数仓元数据。Wow 表由 Sink 写进 `wow_catalog`（[08](08-clickhouse-tables.md)）；目录采纳可信账号、uuid 相符且所列列同类型存在（不限序，空清单拒；同结构滚动升级空 `path_types` 沿用旧类型）的行，数据集只读所列列。可信方更新但被拒的行仍收紧敏感、记原因；活跃行规则分歧答 409，当前版活跃时旧行不取代。声称有策略者谁写都听，须含 `access_attributes` 与 `access`/`access_*` 列。敏感只升不降（同级 `redact` 严于掩码，写坏的也算），降级需批；访问规则、作用域列、角色、聚合或来源种类变化重置审批；企业表由分析师起草复核。
- **定义**：选主表定作用域；写关联、`unnests`、`rollups`（含内部 `unnests` 与指标 `expression`）、选列、过滤与指标。右表键引展开数组时预展开；平行未关联展开、穿越未展开数组、非数值 `SUM`、`identity` 未覆盖汇总遗漏 `groupBy` 键或未覆盖全部顶层 `unnests`，或 `identity`/`eventTime` 读遮列来源（含经关联）均绑定拒。`_state` 子路径按 `path_types` 强类型提取，缺失或 JSON `null` 的文本读作 `NULL`，文本关联键用 `nullIf` 防空串误配。整数 `SUM` 与可能超 64 位的整数算式（布尔算 1 位）精确加宽到 `Int128`/`Int256` 再算，不在 64 位处回绕：每个算式只有一个类型（`ExprTypes`，`intDiv` 得整数、日期相减得天数），ClickHouse 照原文肯收的，编出的也肯收且同值。只有与浮点同算或同选才转 `Float64`；与小数同算时小数转 `Decimal256`，否则 ClickHouse 静默截断整数；时间与天数先加宽算完再转 `Int64`；作条件时问是否非 0。不支持：超过 256 位，或与 `Dynamic` 加减乘、同取 `greatest`/`least`（照原文算），会回绕。
- **发布**：编下一版视图 `ds_<上下文>_<名字>_<摘要>_v<N>`，旧视图留存；一层 `SELECT` 至多一个 `ARRAY JOIN`（ClickHouse 旧分析器拒两个），多出的由来源子查询逐层展开；请批前先零行查询，建后再查一次，数仓拒绝即答 `view-failed` 不发布；作用域/`identity` 为 `Nullable` 或数组拒发，节点会扣留的版本（用 `PublicationCodec` 试解）不发布、不固定。敏感计算/过滤/关联、降级、免策略或汇总漏 `groupBy` 键须先批（按覆盖比对）；五项审批均须带 `If-Match`（缺或 `*` 答 428），降级审批须列名非空 `keys`；下线清待批，后可再请。
- **来源变了**：重编读它的集。视图列与源列类型不变且不增批则自动发新版；数仓无裁决时已暴露停服、未暴露照旧，均 5 分钟重试；没配数仓时，编出不变者照旧；余标 `NEEDS_REVISION`，旧版列在、[源列未换类型](#来源列换了类型旧版停止服务)、可编（缺/待审外照比）、不缺新批、保护不弱且节点读得懂才续服，否则 409；只停当前版，固定着的别版各自判。
- **分发**：写目标（应用/上下文/标签，合其一即可）及通道/应用固定版，不重编；筛选非权限（须平台角色）。无固定用当前版；有固定时未固定跟 `stable`。尚无通道时推别的通道，先把 `stable` 固定在当前版（节点读不懂它则拒推），原订阅者不掉线；直接配置分发仍可只列特定通道。固定版视图已删则重建；发版/回滚/重编把守不住现行保护、节点读不懂或重建被拒的固定挪到当前版（它已停则一同 409），其余不动。
- **到节点**：目录节点读快照；他服务加 `wow-analytics-catalog-client` 订 HTTP 发布流（服务路由，增量+全量），增量对下线、脱靶或无通道版者发 `RETIRED` 墓碑（仅带名），同名默认用本地文件。
- **不设后端，向托管方查**：开了订阅但查询面关闭（`wow.query.enabled: false`）或没有数据集后端的节点均拒绝启动（分别提示开启查询面，或开启后端/改走对端托管）；有查询面但没有后端的服务在 `wow.peers.<context>.datasets` 里写明哪个对端托管哪些数据集（`*`、`<context>.*`、`<context>.<dataset>`，最具体的为准，写错或重复拒启；列在本节点自身上下文下则标为本节点自有，不向对端读），`QueryApi.of` 与处理器的 `context.queries` 经 HTTP 去查，行与遮罩由托管方按调用方裁决。本节点已声明的数据集（含对调用方隐藏、409 或网关重建失败）一律不转问对端，且对调用方隐藏时以与对端缺席相同的 404 延迟拒绝；没列托管方的，问数据集自己上下文的对端；`trusted()` 只读本节点。目录关掉 `wow.query.sensitivity.display-shared`，别的服务的 `DISPLAY` 原值不会经它读出。守 `HostedDatasetRoutingTest` `HostedDatasetQueryTest` `HostedDatasetHandlerTest`。
- **两份契约**：目录给节点的 `Publication` 无关存储，含字段、作用域、策略与后端表名；节点给浏览器仅清单与能力，无表名与访问列。
- **引用动作**：只在目录节点托管的数据集（`catalogHosted = true`，同该节点的 `/wow/dataset`）上，对引用列指向的聚合发命令，先过该节点上它的可见性、`ReadAuthorizer` 与 `DatasetPolicyResolver`（以服务身份的不问后者，同查询）：拒绝、一行不给（如只比对它没有的字段）或须最小分组数时与未知数据集同答 404，非 `ALLOW` 的列不算引用列。守 `CatalogDatasetReadsTest` `CatalogPublicationAndReferenceSecurityTest`。
- **多服务清单**：数据洞察的 BFF（`wow.bff.datasets.*`，上游名限 RFC 3986 非保留字符且非 `.`/`..`）合清单改路径，重名取靠前者；未答上的列进 `missing` 且去 `ETag`，全无且无人拒绝答 503，拒调用方者不进 `missing`。

## 为什么这样

### 跨服务的宽表由分析目录集中定义

宽表不属于单个服务，故在分析目录里起草、审查、发布成版本，每版编译成一张 ClickHouse 视图；目录只认 ClickHouse，PostgreSQL 的表写在服务自己的文件里。定义只收关联、选列、过滤与一小套表达式（`DatasetExpression`），不收 SQL：这样目录才算得出每一列随来源的保护，也才能要求按租户关联（审过的共享维表除外）。

- 没取：由拥有聚合的服务各自在代码里声明：只装得下一个服务的表，单个服务的数据集仍这样写；先抽象出多种 SQL 方言的接口：尚无第二种数仓，抽出的只会是 ClickHouse 的样子
- 守住：`DatasetBinderTest` `DatasetSpec` `DatasetRevisionServingTest` `DatasetServabilitySpec` `DatasetDistributionSpec` `DatasetSumsTest` `DatasetIntegerWideningIntegrationTest` `DatasetRollupAndJsonRegressionTest`
- 来历：D238 D241

### 查询不经过分析目录，目录停了照常查

管定义的服务停了，看板不该跟着停。本地订阅节点存着已发布定义，拉不到更新继续用（经 `wow.peers.<context>.datasets` 远程查托管方的节点则在查询时依赖托管方）。配了 `lkg-path`，按筛选写 `<lkg-path>.<摘要>` 供冷启动续服。拉不到时 `wowDatasetCatalog` 报 `catalog-unreachable`：有定义或 LKG 为 `DEGRADED`，余 `DOWN`，不影响就绪。信封缺字段、通道不符或以增量答全量也算拉不到，不动 LKG；全量里有无名条目则不删定义，报 `catalog-feed-incomplete`。代码策略查询时仍依赖属主服务。

- 没取：查询时向目录要定义，目录停全查不了；Wow 自做跨引擎关联（跨引擎由联邦引擎接入）
- 守住：`DatasetCatalogSubscriberTest` `CatalogFeedEnvelopeValidationTest` `DatasetCatalogIntegrationTest` `DatasetSubscriberIntegrationTest` `DatasetBinderTest`
- 来历：D251

### 节点照信目录发布的保护，不验签名

目录算好保护并附声明式策略，节点照用不查源表；代码策略仅标归属，无策略时问属主服务（[10](10-data-access.md)）。发布流路由限平台角色，新加的默认拒；目录与订阅端共用 `PublicationCodec`：字段/敏感/作用域/来源的非空未知键、无级或数组敏感、`redact` 带保留位按保护扣留（新保护放这些键或用新 `policyMode`）；带类型发布先编模式，编不过、分位越界、单位未知扣留，不可解指标略过；读不懂（含未知状态）的发布整表不可用，不回退旧版。

- 没取：非对称签名（配订阅端者本受信，多一套待轮换密钥）
- 守住：`PublicationCodecTest` `PublicationCodecRefusalTest` `PublicationUnknownValuesTest` `DatasetCatalogProtectionTest` `DatasetPublicationWatcherTest` `DatasetPublicationsServerTest` `CatalogRouteAuthorizerTest`
- 来历：D623 #10158

### 数据集默认照来源遮罩，来源说不清就不可用

列该不该遮罩，从它读的表得出，文件里的声明只能更严。后端说不出表里是什么（ClickHouse 只认得本服务的 Sink 写的，PostgreSQL 一张也不认得），数据集就不可用，查询答 409；作者写明 `"lineage": "none"`，才算他担保表里没有敏感值。Sink 自己写的表 Wow 判得出，含受保护列还写 `none` 的，拒绝启动。来源要求 `redact` 的，算出的列也是；一字不留的非文本敏感列一律 `redact`，免得 `*` 的个数漏出原值。

- 没取：只按文件里写的 `sensitive` 遮罩：漏写一列，原值就出去了，也没人发现
- 守住：`HostDatasetLineageTest` `DatasetLineageTest` `DatasetQueryBackendSpec` `DatasetProtectionTest` `SourceRedactSpec`
- 来历：D456 #6587

### 左关联的表无权看时遮住它的列，不去掉主表的行

去掉它们，主表合计就随右表权限变小。遮住与由它算出的列，查询里当空值（数组当空数组）。键读遮列来源的左关联，右表列随之遮，逐层如此；去行过滤、内关联与受策略左 `RESTRICT` 读它即拒。“有没有这一条”也保密选 `RESTRICT`；经审批免策略用 `REFERENCE_ONLY`，只给不敏感列。内关联不能选遮列，除 `REFERENCE_ONLY` 外两边策略都要满足。

- 没取：一律按两张表的策略取行，主表合计失真；只在答复里遮，过滤仍按原值算
- 守住：`ClickHouseJoinAccessIntegrationTest` `DatasetAccessSourcesSpec` `GovernedDatasetAccessTest` `DatasetMaskLineageTest` `DatasetMaskLineageAccessTest`
- 来历：D623

### 宽表的视图带着各个来源的访问属性，查询时直接比较

编译视图把来源访问属性带作 `__access_` 隐藏列，过滤直落列上，免再读 `_state`；隐藏列不进字段表，声明这种名字即拒。门槛 `≤ 0.85×`（`access-dataset-ch-inlined` 对比半连接），中位 `0.77×/0.59×/0.78×`（列表/计数/汇总，[报告](../../test/benchmarks/results/reports/actions-dataset-access-inlined.md)），过关；遮列视图必留。

- 没取：与 `_state FINAL` 半连接：耗时为不带策略的 2.22/4.04/3.72 倍（列表/计数/汇总），随聚合数增长（GCP [报告](../../test/benchmarks/results/reports/gcp-capacity.md) `access-dataset-ch`）；绑定文件读别表时仍用
- 守住：`ClickHouseInlinedAccessSqlTest` `GovernedDatasetAccessTest` `BenchCallersTest`
- 来历：D623 #10382

### 受策略管的来源汇总后一组一行，各行的访问记录收进一列

汇总只按声明的键分组。组里各行的访问记录去重后放进隐藏列 `__access_<别名>__records`，逐条整体判，条条通过才给看合计；主表的行无对应组时是空数组，不是空值。旧节点找不到 `__access_<别名>__raw`，拒绝查询，不会误读。

- 没取：访问列也进 `GROUP BY`：主表的行重复，合计算两遍；一个属性一个数组：一条的部门会替另一条的地区作证；有几条记录的组一律不给：能全读的人得到偏低的合计；只许 `REFERENCE_ONLY`：策略与对的合计本可兼得
- 守住：`DatasetRollupAccessTest` `ClickHouseRollupAccessIntegrationTest`
- 来历：#10443

### 来源列换了类型，旧版停止服务

ClickHouse 把视图结果按建视图时的类型强转且多半不报错（2.75 变 2）。每版记下所读来源列及带类型 JSON 子路径当时的类型（`sourceColumns`），任一项换类型（含 `Nullable` 或文本/带类型切换）即答 409，重发恢复；代价是读得对的旧视图也停，分析师自建视图留旧类型只在文档声明。

- 没取：按视图 SQL 判会读错的（每审必有漏判）
- 守住：`DatasetRevisionServingTest` `DatasetPartialRevisionServingTest` `DatasetTypedJsonTest` `DatasetPinnedVersionSpec`
- 来历：#10400

### 审批按通过时刻的来源编译发布，申请不记编译摘要

`DatasetPublicationRequested` 记所申请的定义、标题与理由，通过时按当时来源重新编译发布（回滚审批沿用目标版标题）；编译结果变动本身不拒，定义不可编、视图建不出或新增未列明审批理由时拒绝。已发数据集遇同类来源变更本就自动重编。

- 没取：在申请上记编译摘要并拒掉来源变动后的重编结果（手发命令多一个哈希且无法告知变了什么，控制台不展示编译结果，仅护极短窗口却反复打回）
- 守住：`DatasetRollbackSpec` `DatasetApprovalSpec`
- 来历：#10483
