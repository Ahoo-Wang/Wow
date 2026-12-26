# 05 查询与客户端

查询引擎怎样在几种存储上给出同一个答案，又不拖住写入；TypeScript 怎样读它。路由与 Manifest 见[契约](05-read-and-contract.md)，谁看得见什么见[数据权限与敏感值](10-data-access.md)，快照怎么写见[日志与快照](03-log-and-snapshot.md)。

## 1. 查询引擎

一次查询依次是：准入（查上限，加上租户、归属与访问策略，核对字段与能力）→ 等名额 → 存储执行 → 核心补算 → 遮罩。

- **三种模型，一个引擎**：快照是默认的读模型；`events` 是提交的历史，每个事件按模型现在的样子读出，退役的略去，不认识的名字、比模型新的修订号留着名字与修订号，正文答 `null`（分不出哪里敏感），不像重放那样报错，守 `PayloadMasksTest`；数据集是登记的数仓表，怎样来见[数据集与平台](11-datasets-and-platform.md)。它们共用准入、上限、审计与描述，各自只给字段表与存储。字段表由 Manifest 的状态与事件 schema 编出，不另写。
- **事件正文的条件，比的是存下的样子**：事件读出来才逐级升级，存储拿来比较的还是旧的。所以抬过修订号的事件，它声明的正文字段都不能筛选（判空也算）、检索、排序与统计，问了就拒绝；修订号还是 1 的事件，同名的字段也一样。守 `EventsUpgradedBodyPathsTest`。
- **存储只做四件事**：`stream`、`page`、`count`、`aggregate`，并如实说自己会什么。核心把其余形状化成这四种；有的存储不会按指标排序、`having` 或补空档，核心就取回全部分组自己算，分组数有上限；做不对的拒绝，例如 Elasticsearch 的索引装不下每个大整数，就不给它按值的算子。各存储要答得一样，由合同测试 `QueryBackendSpec` 守；做不到的，不论拒绝还是答得不同，逐条登记在该后端测试的 `semanticDivergences`，登记了却已经答对的也算失败。
- **读哪里**：快照查询读聚合自己的快照存储，或在另一个存储里的副本；`events` 读日志，或 Elasticsearch 的 Sink 写的索引。日志上没点名聚合的条件多半要扫整个类型，可以设为拒绝（`wow.query.events.unpinned`）；ClickHouse 只供数据集。
- **上限**：各入口有预算（`QueryBudget`），管条数、页深、过滤大小与耗时，进程内也有。计数与分页总数默认数到上限并标不精确。关闭昂贵算子时，`constraints` 标 `nor-refused`；无索引排序也算昂贵且存储标有 `sort.indexed: false` 时标 `sort-starts-indexed`（#10439）。固定维度统计用投影或数据集，不反复数快照表。
- **服务端新加或放宽一条对查询的拒绝**，同一个 PR 里改 `typescript/wow-client/test/dsl/conformance/`；漏了新加的，没有测试会红。
- **计数有缓存**：快照订阅的检查点没动就照用，所以别的节点刚写的，最多晚 30 秒才数到；分页的总数默认不走它，免得与同页的行对不上。
- **一套 Kotlin 接口**：进程内与读别的服务都用 `QueryApi`，先说替哪个调用方读，看见的与公开端口一样。订阅与 Saga 的处理函数没有调用方，拿到的是 `SubscriptionQueries`：受信，只钉在那次提交的租户上。查询的写法与准入都是同一套；受信的读见[数据权限与敏感值](10-data-access.md)。
- **系统键与游标位置校验**：数据集的 `tenant`/`owner`/`space`/`access.id` 作用域键仅接受非时间字符串或整数，整数系统过滤按规范 ASCII 整数文本（`0|-?[1-9][0-9]*`）匹配，非规范文本不命中任何行；游标解码按各排序键的 `CursorKey` 校验标量种类、数值位数与已证非空约束，失配位置一律拒绝为 `400 invalid-cursor`。
- [准则](principles.md)第八条要求近似、截断与落后都判得出。描述符的 `analysis.rounding` 按字段与函数声明有限精度聚合（Elasticsearch 的 `double` 含小数与非 32 位整数、ClickHouse 的 `avg` 与浮点列、PostgreSQL 的浮点列、MongoDB 的 `decimal128` 34 位 `sum`/`avg`），`constraints` 声明 `overlong-keyword-skipped` 与 `computed-overflow-omitted`，浮点数据集列 `exactNumber` 为 `false`，共享契约双向守住声明与实测（#10333、#10354）。查询、描述符、304、SSE 与 `single` 404 均带 `Wow-Freshness`（`current`/`rebuilding`/`behind`/`unknown`），按 1 分钟滞后、停放、副本与 Elasticsearch 欠重写判定（#10343、#10373）。

### `events` 查询的一条记录是一次提交，不是一个事件

记录与版本、请求 ID、命令一一对应，身份是租户、聚合 ID 与版本；`count` 数的是提交，分页不会拆开一次提交。事件条件是 `events` 数组上的 `ELEMENT_MATCH`；要按事件统计，用聚合查询的 `expand("events")` 展开，展开的行只在聚合结果里，没有身份、不分页。

- 没取：一个事件一行：略去退役的事件后版本出现缺口，`count` 改了意思，“同一次提交里既有甲又有乙”也查不出来
- 守住：`EventQueryBackendSpec` `EventAnalyticsCases`
- 来历：D235

### 文本按码点排序，忽略大小写只用 Wow 自带的折叠表

同一个查询，在每个存储上要得到同样的行、同样的先后。数据库的 `lower()` 与排序规则随它的区域设置和版本变，所以都不用：排序一律按码点；忽略大小写的匹配由 `CaseFolding` 按 Unicode 简单折叠生成正则，各存储拿它区分大小写地匹配。

- 没取：用存储自己的 `lower()` 或不分大小写的匹配，换个区域设置答案就变；只折叠 ASCII，别的文字就分了大小写
- 守住：`QueryBackendSpec` `DatasetQueryBackendSpec` `CaseFoldingTest`
- 来历：D479、D480、#6772、#6773

### 算出来的值在每个后端都是双精度

表达式上的过滤、分组与指标，以及派生指标，都按双精度算，同一个查询换了存储才有同样的答案。直接取自字段的比较与合计不在此列，存储存着小数的，仍按小数精确算。要精确的（如金额），比较存下的字段。

- 没取：PostgreSQL 上用 `numeric` 精确算。它更快（100 万行按算出的值过滤，85 毫秒对 191 毫秒），但商在 `numeric` 与 MongoDB 的 `Decimal128` 之间没有共同的定义
- 守住：`SnapshotAggregationCases` `DatasetAggregationCases`
- 来历：D481、#6997

### 字符串默认按整个值匹配，标了 `@QueryText` 的才按词检索

一个字符串是给人读的文字还是编号，类型里看不出来，只能由写领域模型的人说。注解说的是字段的意思，不是要哪个后端建什么：Elasticsearch 据此多建一个 `text` 子字段，别的后端可以不理。不指定字段的 `search`，在 Elasticsearch 上搜所有标了的字段，一个都没标就答不支持，不落到索引的默认字段上；MongoDB 不看标注，搜运维在集合上建的文本索引，没建就答不支持。这样定是为了检索的语义，不是省空间：10 万个商品各写两次，快照索引每个文档只从 655 字节降到 653。

- 没取：按类型推断哪些该建，结果猜不准；默认都建、用注解排除，编号与状态也被当成文字来搜
- 守住：`ElasticsearchQuerySchemaAdapterTest` `ElasticsearchStateMappingsTest` `SnapshotFilterCases`
- 来历：D411

### Elasticsearch 按固定字段绑定定时，不看已见过的键

定时键由领域随时起。按键动态映射会撑满字段上限，启动时未见过的键也绑不上。快照把定时存成 `nested` 数组 `[{key, rule}]`（固定 9 字段），`schedules.<键>.<部分>` 建索引即可筛选与排序。各条件独立嵌套，两键才不要求同项；否定放嵌套外，缺键记录仍匹配。代价：定时拒绝聚合、表达式及 `first`/`last` 排序，每条计入一万嵌套对象上限。

- 没取：按键动态映射，靠运维调字段上限；`flattened` 无法做数值范围与排序
- 守住：`SnapshotFilterCases` `ElasticsearchScheduleBindingsTest` `ElasticsearchScheduleStorageAndQueryTest`
- 来历：#10752、#10753

### 一个索引的重写只跑一个任务，节点靠 `_meta` 里的认领分工

滚动发布时每个节点都加载新 schema，各跑一遍重写，限速就按节点数翻倍。所以欠的字段、这次管哪些（`covers`）与任务都记在索引的 `_meta`，谁都能跟踪和了结。启动前先写认领，等 2 秒还在才启动；三分钟没变的认领由别的节点接手，分页续跑的每分钟更新一次。`_meta` 只能整个替换，写入耽搁过久仍可能多跑一个任务：只费时，不丢数据。

- 没取：各节点只记在内存里，重启就忘，也各跑各的；另建锁索引做比较写入，多一样要授权、要清理的东西
- 守住：`ElasticsearchRewriteCoordinationTest` `ElasticsearchRewriteCoordinationIntegrationTest`
- 来历：#8958、#10755

### 分页跳过被拒文档时保留重写欠账，查询标为 `behind`

欠重写的索引在任务完成前答 `rebuilding`（`ddl: auto` 加载 schema 后读内存，`validate`/`none` 观察 `_meta` 至多每 10 秒重读一次）。分页遇到不合映射的文档并跳过后，不销账、释放认领，本节点不再重跑而答 `behind`；待被拒文档重写或索引重建后，后续加载 schema 的节点重跑并销账。

- 没取：跳过被拒文档后直接销账（仅留一条 ERROR 日志，程序与调用方无法识别索引长期缺文档）
- 守住：`ElasticsearchMappingRewriteTest` `ElasticsearchRewritePagingTest`
- 来历：#10373

### 查询给写入让路：超出上限先短排，再拒绝

查询常和追加共用一个连接池。不限的话，慢查询与流式查询占满连接，命令就拿不到连接。所以每个存储限定同时跑几个查询，共用的池默认只给四分之一。但一个页面会同时发出一批查询，这不算过载：超出的先排队（`wow.query.max-wait`，默认 200 毫秒），队满或等不到才答 `wow.query.busy`（429）。数据集查询另有固定的上限（`wow.query.dataset.max-concurrent`，默认 8），免得拖住往同一个数仓写的 Sink。

- 没取：不设上限；一超出就拒绝
- 守住：`PostgresQueryIsolationTest` `QueryBulkheadTest`
- 来历：D247

### 查询的上限随写入压力调，不看查询自己的快慢

写入优先，所以信号取自写入：追加比平时慢，或有人在等连接，而查询又顶着上限，上限就减半；写入平稳就每次加一，没有查询也加，到起始值为止；有查询被挡住，才继续加到上限。减小时不打断正在跑的查询，流式查询在下一段才让出名额。各节点各调各的。写死 `wow.query.max-concurrent` 就不再调；数据集查询的上限是固定的，因为节点量不到数仓的写入压力。

- 没取：固定的上限；拿查询自己的延迟作信号，它说明不了写入有没有受影响；节点之间协调
- 守住：`AdaptiveQueryLimitTest` `HostAdaptiveQueryLimitTest` `PostgresAdaptiveQueryLimitTest`
- 来历：D252

### 流式列表分段读，断了从原处接着读

断开的原因很多：到期、网络抖动、网关空闲超时、节点升级。所以续读是流本来就有的，不是到期时的特例。流按键分页一段段读，每条的 `id` 就是它的位置，客户端用标准的 `Last-Event-ID` 从它之后继续；两段之间不占查询名额。服务端因到期（`wow.query.stream.max-hold`）、没有名额或停机结束它，都能续读；不按行数截。代价：各段不是同一个快照；排序作不了游标的列表不能续读，必须自己写明条数。

- 没取：一次查询读到底，一直占着名额，断了要从头来；只在到期时能续读
- 守住：`ResumableStreamRoutesTest` `QueryStreamsTest` `PostgresResumableStreamTest`
- 来历：D253

### 查询索引的名字带定义的指纹，节点只建不删

状态索引（`@QueryIndex`）与日志访问索引共用 `StoreQueryIndexes` 契约。`ddl: auto` 时后台建，不挡启动，建好前节点不报就绪，旧节点接着服务；`validate` 时缺了就拒绝启动。定义变了就是新名字，建在旧的旁边，旧的照常服务；哪个没人用了由运维全量升完后删，且只删带 `__wq_` 指纹后缀的，运维自建的不碰。

- 没取：原地换旧索引（改名、拿表锁、中途状态多）；启动时删计划外的；登记表加续期判活
- 守住：`QueryIndexManagementSpec`（快照与日志） `HostQueryIndexesTest` `QueryIndexNamesTest`
- 来历：D151、D556、D564、#8435

### Kotlin 的汇总直接答一组组的流，不套外壳

HTTP 与 TypeScript 答 `{"rows": […]}`，Kotlin 的 `aggregate` 答 `Flow<G>`。哪些指标是近似的写在描述符里，没有同时写明排序与条数、分组又多过上限（没写条数就是默认的 100）就拒绝，所以答复里没有要另说的话。以后要给分组翻页，另加一个方法。

- 没取：Kotlin 也返回外壳对象，公开接口多一层，流变成一次收齐
- 来历：D623

## 2. TypeScript

- `wow-generator` 从 Manifest 写出类型化的命令、查询与状态客户端；也读任意 OpenAPI 3 文档，写普通的模型与接口，不带 Wow 的语义。`wow-client` 发命令照 Manifest 里的路由，不自己拼路径；`@ahoo-wang/wow-client` 根入口提供共享的 Manifest Schema 遍历（`schemaPartsOf`、`isComputed`、`requiredInputNames` 等），供 `wow-generator` 与 `wow-ai-tools` 共用；`@ahoo-wang/wow-client/dsl` 提供单一的描述符字段与敏感性解析入口（`fieldLookupOf`、`resolveModelField`），统一处理别名、动态 `{key}` 模式（含 `dynamic[].sensitivity`）、`sensitivity.aggregationFilterable`、精确元素作用域匹配与列遮罩，供视图引擎与助手工具共用。
- 视图引擎不读 Manifest，它可以架在任意数据源上。聚合的定义由宿主用 `defineView` 写：字段与类型取自随定义提交的描述符，能力以服务当下答的为准。数据集在运行时发布，没有随代码交付的定义，由 `defineDataset` 从描述符得出。

### 64 位整数与小数在 TypeScript 里是文本，线上仍是数字

`Long`、`BigDecimal` 一类的字段，生成的类型是 `string`：读成 `number` 会悄悄舍入金额与超过 2^53 的 ID。`parseJson` 按 Manifest 标出的字段取原文，`stringifyJson` 写回时不带引号。数据集没有生成的类型：只有数字装不下的值才读成文本，合计与极值也是；要固定成文本的字段，描述符标 `exactNumber`。命令的 `results`、拒绝的 `extensions`、定时的规则与命令，也这样读。

- 没取：生成 `number`（9.x）；为它依赖一个 JSON 库，自己写的小解析器够用；数据集的整数一律读成文本，把数当数用的图表、筛选与单元格会坏；服务端改答文本，要改冻结的答复
- 守住：`exactJson.test.ts` `datasetNumbers.test.ts` `datasetDecimals.test.ts` `metricNumbers.test.ts` `commandResults.test.ts` `wideNumbers.test.ts`
- 来历：D254、D601、D605、#8975、#9021、#9023

### 助手工具不绑任何 AI、聊天或 MCP 的 SDK

`@ahoo-wang/wow-ai-tools` 只给协议中立的 `WowTool`：名字、JSON Schema 入参、风险、预检、确认、执行。接到哪个助手，由宿主写一小段映射。用它的有浏览器、Node 与 MCP 服务，公开接口或依赖里有了一家的 SDK，用别家的也得带上它，跟着它升级。工具怎样运转，见 [AI 助手的工具](11-ai-tools.md)。

- 没取：直接依赖某家的 SDK，接它的宿主省下那段映射
- 守住：`architecture.test.ts`（wow-ai-tools 的，只管 `src/core` 不引外部的包，别处靠评审）
- 来历：D653、#9643
