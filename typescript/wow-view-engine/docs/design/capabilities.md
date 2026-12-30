# 采用服务端的能力描述（N5）

**状态**：Q1～Q3 已定（第 9 节，2026-09-25 按推荐）；C1～C6 已落地（C6：补偿控制台 #3541），裁定写进 [D47](decisions.md#d47-采用服务端的能力描述n5修订-d422026-09-25)，修订 [D42](decisions.md#d42-引擎的缺省预算不超过缺省配置的-wow-服务端2026-09-25)。C1 已合并（#3482）；C2 的两部分都已落地（第 12 节，余项 2026-09-25 第二次合并）。批次见第 10 节；首发之后的 C7 见第 10 节表末。
**依据**：

- 查询模块的目标架构 `documentation/designs/2026-09-24-query-target-architecture-design.md`（已删，见 git 历史） §7（能力描述）与 §8.2（定义的构成与校验）；
- 服务端 #3467（`GET …/schema` 答能力描述）、#3473（schema 定期重新校验，refresh 路由移除）、#3477（`dynamic[].excludedKeys`）；
- wow-client 的 `QueryModelClient.describe`（#3482；原 9.x 的描述客户端）。

## 1. 问题

引擎现在只认定义。一个字段能用哪些算子、能不能排序、能怎样分组，全由定义与 `FieldKind` 的默认集决定；一次请求多大，由 `RuntimeLimits` 写死的缺省决定（D42：页 100、窗口 10,000、分析行 1,000）。服务端实际收什么，引擎不知道，只能等 400。已经出过三类错：

1. **上限不一致**：D42 的来由。缺省配置的服务端拒绝了引擎按自己的缺省发出的查询。D42 把缺省压到缺省守卫，但宿主调高守卫时仍要同步改引擎，两边还是两个真相源。
2. **同一份定义，换个存储就不成立**：G15。补偿控制台的「错误信息」按短语检索，在 Elasticsearch 上可用，在 MongoDB 上没有全文能力（除非建了文本索引）。引擎照样画出检索框，用户输入后收到服务端的拒绝。定义是代码，写的时候不知道部署在哪种存储上。
3. **准入的口径不是服务端的口径**：过滤节点数、`IN` 的值个数（[todo.md](todo.md)「守卫数的过滤节点与值」）。

服务端从 9.2 起用能力描述回答「在这个入口上，这个模型能被怎样查询」。契约是：**列出的每一项单独使用一定被准入，没列出的一定被拒绝**；组合规则写在 `constraints` 里；取值、作用域和策略仍可能在运行时拒绝，拒绝带违规码（#3461、#3471）。描述与调用者无关，`version` 是内容哈希，同时也是 ETag。

## 2. 原则

- **定义只收窄，不放宽**（目标架构 §8.2）。生效的能力 = 定义声明的 ∩ 当前描述。定义写了、描述没有的，运行时去掉；描述有、定义没写的，不自动加。定义是对业务受众的取舍：显示名、分组、默认列都由研发（或 Agent）决定。
- **上限以描述为准**。服务端的上限只由描述说；`RuntimeLimits` 里与服务端重合的几项，从「缺省值」降为「宿主可选的更小上限」。
- **交集的结果仍是一份定义**。收窄的产物是一份普通的 `DataViewDefinition`，所以四个内核、`operatorsOf`、`maxSortFields`、React 控制器和 `/ui` 都不用知道描述的存在，照旧读定义。描述只在一处被读：收窄函数。
- **描述是提示，4xx 仍是必须处理的路径**。副本之间、两次重新校验之间，描述都可能落后；被拒时按违规码处理（第 7 节）。
- **没有描述时照旧工作**：Wow 9.2 之前的服务端、非 Wow 的数据源、测试替身。这时按定义与 D42 的缺省运行，与今天相同。

## 3. 宿主怎样给描述：数据源端口多一个可选方法

**裁定**（技术细节，自定）：`ViewSource` 多一个可选方法，由引擎经数据源去取；宿主不直接传描述对象。D353 V15 起端口用的就是 wow-client 的形状，所以 `QueryModelClient.describe` 原样充当它。

```ts
export interface ViewSource {
  paged(query: PagedQuery, options?: SourceOptions): Promise<PagedList<object>>;
  cursor(
    query: CursorQuery,
    options?: SourceOptions,
  ): Promise<CursorPage<object>>;
  aggregate(
    query: AggregationQuery,
    options?: SourceOptions,
  ): Promise<object[]>;
  /** 这个源的能力描述；带上已持有的版本，未变时答 notModified。不提供即按定义运行。 */
  describe?(
    version?: string,
    options?: SourceOptions,
  ): Promise<DescriptorResult>;
}
```

- **为什么经数据源，而不是宿主传描述对象**：
  - 描述随部署变化：服务端在节点启动时按存储编译 schema，建了文本索引，节点重启后就会多出全文能力。宿主传进来的对象是某一时刻的快照，引擎无法重新验证。
  - 描述与数据同属一个源：同一个键、同一套认证与 `Wow-Space`。放在数据源上，一个源键就说清了「数据从哪来、能怎样查」。
  - 与目标架构 §8.2 一致：「视图引擎的数据源端口增加获取描述的能力」。
- **为什么是可选方法**：手写的源、测试替身不必描述自己。`test/architecture.test.ts` 断言生成的快照查询客户端与数据集客户端不经适配就是 `ViewSource`。
- **Wow 宿主的接法**：查询路由的 `POST` 答查询、`GET` 答描述（版本是 `ETag`），所以一个客户端就是整个数据源：`{ definition: orders, source: new OrderSnapshotQueryClient({ fetcher }) }`；事件流的源传 `…EventQueryClient`，数据集传 `DatasetClient.dataset(…)`。故事和测试可以传一个 `describe` 返回固定描述的源，这样也能在 Storybook 里演示 G15（同一份定义配上「有全文」「无全文」两份描述）。

- **不加的东西**：不加 `ViewEngineOptions.descriptors`，不加单独的 `ViewEngineOptions.resolveDescriptor`。多一个入口，就多一个「两处都给了以谁为准」的问题。

## 4. 准入：定义 × 描述 → 生效的定义

收窄是一个纯函数：`narrowDefinition(definition, descriptor, kinds): { definition; findings: Issue[] }`。它放在新的 `src/capabilities/` 里，只引 `model/` 和 wow-client 的描述类型，与四个内核平级、互不引用。按字段和能力逐项对应如下。

### 4.1 字段

| 定义                              | 对照描述                                                                                                                                                 | 不成立时                                                                                                                   |
| --------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------- |
| 根字段 `name`                     | `fields[].path` 精确匹配；没有时按 `dynamic[].pattern` 的 `{key}` 匹配，键在 `excludedKeys` 里的不算匹配（#3477）                                        | 查询能力全部去掉（算子、排序、分组、指标）；列仍可显示（显示读的是行，不是描述）。报 `capability.field.unknown`（warning） |
| 元素字段 `parent.element`         | 描述里同一路径，且 `scope === parent`（含 `dynamic[].pattern` 落在 `elements[]` 下的动态模式）；父字段在 `elements[]` 里，`filter`／`aggregate` 分别为真 | 同上；父字段的 `elements[].filter` 为假时，`elementMatch` 种类整个不可用                                                   |
| 显示字段（列、卡片、`rowFields`） | `project`                                                                                                                                                | 该字段不进投影，列显示为空，同时报 `capability.field.not-projectable`（warning）                                           |
| `temporal`                        | `semantic`（`TEMPORAL_EPOCH` 的 `timeUnit`、`TEMPORAL_DATE`）                                                                                            | 两者不一致时报 **error** `capability.field.temporal-mismatch`：日期条件会按错误的单位发出，这是定义写错了，不是能力少了    |
| `enum` 的 `options`               | `enum[].value`                                                                                                                                           | 描述有值而定义没有的选项不补（显示名归定义）；定义有而描述没有的值报 warning，候选里仍保留（历史数据可能有）               |

- **每个 `{key}` 模式在 `dynamic` 里只有一条**（#3489）：服务端按解析具体键的方式描述模式，值为数组的模式（如 `tags.{key}`）就是一条 `ARRAY`，数组项隐含其中。一个键因此至多匹配一条。万一匹配到两条，算子取并集（每条各自收得下自己的算子），排序与聚合只取每条都给的（`paged`／`cursor` 各自全为真才为真，分组与函数取交集，开关全为真才为真，有一条不能聚合就整个不能）：具体键的排序与聚合由服务端解析出的那一条决定，引擎不知道是哪条，只能保守。
- **模式也说排序与聚合**：`dynamic[]` 像 `fields[]` 一样带 `sort` 与 `aggregate`（服务端按解析具体键的方式给出），所以动态键下的字段在模式准许处可排序、可分组，`defineView` 也照它给出 `sortable` 与分析字段；模式不给的，与从前一样不排序、不分析。
- **模式也说值的含义**：`dynamic[]` 像 `fields[]` 一样带 `semantic`（与 `nullable`），所以动态键下的 epoch 时间与字段一样是 `datetime`，带上它的时间单位，得到日期筛选与显示；匹配到两条时，只取每条都给且相同的含义，否则当作没有含义。字段的 `nullable` 只用来判断一个路径会不会为空（第 21 节），模式的不作数：记录里可以没有这个键。
- **`sensitivity`**：采用统一的失败关闭敏感级别规则（`@ahoo-wang/wow-client/dsl` 的 `sensitivityLevelOf`）：读者不认识的敏感级别（以及实时描述符上异常出现的 `'public'`）一律按 `confidential` 读取。`fields[]` 与 `dynamic[]` 都可携带 `sensitivity`（经 `@ahoo-wang/wow-client/dsl` 的 `fieldLookupOf`/`resolveModelField` 统一匹配，多条动态模式命中时取最严的敏感策略）。服务端描述符给出的任何 `sensitivity` 都视作值已遮盖（即使省略 `mask`），并在条件、取值查询和看板泳道中隐藏（仅手写定义中无 `mask` 且 `comparable: true` 的 `'public'` 例外）；收窄合并定义与实时描述符的 `sensitivity` 时，`level`、`comparable`、`aggregationFilterable`（仅显式为 `true` 时允许作为指标过滤字段）、`aggregatable`（未显式为 `true` 即拒绝聚合）与 `mask` 一并单调收紧。受保护字段的描述不列 `enum`，也没有 `aggregate`，这两处自然去掉；算子为空时它不出现在筛选里。显示照旧，值本来就由服务端遮盖。

### 4.2 筛选

- **算子**：生效的算子 = `operatorsOf(field, kind)` ∩ `filter.operators`。`operatorsOf` 不变，收窄后的定义把交集写进 `field.operators`。
- **不带字段的算子**（`documentId`、`aggregateId`、`tenantId`、`ownerId`、`spaceId`、`deletion` 这几种种类）对照 `record.rootOperators`：`ID`／`IDS`、`AGGREGATE_ID(S)`、`TENANT_ID`、`OWNER_ID`、`SPACE_ID`、`DELETION`。不在其中的种类整个不可用。
- **距另一时刻**（N3）：`EXPRESSION` 不是字段自己的算子，而是入口的根过滤（`record.rootOperators`）；入口关掉昂贵查询时不列它。所以根上的时间字段（描述的 `aggregate.groups` 列了 `DATE_HISTOGRAM`，Wow 就是凭这个认出时刻）只在 `rootOperators` 有 `EXPRESSION` 时保留「距另一时刻」，元素里的字段一律没有。
- **检索**（G15）：`search` 种类的字段对照 `record.search`。
  - 没有 `record.search` 时，检索字段不可用。
  - `searchMode` 不在 `search.modes` 里时，换成描述里有的另一种。PHRASE 换 TERMS 仍然是在检索，只是更宽；反过来 TERMS 换 PHRASE 更窄。所以只做 PHRASE→TERMS 这一个方向；定义写 TERMS 而描述只有 PHRASE 时，按不可用处理。换了模式就报一条 note，说明检索按词进行。
  - 根上的 `searchFields` 没写或为空时，在模型索引的范围里检索，不取交集——准入、编译与线上格式都这样读空列表（#5890）。列了字段的，与 `search.fields` 取交集；交集为空时，检索不可用。（见 test/capabilitiesNarrow.test.ts「searches the whole model where the box names no fields, written by hand or by defineView」）
  - 限度：根上的 `search.modes` 是不带字段的全模型检索的模式，描述不给根上逐个字段的模式（元素的 `elements[].search.modes` 才是「每个列出的字段都接受的模式」）。所以带 `searchFields` 的根检索也按全模型的模式判断，某个字段只接受 TERMS、全模型却给 PHRASE 时不会降成按词检索（#5890）。
  - **元素里的检索**（N4）：数组的 `elements` 里声明的 `search` 字段对照这个元素的 `elements[].search`，规则同上——没有时不可用（MongoDB 的 `$text` 是整个集合的、不能放进 `$elemMatch`，描述不列），PHRASE→TERMS 同一个方向，`searchFields`（相对元素写）按全路径与 `search.fields` 取交集后写回相对名。`record.search` 不给元素，`elements[].search` 也不给根。不可用时它不在元素匹配的字段拾取里，已保存视图里用到它的条件按 Q2 待修复。没有描述时按定义声明提供。（见 test/elementSearch.test.ts「narrowing an element search to the descriptor」、test/capabilitiesUi.test.tsx「an element's search (N4)」；Storybook「能力/元素内检索」）
- **组合规则**：
  - `STARTS_WITH_REQUIRES_PREFIX`：条件编辑器对 `STARTS_WITH` 要求非空，并提示区分大小写；
  - `COUNT_REQUIRES_FILTER`：见第 9 节 Q3。

### 4.3 排序与分页

- `sortable` 对照 `sort.paged`（分页源）或 `sort.cursor`（游标源）。
- `RecordCapability.paging` 必须在 `record.paging` 里，否则报 error：记录视图整个不可用，这是部署与定义不匹配。
- 游标源：`CURSOR_UNIQUE_SORT.appended` 必须等于 `rowKey`，否则报 error。服务端会追加它的身份字段，引擎也追加自己的行键，两者不同就会多占一个排序位，顺序也不再是引擎以为的顺序。
- 行键必须在描述里可排序，不可排序时报 error（与今天的 `definition.record.row-key-unsortable` 同理）。
- `maxSortFields`：分页源取 `limits.maxSortFields`；游标源仍是 `MAX_CURSOR_SORT_FIELDS - 1`，两者取小。

### 4.4 分析

| 定义（`AggregationFieldCapability`／`AnalysisCapability`） | 对照描述                                                                                                                                                     |
| ---------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `groups`                                                   | `aggregate.groups`（TERMS／HISTOGRAM／DATE_HISTOGRAM／DATE_PART）                                                                                            |
| TERMS 的 `missingKey`（默认维度会带）                      | `aggregate.missingKey`；为假时默认维度不带哨兵桶                                                                                                             |
| `functions`                                                | `aggregate.functions`                                                                                                                                        |
| `any`／`distinctCount`／`percentile`                       | 同名布尔值，并且 `analysis.metrics` 列了对应的指标类型                                                                                                       |
| `firstLast`                                                | `aggregate.firstLast`，并且 `analysis.metrics` 同时列了 `FIRST` 与 `LAST`；描述的 `analysis.firstLastOrderBy` 原样写进 `AnalysisCapability.firstLastOrderBy` |
| `windows`（D87）                                           | 描述的 `analysis.windows` 原样写入；没有这一项（9.9 之前的服务端）或为空时不写，算出的线照旧在内核算                                                         |
| `hidesGroups`（#10806）                                    | 描述的 `analysis.hidesGroups` 原样写入，为假或没有时去掉：它说的是答复，不是能力，定义写了也以源为准，不报发现                                               |
| `count`                                                    | `analysis.metrics` 含 `COUNT`                                                                                                                                |
| `expressions`                                              | `analysis.expressions`；参与运算的字段要 `expressionInput`                                                                                                   |
| `dateDiffUnits`（不写即四种）                              | 与 `analysis.dateDiffUnits` 取交集；入口关掉昂贵查询时描述给空，两个时刻之差随之不可用                                                                       |
| `having`                                                   | `analysis.having.metrics` 非空；可测的指标类型按它收窄                                                                                                       |
| 按指标排序                                                 | `analysis.sort.metrics`                                                                                                                                      |
| 日期直方图的 `dense`                                       | `analysis.dense`                                                                                                                                             |
| `dateUnits`                                                | 与 `analysis.dateUnits` 取交集                                                                                                                               |
| `dateParts`（不写即四种）                                  | 与 `analysis.dateParts` 取交集；交集为空时去掉 `DATE_PART`                                                                                                   |
| 指标上的条件引用的字段                                     | `aggregate.inMetricFilter`                                                                                                                                   |
| `elements` 链的每一层                                      | `elements[].aggregate`                                                                                                                                       |

- 收窄后一个指标都构造不出来时，分析能力整个去掉，报 warning。这与今天 `hasConstructibleMetric` 报 error 不同：那是定义本身写错了，这里是部署的能力少了。
- **`dateUnits`**：定义给出要提供的单位，生效的单位是它与 `analysis.dateUnits` 的交集（#3489）。与别的收窄一样只减不加：交集为空时，该字段的日期直方图不可用。

### 4.5 上限

`RuntimeLimits` 分成两类：

| 类                   | 成员                                                                                                                                                                                                                                        | 采用后                                                                                                                                                                                                                                     |
| -------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 服务端收多大的请求   | `maxPageSize`、`maxPageWindow`、`maxAnalysisRows`、新增的 `maxQueryFilterNodes`（C3 起与配置树的 `maxFilterNodes` 分开）与 `maxFilterValues`；分析的组数、指标数、元素层数、表达式深度与节点数（今天读 wow-client 的 `AGGREGATION_LIMITS`） | 以描述为准：`limits.maxPageSize`、`maxPageWindow`、`aggregation.maxLimit`（已经是 `maxListSize` 与协议上限的较小者）、`maxFilterNodes`、`maxFilterValues`、`aggregation.*`。`null` 表示不限。宿主在 `RuntimeLimits` 里写了的，按较小者生效 |
| 引擎自己的界面与节奏 | `maxConcurrentQueries`、`maxQueuedQueries`、`maxExportRows`、刷新间隔、`maxFilterDepth`、`maxDashboardPanels`、`pageSizes`、`defaultPageSize` 等                                                                                            | 不变                                                                                                                                                                                                                                       |

- **`DEFAULT_RUNTIME_LIMITS` 不再给第一类赋值**，这几项改为可选。缺省值挪到一个内部常量 `FALLBACK_SOURCE_LIMITS`（D42 的那几个数），只在没有描述时用。否则服务端调高守卫后，宿主照抄的 `DEFAULT_RUNTIME_LIMITS` 仍会把引擎压在 100，D42 的问题换个样子回来。补偿控制台今天写的 `{ ...DEFAULT_RUNTIME_LIMITS, maxPageSize: 100 }` 在批 C6 删掉。
- **分页条的档位**：`pageSizes` 照旧，超过生效 `maxPageSize` 的档位去掉。
- **数的口径**：`maxFilterNodes`、`maxFilterValues` 与服务端同口径，都在编译后的整条查询上数，即 [todo.md](todo.md) 里那一条。描述给出了数字，那条的判据从「缺省对齐守卫」改为「读描述」。
- **定义里的 `maxLimit`、`maxWindow`** 仍然只能再压低，含义不变。
- **`limits.defaultListSize`**：引擎不发不带 `limit` 的列表查询，用不到。

### 4.6 严重度

| 情况                                                                   | 严重度  | 理由                                                            |
| ---------------------------------------------------------------------- | ------- | --------------------------------------------------------------- |
| 能力少了：算子、排序、分组、函数、检索、整个字段的查询能力             | warning | 同一份定义换一种存储本就如此（G15）；视图照常可用，只是少了选项 |
| 部署与定义冲突：分页方式、游标的追加字段、行键不可排序、时间编码不一致 | error   | 视图会发出注定被拒或含义错误的查询；与今天定义准入的 error 同级 |

两类都经 `onIssue` 报给研发，按 `(定义, 描述版本)` 只报一次。发现码统一以 `capability.` 开头，文案进 `ui/messages`。那几个文件正由违规码批次修改，所以文案随 C2 一起加。

## 5. 界面：只提供服务端做得到的

收窄的产物是一份定义，下面各处因此不需要新的分支。它们本来就读定义，现在读到的就是生效的定义：

- **条件编辑器**：
  - `useFilterEditor.addableFields` 只列至少还有一个算子的字段；
  - 算子下拉（`ConditionPill` 读 `operatorsFor`）只列交集；
  - `addLeaf` 的缺省算子不在交集里时，取交集的第一个。今天的规则就是这样，不用改。
- **筛选托盘**（`ConditionBlock` 与简单模式的字段清单 `FieldChecklist`）：读同一份字段，所以同样只列可用的字段。
- **排序**：`SortSettings` 与表头排序只列 `sortable` 的字段，并停在收窄后的 `maxSortFields`。
- **检索框**：`searchFieldOf` 找不到可用的检索字段时不画检索框（G15 在 MongoDB 上就是这样）。检索换成按词时，占位文字随模式改写（「按词检索…」），不另起提示条。
- **分析托盘**：`groupableFields`、`summaryChoices`、`groupOfType` 读收窄后的 `AggregationFieldCapability`。
- **「近似值」字样**：来自 `analysis.approximate`（#3489），它列出该后端估算的指标类型（MongoDB 上是 `PERCENTILE`，Elasticsearch 上是 `DISTINCT_COUNT` 与 `PERCENTILE`）。指标类型在其中时标「近似值」，不在时不标；今天写死在 `analysis/boxplot.ts` 和 `ui/kit/display.ts` 里的判断改读它。

**隐藏还是置灰**，按目标架构 §8.2「被去掉的能力不出现，而不是置灰」处理，即隐藏。已保存视图里残留的条件怎样处置是产品问题，见第 9 节 Q1、Q2。

## 6. 缓存与重新获取

**裁定**（技术细节，自定）：

- **一个源一份**：`ViewEngine` 持有一份描述缓存（`src/capabilities/cache.ts`），按源键缓存 `{ descriptor, version, checkedAt }`。一个看板上十个面板读同一个源，只取一次。同一时刻的多次请求合并为一个在途的 Promise。
- **首次**：打开第一个用到该源的视图时，先取描述，再准入并发出第一条查询。多一次很小的 GET（同一主机，一个源一次），换来的是不发注定被拒的查询，分页条也从一开始就停在对的窗口里。取描述失败时不挡视图，见下文「取不到时」。助手的工具判一个没人打开过的视图时也照此先取（`definitionOnceDescribed`，`/spi`）。
- **重新验证**：带着持有的版本发 `If-None-Match`，没变就是 304、没有正文，所以重新验证很便宜。时机：
  1. 打开视图、切回标签页（`visibilitychange`）、用户点刷新时，距上次检查超过 **5 分钟**（与服务端的缺省重新校验间隔相同）就在后台重新验证，不挡当前的查询；
  2. 查询被拒且违规码指向能力（第 7 节）时，立即重新验证一次；
  3. 自动刷新的每个周期不单独重新验证，按第 1 条的 5 分钟节流。
- **版本变了**：重新收窄，按 `(定义 id, 描述版本)` 记忆结果，并通知打开着的运行时。
  - 当前配置在新的生效定义下仍然成立：界面上的选项随之更新，结果不动；
  - 唯一的例外是 `hidesGroups` 变了（#10806）：分析已经问过时，屏上的答复与在途的那一次都是照旧说法读的（把不确知的组画成了 0，或反过来），于是一并丢掉、重新问一次；还没问过的、记录视图都不动（`misreadGroups`，见 test/hiddenGroupsRuntime.test.ts）。描述与定义冲突、整份被拒时，运行时留着原来的定义，但 `hidesGroups` 照描述的说法改（`syncHidesGroups`）：服务端隐去小组时也不给读记录（`record.paging` 为空），声明了记录视图的定义正是这样被拒的；
  - 不再成立：按 Q2 处置，也不为它再发查询。
- **不持久化**：不写浏览器存储，也不经宿主的 `ViewStore`。描述取决于部署，不属于用户；页面重开时的一次 GET 已经足够便宜。
- **取不到时**：分三种。
  - 源没有 `describe`：安静地按定义与 `FALLBACK_SOURCE_LIMITS` 运行；
  - 服务端答 404（Wow 9.2 之前）：同上，另经 `onIssue` 报一条 note `capability.descriptor.unavailable`；
  - 其他错误（网络、5xx）：同上并报 note，下一次按第 1 条的时机重试。
  - 迟迟不答（接了连接却不应答）：首次打开最多等 `DESCRIBE_DEADLINE_MS`（10 秒），过了就同上报 note、照定义打开；那次读取并不取消，答到时按「版本变了」收窄已打开的视图。否则打开的骨架屏永远不消失。
  - 三种都不给最终用户看任何东西。用户看到的只有查询真被拒时的那条错误，与今天相同。
- **副本漂移**：各副本的版本可能暂时不同。缓存只认最后一次拿到的版本，不做版本比较。按「最后答的为准」处理，最坏是一次多余的重新收窄。

## 7. 与违规码的配合（#3461、#3471）

描述说「单独用一定被准入」，违规码说「这一次为什么被拒」。二者配合如下：

| 违规码                                                                                                                                                                                                                                                 | 含义                   | 引擎怎么做                                                                                                                                                                                                                  |
| ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ---------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `UNKNOWN_FIELD`、`UNSUPPORTED_CAPABILITY`、`MODEL_SEARCH_UNSUPPORTED`、`CURSOR_NOT_ALLOWED`、`ELEMENT_SCOPE_REQUIRED`、`PROTECTED_AGGREGATION`、`MISSING_KEY_REQUIRES_STRING`、`ANY_REQUIRES_SINGLE_VALUE`、`METRIC_FILTER_*`、`INCOMPLETE_PROJECTION` | 能力层面：描述可能落后 | 立即重新验证描述。版本变了：重新收窄，把被拒的配置按 Q2 处置，`violation.path`（逻辑字段路径）落到对应的条件、列或维度上。版本没变：说明描述与准入不一致，是服务端的缺陷，照今天的方式如实报出，并经 `onIssue` 报一条 error |
| `VALUE_MISMATCH`、`NOT_COLLECTION`、`NOT_SINGLE_STRING`                                                                                                                                                                                                | 取值层面               | 不重新验证；按 `path` 标到条件上，文案用违规码的译文                                                                                                                                                                        |
| 解码类（`INVALID_JSON`、`UNKNOWN_PROPERTY`、`UNKNOWN_TYPE`、`INVALID_VALUE` 等）                                                                                                                                                                       | 引擎发错了请求         | 不重新验证；照今天的方式报出（这是引擎的缺陷）                                                                                                                                                                              |
| `SIZE_OUT_OF_RANGE`、`FILTER_TOO_LARGE`、`EXPENSIVE_OPERATOR_DISABLED`、`COUNT_REQUIRES_FILTER`、`SORT_TOO_MANY`                                                                                                                                       | 入口预算与闸门         | 上限与闸门已经读描述，出现即说明描述落后；按第一行处理                                                                                                                                                                      |

- 违规码的读取与文案（`runtime/sourceReason`、`ui/messages`）由违规码批次负责。本方案只在它之上加「哪些码触发重新验证」这一张表，放在 `src/capabilities/`，不改 `sourceReason`。
- **查询不附带描述版本**。目标架构 §7.3 提到视图引擎可以在查询时附带它所依据的版本，用来发现漂移，但服务端目前不收这个版本，本方案不做。

## 8. 定义里留下什么

描述回答「能不能」，定义回答「给谁看、怎样看」。留在定义里的：

- 字段的取舍与顺序、`label`、`fieldGroups`、`kind`（编辑器由它推出）、`cell`、`numberFormat`、`options` 的显示名与语气、`elementTitle`；
- 收窄：`operators` 子集、`sortable: false`、`groups`／`functions` 子集、`maxLimit`／`maxWindow`；
- `dateUnits` 的取舍（与 `analysis.dateUnits` 取交集，见 4.4）、`stringComparison`、`searchFields` 的取舍、`searchMode` 的首选；
- `temporal`：留在定义里，并由描述核对（4.1）；
- `rowKey`、`paging`、`layouts`、`rowFields`、默认配置、系统视图、看板。

从定义里去掉的：替服务端声明缺省上限的写法。比如补偿控制台的 `maxWindow: 10_000`、`limits: { maxLimit: 1000 }`、「schema 里只有全文」所以只给 `IS_NULL`／`IS_NOT_NULL` 的手写算子表。这些在 C6 删掉。

开发与 CI 阶段的校验（`validateDefinition` 的 `options.descriptor`、对照已提交的描述文件、记录描述版本以发现漂移）按目标架构 §8.2 和 §8.3（`wow-view-definition` Skill）做，排在首发之后（C7）。运行时的收窄已经保证不会发出越界的查询。

## 9. 已定（2026-09-25，协调者按用户「按推荐」）

- **Q1 能力去掉的地方，隐藏还是置灰并说明原因**：**已定，隐藏**。
  - 推荐：**隐藏**，与目标架构 §8.2 一致。最终用户面对的是一个部署：MongoDB 上的补偿控制台用户从来没见过检索框，不必向他解释「别的部署有」。研发经 `onIssue` 知道少了什么。
  - 代价：同一份定义在两个部署上看起来不同，排查时要先看描述。
  - 备选：检索框这类整块的功能置灰，并写「这个部署不支持全文检索」。
- **Q2 已保存视图（含系统视图）用到了当前服务端不再允许的条件、排序或维度**：**已定，标出来，修好之前不发查询，另给「移除不可用的条件」一键操作**（C4）。
  - 推荐：**标出来，修好之前不发查询**。与今天配置校验出 error 时的行为相同：视图进入待修复，对应的条件 pill、排序项或维度标为不可用并写明原因，另给一个「移除不可用的条件」的一键操作。
  - 理由：悄悄丢掉条件会让结果变宽而用户不知道，是这类问题里最坏的一种；照发则注定被拒。
  - 代价：换了存储的部署上，老视图需要用户动手一次。
- **Q3 `COUNT_REQUIRES_FILTER` 的入口上，没有条件的记录视图**（服务端关掉昂贵查询时才出现；示例服务端的缺省配置没有这条）：**已定，空态「先添加一个条件」，不发查询**（C4）。
  - 推荐：空态提示「先添加一个条件」，不发查询。
  - 备选：源支持游标时改走游标分页，不显示总数，加了条件再切回来。两种分页方式来回切，界面状态更复杂。

## 10. 批次

范围冻结期间只收「只加不改」的接口（N5 在列）。下面每批都是加法，只有 `RuntimeLimits` 第一类成员由必填改为可选是例外。本包还没有发布，这一改不欠兼容债。

| 批  | 内容                                                                                                                                                                                                                          | 依赖                                   | 判据                                                                                                                                          |
| --- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| C1  | wow-client：`QueryModelClient.describe`、描述类型、条件请求（**已合并，#3482**）                                                                                                                                              | —                                      | #3482 合并                                                                                                                                    |
| C2  | 引擎内核：`ViewSource.describe?`、`src/capabilities/`（收窄函数 `narrowDefinition(…)`、生效上限、描述缓存）、`RuntimeLimits` 第一类改为可选、`capability.*` 发现码与中英文案；Storybook 的 G15 对照故事（同一定义配两份描述） | C1；违规码批次先合并（文案文件）       | 收窄的每一行（第 4 节）各有一个用例；没有 `describe` 时行为与今天逐字节相同（端点表与现有测试不变）；端到端去掉定义里手写的 `maxLimit` 仍通过 |
| C3  | 条件节点与值按服务端口径计数（`maxFilterNodes`、`maxFilterValues` 在编译后的查询上数）                                                                                                                                        | C2                                     | [todo.md](todo.md) 那一条的判据，上限读描述                                                                                                   |
| C4  | Q1、Q2、Q3 按拍板落地：不可用条件的标记与一键移除、空态                                                                                                                                                                       | C2、拍板                               | 已保存视图用到被去掉的能力时不发查询、可一键修好；故事与交互测试                                                                              |
| C5  | 违规码驱动的重新验证（第 7 节的表），`violation.path` 落点                                                                                                                                                                    | C2、违规码批次                         | 服务端在版本变化后拒绝时，引擎重新验证一次并把错误落到对应的条件上；版本未变时报 error                                                        |
| C6  | 补偿控制台采用：`describe` 接入 `engine.ts`；删掉 `executionFailed.ts` 里手写的 `maxWindow`、`maxLimit` 和只给 `IS_NULL`／`IS_NOT_NULL` 的算子表；G15 关闭                                                                    | C2（C4 之后更完整）；与控制台批 2 协调 | MongoDB 上检索框不出现，ES 上按短语检索可用；控制台不再有替服务端声明的上限                                                                   |
| C7  | 首发之后：`validateDefinition` 的 `options.descriptor`、对照已提交的描述文件校验、`wow-view-definition` Skill                                                                                                                 | C2                                     | 按目标架构 §8.2、§8.3                                                                                                                         |

C2～C6 是首发前的门，都已完成。C2 分两次合并，每次都能单独发布：第一部分见第 12 节，余项（要给定义加成员的那几行）排在它之后。

## 11. 服务端的缺口（已报协调会话）

已全部由 #3489 补上：`analysis.approximate`（估算的指标类型）、`analysis.dateUnits`（日期直方图的单位）、`dynamic` 每个模式一条，以及 schema 路由在 OpenAPI 里声明的 `If-None-Match`、`ETag` 与 304。目前没有待服务端补的缺口。

## 12. C2 第一部分的落地记录（2026-09-25）

**已落地**：

- `ViewSource.describe?`（第 3 节，签名与 wow-client 的 `QueryModelClient.describe` 相同）；没有它的源与今天逐字节相同：运行时拿到的就是声明的那份定义、引擎的 `limits`（`test/capabilitiesRuntime.test.ts`「a source without a descriptor」，现有测试全部不改）。
- `src/capabilities/`：`narrowDefinition`（第 4 节，4.1～4.4 中不需要新成员的各行）、`sourceLimits`（4.5）、`DescriptorCache`（第 6 节）。与四个内核平级，只引 `model` 与 `filter`：收窄要用 `operatorsOf` 与 `FieldKindRegistry`（第 4 节原写「只引 `model/`」，按此修订，`test/architecture.test.ts` 守着）。
- `runtime/capabilities.ts` 的 `SourceCapabilities`：`open` 先读描述再发第一条查询（看板的自有视图在 `open` 里读，引用的已保存视图在面板解析时读）；按（定义, 描述版本）收窄一次、发现报一次；刷新、页面切回来时超过 5 分钟就带版本重新验证；读不到、或首次读超过 `DESCRIBE_DEADLINE_MS` 时报 note `capability.descriptor.unavailable`，照定义运行（见 test/capabilitiesRuntime.test.ts「opens on the definition as declared when the descriptor does not answer in time」）。
- 界面只改两处读法，不加分支（第 5 节）：`searchFieldOf` 跳过收窄成没有算子的检索字段（G15：MongoDB 上检索框不出现），`useFilterEditor.fieldsFor` 不列没有算子的字段（「添加」清单与高级编辑器都读它）。Storybook「能力/随部署收窄」是同一份定义配两份描述的 G15 对照，孪生故事在浏览器里断言。
- `capability.*` 发现码与中英文案（`ui/messages/capabilities.ts`）。

**与方案不同处**（技术细节，按第一性原理定）：

- **`DEFAULT_RUNTIME_LIMITS` 仍给源预算赋值**，改的是宿主的入口：`ViewEngineOptions.limits` 改为 `Partial<RuntimeLimits>`，叠在缺省之上，宿主只传要改的；传了的源预算只压低描述的值。理由：`RuntimeLimits` 是内核读的完整类型，五十多个测试与各内核的缺省参数都拿 `DEFAULT_RUNTIME_LIMITS` 当完整对象；把第一类改成可选，就要在每个读它的内核里补一个缺省，或者再造一个「解析后」的类型。方案担心的「宿主照抄 `DEFAULT_RUNTIME_LIMITS` 把引擎压回 100」由 README 写明（不要展开缺省），补偿控制台那一处在 C6 删掉。`FALLBACK_SOURCE_LIMITS` 因此不需要。
- **描述与定义冲突（error）时，这份定义像准入不过一样被拒**（`view.definition.invalid`），而不是只让记录视图不可用：4.6 说「与今天定义准入的 error 同级」，同级就是同一种处置。
- **`STARTS_WITH_REQUIRES_PREFIX`**：约束在时，不区分大小写的字段去掉 `STARTS_WITH`（服务端只收区分大小写的前缀，照发会被拒）；空前缀本来就不编译（空叶子是未完成的编辑）。「提示区分大小写」的界面随 C4。
- **记录视图的汇总也收窄**：汇总是一条聚合查询，`COUNT` 要 `analysis.metrics` 有 `COUNT`，其余要字段的 `aggregate.functions` 与 `NUMERIC`。
- **`maxSortFields`** 经定义的新成员 `RecordCapability.maxSortFields`（只压低）写进收窄后的定义：`limits.maxSortFields − 1`，行键占一位（分页与游标的查询都以行键收尾）；分页源声明了它时也按它准入。
- **`create`（新建、下钻）不能等**：它照已持有的描述收窄；这个源还没读过描述时按声明的定义运行，同时开始读，下一个视图就用上。
- **版本变了**：之后打开的视图按新版本收窄、发现按新版本报；已打开的视图换定义随 C4（它要 Q2 的处置）一起做。

**C2 余项**（2026-09-25 第二次合并落地）：

- 定义新成员，都只能收窄，不写即不收窄：`AggregationFieldCapability` 的 `missingKey`、`inMetricFilter`、`expressionInput`；`AnalysisCapability` 的 `metricSort`、`dense`、`havingMetrics`、`approximate`；`FieldDefinition.projectable`；收窄后的定义带 `narrowing`（描述版本、发现与源说的事实，定义里的代码不写它）。
- 内核：`missingKey` 为假时默认维度不带哨兵桶、保存的配置报 `analysis.group.missing-key-unsupported`；`dense` 为假时报 `analysis.group.dense-unsupported`；`metricSort` 为假时按指标排序报 `analysis.sort.metric-unsupported`，新视图与条件的候选改按维度升序；`havingMetrics` 之外的指标报 `analysis.having.metric-unsupported`；`inMetricFilter`、`expressionInput` 分别报 `analysis.metric.filter-field-unsupported`、`analysis.expression.operand-unsupported`；`projectable: false` 的字段不进投影、列显示为空（warning `capability.field.not-projectable`）。
- 界面：维度卡片菜单不列补齐空档、结果表的指标列不可点排序、排序设置不列指标、「只保留」只列可比较的指标、指标条件与公式只列可用的字段；检索按词时占位文字为「{字段}（按词检索）…」。
- **「近似值」改读描述**：列上的「≈」与说明、箱线图的「近似」都读 `AnalysisCapability.approximate`（描述的 `analysis.approximate` 原样写入）。没有描述时缺省为百分位（`DEFAULT_APPROXIMATE_METRICS`），与之前逐字相同；Elasticsearch 上去重计数也标「≈」，精确计算的源两者都不标。
- `having.metrics` 作收窄时，定义不写 `havingMetrics` 视为全部类型，与描述取交集。

C3 见第 14 节。

## 13. 描述新增内容带来的引擎后续（Wow 查询第 4 步，#3486～#3503）

wow-client 已镜像这些描述字段，引擎尚未采用；各记一行线索，到 C2～C5 时再细化。

- **不可比较的字段**（`sensitivity.comparable: false`，`CONFIDENTIAL` 恒为此）：不列算子、`sort.paged` 为 false、不进 `record.search`，模型有这样的字段时整模型检索没有模式；筛选与检索框已随第 12 节去掉（它没有算子），余下排序按 `sort.paged` 收窄、只留展示；`PROTECTED_COMPARISON` 进第 7 节的表，落到对应条件上。
- **别名**（`FieldDescriptor.aliases`）：定义与已保存视图里写的别名在准入前映射回 `path`（服务端也会换，但结果与违规的路径都是规范名，映射后才对得上列与条件）；保存时写规范名。
- **弃用提示**（`deprecated.message`）：字段拾取与已保存视图用到弃用字段时给出提示（附 `message`），不阻断查询。
- **变体**（`QueryModelDescriptor.variants`）：事件流按 `bodyType` 分组列出载荷字段，路径相对 `body`；字段拾取按事件类型分组，条件自动包进 `body` 上的 `ELEMENT_MATCH` 并带上 `bodyType` 条件。

## 14. C3 的落地记录（2026-09-25）

- `RuntimeLimits` 新增两项源预算：`maxQueryFilterNodes`（缺省 128，守卫的 `max-filter-nodes`；描述的 `limits.maxFilterNodes`）与 `maxFilterValues`（缺省 1,000，`max-filter-values`；描述的 `limits.maxFilterValues`）。**与方案不同**：方案写的是让 `maxFilterNodes` 改口径，实际分成两项——`maxFilterNodes`（缺省 256）一直也是表达式与「只保留」树的守卫（与 Wow 的 `MAX_EXPRESSION_NODES` 同值），改成 128 或读描述会连带收紧它们，D42 当时就记了这一条；它留作引擎对存储里来的树的守卫，源预算另起一名。
- 数法照 wow-query 的 `QueryBudget`：编译后的查询里每个过滤节点算一个（`AND`／`OR`／`NOR` 的操作数、`ELEMENT_MATCH` 的谓词逐个下探），聚合查询依次数自己的过滤、每个元素的过滤（没写即 `MATCH_ALL`，算一个）、每个收窄了什么的指标过滤，再接着数「只保留」的节点；值取单个节点最长的列表。服务端按调用者身份加的作用域引擎看不到，不在数里。
- 落点是 `runtime/execute.ts` 的 `validateDataConfig`：内核放行后编译一次再数（`filter/queryWeight.ts`，不出包），超出报 error `runtime.query.too-many-nodes`／`runtime.query.too-many-values`，视图进入待修复、不发查询。放在运行时而不是内核，因为要数的是编译后的整条查询（注入的作用域在内），而编译需要三个内核里的两个。
- 端到端（Wow 仓 `typescript/integration-test` 的 `view-engine/recordView.test.ts`）加了一条 130 个节点的用例：在本地就被拦下，不发请求。

## 15. C4 的落地记录（2026-09-25）

- **Q2 已保存视图用到不再允许的能力**：`ViewRuntime.unavailable()` 是按收窄后的定义准入报出、按声明的定义准入不报的 error——配置本来没错，是部署变了。视图照任何 error 一样待修复、不查询；各条仍在它所在的地方说（条件 pill、排序、维度），状态行另起一条「这个视图用到了数据源现在不支持的功能，移除之前不会查询」，带「移除不可用的条件」（`removeUnavailable()`，React 里是 `useUnavailable`）。一键移除逐条去掉能去掉的：条件（视图的与指标的）、排序项、「只保留」整条、维度的缺失值一组与补齐空档；维度或指标本身算不了时不去掉——那是换一个问题，不是修剪——留给读者。条件在元素匹配（`ELEMENT_MATCH`）的谓词里时去掉的是谓词里那一条，谓词空了连这条元素匹配一起去掉；一条发现指不到能去掉的东西就算没去掉，不当作进展（#3608；test/capabilitiesLive.test.tsx「a search inside an element on a source that has none」）。只改草稿，按「应用」才查询。
  - **只说一次，在条件片上也用字说**（第二轮审查 R1-P1-5）：「移除不可用的条件」那一条是这些发现的唯一出处——它列出会去掉哪几条（「展开 N 项」），编辑器折着时另给「查看条件」；「条件要先修正」与错误条不再重复说同一句（从前一个不支持的算子叠两条红条，还写着「（1 项）」与「还有 1 项」）。条件片上：操作符框显示它持有的算子的中文名，列在下拉里但不可再选（从前没有这一项，框里是协议名「CONTAINS」）；红框下另起一行写出原因，并以 `aria-describedby` 交给读屏（`data-slot="filter-condition-reason"`）。（test/capabilitiesLive.test.tsx「what the workbench says of an unavailable condition」）
- **Q3 入口要求带条件**：收窄在 `COUNT_REQUIRES_FILTER` 下给分页的记录能力写上 `requiresFilter`（游标不计数，不写）；记录准入对没有一个填了值的条件（「含已删除」不算）的配置报 `record.filter.required`，不查询。它不是待修正的错：状态行不把它列进「要先修正」，结果区画「先添加一个条件」的空态（`RecordTableController.filterRequired`、`WorkbenchShell.resultWithoutQuery`），也不算「不可用」。
- **打开着的视图随版本重新收窄**：`DescriptorCache` 在第一次读到与每次版本变化时告知（`changed`），`SourceCapabilities.watch` 转告这个源上打开着的每个数据视图（看板的面板也在内）。运行时换上新的定义与上限、重新准入草稿与已应用的配置：仍然成立的，结果留在屏上，只是编辑器提供的选项变了；不再成立的，按 Q2 待修复，刷新与定时器都不再发。描述与定义冲突时视图的准入以 `view.definition.invalid` 开头，直到描述再变。`create` 在第一次读之前做出的视图也在第一次读到时收窄（C2 第一部分记下的缺口就此补上）。
- **游标（后端 #3502 改了游标的写法）**：改排序或条件都经 `apply`，从第一页重新开始（原来就是，这次加了用例）；翻页或刷新时服务端答 `INVALID_CURSOR`，记录视图回到第一页再问一次，不报失败、不告知 `onError`；第一页也被拒时照常报出。
- **Storybook**：「能力/随部署收窄」加了「已保存的视图用到了不可用的条件」与「先加条件」两个故事及回归；宿主导航加了「随部署收窄」，只重截了带导航的三张关键屏基线（首页日报、运营日报工作台、分析工作台，差别只在导航多一项）。Storybook 自己的目录次序（`.storybook/preview.tsx`）没动（主题 S2 在改它），新页排在「能力」一组的已列各页之后。
- 公开面：`ViewRuntime` 多 `unavailable()`、`removeUnavailable()`；`RecordCapability` 多 `requiresFilter`；`RecordTableController` 多可选的 `filterRequired`；`SearchBoxController` 多 `byWords`（C2 余项）；`/react` 多 `useUnavailable`、`UnavailableController`。
- **嵌入视图**（C4 后续）：`EmbeddedView` 同样说出「这个视图用到了数据源现在不支持的功能，移除之前不会查询」。`interactive` 一档给出「移除不可用的条件」：嵌入从不写入（D36），所以去掉只对这一页有效——修剪后的视图当场查询（嵌入没有编辑器可按「应用」），结果上方说「数据源不再支持的条件在这里已去掉；保存的视图没有改」；`static` 一档只说原因、不给控件。看板面板不给这个按钮：面板显示的是另一份已保存视图，修它的地方是那个视图自己的工作台，面板照旧在正文说出原因。

## 16. C5 的落地记录（2026-09-25）

- 第 7 节的表在 `src/capabilities/violations.ts`（`checksDescriptorAgain`）：能力层面的违规码（`UNKNOWN_FIELD`、`UNSUPPORTED_CAPABILITY`、`MODEL_SEARCH_UNSUPPORTED`、`CURSOR_NOT_ALLOWED`、`ELEMENT_SCOPE_REQUIRED`、`PROTECTED_AGGREGATION`、`PROTECTED_COMPARISON`、`MISSING_KEY_REQUIRES_STRING`、`ANY_REQUIRES_SINGLE_VALUE`、`METRIC_FILTER_*`、`INCOMPLETE_PROJECTION`、`NOT_PROJECTABLE`），入口的预算与闸门码（`SIZE_OUT_OF_RANGE`、`FILTER_TOO_LARGE`、`EXPENSIVE_OPERATOR_DISABLED`、`COUNT_REQUIRES_FILTER`、`SORT_TOO_MANY`）与 `TEMPORAL_AGGREGATION_UNSUPPORTED`、`IDENTITY_UNDEFINED`、`STORAGE_UNSUPPORTED`。服务端自身的故障（HTTP 500 `wow.query.failed`）或不带违规码的拒绝不触发，按一般失败报出、可重试。取值类与解码类的码不触发。`sourceReason` 没动。
- 视图自己的查询被这样拒绝时，运行时立即带版本重新验证（`SourceCapabilities.recheck`，不看 5 分钟节流）：版本变了，这个源上打开着的视图按 C4 当场重新收窄，被拒的配置因此按 Q2 待修复、不再发；版本没变，说明描述与服务的准入不一致，是服务端的缺陷，经 `onIssue` 报 error `capability.descriptor.disagrees`（带源、违规码与版本）。两种情况下拒绝本身都照旧报出，`violation.path` 照 #3480 落到对应的条件上。
- 汇总、合计、拆分「其他」、导出与整条记录的查询被拒不触发重新验证：它们各自照旧退回或报出，视图自己的下一次查询被拒时会触发。

## 17. 第 4 步描述字段与 #3515 存储事实的落地记录（2026-09-25）

第 13 节的线索按条落地；别名与变体各起一个 PR（第 18、19 节）。

- **不可比较的字段**（`sensitivity.comparable: false`，以及读者不认识的敏感级别，无论其 `comparable` 为何一律按 `confidential` 收紧）：`comparable: false` 的字段描述本来就不列算子、不给分页排序；对于读者不认识的敏感级别，即使描述仍列出了算子、排序或检索，收窄也一并去掉（不指明字段的整模型检索在模型含任一不可比较字段时亦不可用），并报 warning `capability.field.protected` 代替逐条的「不能筛选」「不能排序」。`PROTECTED_COMPARISON` 已在 C5 的表里，拒绝时重新验证描述。
- **隐去的字段还有哪些名字**：要隐去的字段，定义没有照着隐去的名字记进 `narrowing.withheld`，助手的工具据此隐去。定义的字段或合并后的 `access` 已经隐去它的，记它的别名；只有描述把它标为隐去（`isWithheldField`）的，连路径一起记。这样的名字可能没被点名，就在定义点了名的字段里（定义写 `place`，描述标 `place.phone`，或给 `phone` 别名 `place.tel`）；也可能点在描述没有它的地方（列表条目里的字段写成了根字段）。工具按页面读到的描述判：视图或看板打开以后描述才读到，或者换了字段的名字或标记，重新载入页面以后才保证按新的判。
- **两边都标了敏感**：取严的一边（`tightenSensitivity`）。定义没写时照描述（实时描述符上任何非 `'display'` 级别——包括 `'public'` 或未知字符串——先经 `sensitivityLevelOf` 归一为 `'confidential'`）；两边都有时一并单调收紧：`level` 取更严的一侧、`comparable` 取与（任一侧为 `false` 即为 `false`）、`aggregationFilterable` 仅在两侧均为 `true`（且 `comparable` 为 `true`）时保留 `true`、`aggregatable` 仅在两侧都显式为 `true` 时保留 `true`、任一侧带非空 `mask` 时保留。定义可能写在规则之前。
- **弃用**（`deprecated.message`；wow-client 的 `QueryDeprecation.message` 按 #3522 收窄为 `message?: string`）：收窄把它写进 `FieldDefinition.deprecated`（定义也可以自己写），报 warning `capability.field.deprecated`／`deprecated-because`；已保存视图的查询用到它时，准入报 warning `view.field.deprecated`／`deprecated-because`，不挡查询；条件拾取在字段旁标「已弃用」，原因放在徽标的 `title`。
- **`NULL_OR_EMPTY_AS_MISSING`**（#3515）：约束里的字段收窄为 `FieldDefinition.emptyIsMissing`；在这些字段上写判空（`IS_NULL`、`IS_NOT_NULL`、`EXISTS`、`NOT_EXISTS`、`IS_EMPTY`）时，筛选准入报 note `filter.presence.empty-is-missing`——判空问的是「有没有非空的值」，说出来免得读成「有没有这个键」。
- **列表路径（`kind: 'array'`）**（#10510）：`describedField` 带出描述符的 `kind`（含动态模式），`narrowField` 与 `defineView` 把 `kind === 'array'` 的路径写进 `FieldDefinition.list`，供分析追问区分列表与标量。
- **`PARALLEL_ARRAY_SORT`**（#3504）：收窄写进 `RecordCapability.parallelArrays`；排序同时点名同一组里两个数组时，准入在第二个上报 `record.sort.parallel-arrays`。
- **`ARRAY_EQUALITY`**（#3515）：引擎不会写出——数组与元素匹配两个种类都不提供 `EQ`／`NE`，数组按元素比较（`IN`、`CONTAINS_ALL`、`ELEMENT_MATCH`）；测试守着这一点，不需要收窄。

## 18. 别名的落地记录（2026-09-25）

- **匹配**：`describedField` 先按路径找，找不到再用同一套最长前缀改名规则（`canonicalFieldPath`：直接命中别名，否则把最长改名前缀换成规范路径并保留后续段，与服务端 `QueryModelSchema.canonical` 一致）解析后再在同一作用域里查；按别名或改名前缀找到时带上规范路径。
- **定义**：用别名写的字段（包括改名对象下的子路径）改名为规范路径（元素字段改为相对元素的名字），显示名不变；定义里其余引用它的地方一起改——字段分组、行键、`rowName` 与 `rowFields`、分析能力的字段与元素（嵌套展开路径按完整路径改名后再写回相对路径）、预定义的指标（`metrics`，连同它的条件）、系统视图的配置；检索字段的 `searchFields` 也按规范路径与 `record.search.fields` 取交集。报 note `capability.field.alias`，改名记进 `narrowing.renamed`。
- **配置**：打开视图时（`RuntimeFactory`，看板面板也在内）与版本变化重新收窄时（`renarrow`），草稿、已应用与保存基线的配置都经 `withCanonicalNames` 按 `canonicalFieldPath` 改成规范路径——条件（视图的、元素匹配谓词里的、展开元素的与指标的）、排序、列、卡片、看板泳道（`kanban.lane`）、汇总、维度、指标（`ANY`／`FIRST`／`LAST` 的字段、表达式里的字段）、展开路径（按完整路径改名后再写回相对路径）。基线一起改，所以打开不算改动；下次保存写的是规范名。元素匹配谓词与展开元素的条件在配置里都写完整路径，同样随改名一起更新。
- **定义的起始配置**：`record.defaults`（部分配置）里点名字段的地方——条件、排序、列、卡片、看板泳道、汇总——在收窄时一起改成规范路径（`withCanonicalDefaults`，与 `withCanonicalNames` 共用记录配置的改名），新建的视图从一开始就按规范路径问。
- **看板**：看板随面板的引用解析（`settled`；自有视图的定义在打开时就知道）按各面板定义的 `narrowing.renamed` 读成规范路径（`withCanonicalPanelFields`，`dashboard/panelFieldNames.ts`，不从入口导出）——接线的 `panelField`、打开另一块板时取值的维度（`dimension`）、页面跳转里的 `{{字段}}`、面板自有的视图。草稿、已应用与保存基线一起改，打开不算改动，下次保存写规范名；撤销到解析之前写下的一步时再读一遍。引用的已保存视图在解析时也读成规范路径（`RuntimeFactory.resolvePanel`），所以按下一组时组的字段与接线的字段对得上。存储里不合形状的部分原样留给准入报告；自有视图改名失败也原样留下，只影响它自己的面板。

## 19. 变体（V10 已移除，#8568）

9.x 描述里按 `bodyType` 区分 `body` 载荷的变体字段随 V10 删除：V10 把事件变体折进 `events` 字段自己的 schema，不再发送顶层变体列表，收窄、定义与元素匹配中对应的变体路径也一并移除。

## 20. C6 撞到的一处（2026-09-25）

- **`ELEMENT_MATCH` 来自 `elements[]`，不来自数组自己的算子**：Wow 服务端描述一个数组时，`filter.operators` 只列判空、判存在（MongoDB 上补偿事件流的 `body` 是 `IS_EMPTY`、`IS_NULL`、`IS_NOT_NULL`、`EXISTS`、`NOT_EXISTS`），能否按元素筛选由 `elements[].filter` 说。收窄原先拿元素匹配种类的算子与数组自己的算子取交集，`ELEMENT_MATCH` 因此总被去掉、报 `capability.field.unfilterable`，控制台概览上四张「元素匹配」条件的结局卡在真服务上成了「保存的设置已经用不了了」。改为 `elements[].filter` 为真时把 `ELEMENT_MATCH` 加进这条路径准入的算子（4.1 表里「元素字段」一行本来就是这个意思）；测试夹具的 `describedField` 给数组列出了全部算子，掩盖了它，新用例按服务端的真实写法描述数组。

## 21. 数值语义的落地记录（2026-09-25，[D50](decisions.md#d50-金额与小数按描述的语义读2026-09-25)）

- **收窄**：`FieldDescriptor.semantic` 是 `DECIMAL`／`MONEY` 时写进 `FieldDefinition.numeric`（`numericOf`；定义自己写了的不改，`scale` 不是 0～20 的整数、币种不是三个字母、`currencyField` 不是字段名时当作没有）。时间语义的不一致照旧报 `capability.field.temporal-mismatch`，其中描述那一侧现在按它的种类说（`semanticText`：`decimal scale 2`、`money CNY scale 2`、`money by currency scale 2`），不再把金额说成 `date`。
- **读法、按记录的币种、伴随指标、「多种货币」与文件**：见 D50。伴随指标只在能力准许（币种字段 `any` 与 `distinctCount`）且不超过 `maxMetrics` 时发，否则报 `analysis.metric.currency-unchecked`。第三个伴随指标数「有金额而没有币种」的记录，只在币种可能为空时才问（`missingCurrencyCheck`）。**一个字段会不会为空由源说，不由算子说**：收窄（`presenceIn`，元素字段写完整路径）看描述准入了哪些算子：`IS_NULL` 与 `IS_NOT_NULL` 都准入的，不管 `nullable` 怎么写都能问，两个名单都不进；描述 `fields` 里 `nullable: false`、有别的算子、而 `EXISTS`、`NOT_EXISTS`、`IS_NULL`、`IS_NOT_NULL` 一个都没有的，才证实不为空，记进 `narrowing.nonNull`；其余的记进 `narrowing.presenceDenied`。**单凭 `nullable: false` 不算证实**：它是模型的声明，而 `MASK_COLUMNS` 按读者遮住的列、PostgreSQL 不能证明 `NOT NULL` 的列（`UNPROVEN`：视图、物化视图、外部表的列）照样会读出 `null`。服务端给这样的列 `PRESENCE` 能力，不给真正的 `NOT NULL` 列；关掉昂贵算子时 `EXISTS` 还在，仍认得出来。一个算子都没有的字段（例如受保护的）什么也证实不了；只由动态模式描述的键，记录里可以没有，也不算证实。币种字段在 `nonNull` 里时只发两个、占两个名额；算式里在 `nonNull` 里的字段不进它的条件（`NOT NULL` 的列上问了整个查询会被拒）。其余的都当作可能为空，没有描述的源的每个字段也在内；这时币种字段或算式里的字段在 `presenceDenied` 里（服务端关掉昂贵算子时，每个可能为空的字段都在）、不能进指标的条件（`inMetricFilter: false`），或源会隐去记录少的组（`hidesGroups`：这个计数在正常的组里是 0，会让每一组都被隐去），就一个也不发，报 `currency-unchecked`。记录视图的合计（`summaryCurrency`）照同一条规则：币种证实不为空就不问第三个，金额证实不为空就不进它的条件，该问而源答不了就一个也不发，合计按没有币种写；两边共用「能不能进指标的条件」这一判断（`model/metricFilter.ts` 的 `admitsMetricFilter`）。**定义写的 `operators` 只决定筛选里给读者哪些选项**：写成 `[EQ, IN]` 或 `[]` 都不等于说币种从不为空，三个伴随指标照问——否则 100 美元加 50 没有币种的金额会写成「$150.00」。有组混了币种时报 `analysis.result.mixed-currency`；一条记录自己的数、或一个派生指标的算式就把两种币种合在一起时报 `analysis.metric.currency-crossed`。三条都画在结果上方（`CURRENCY_ISSUE_CODES`，不进状态行）；前两条带「按「币种」分组」，第三条不带，按币种分组分不开它。
- **由公式（`NUMERIC` 的表达式）算出的金额同样带伴随指标**（`analysis/formulaMoney.ts` 的 `rowMoneyOf`）：币种当作单位随算式走，乘加一次、除减一次，加减要两边相同。「单价 × 数量」是一份金额（一次方：`CurrencyPower` 的 `low` 与 `high` 都是 1），与直接取金额字段一样问伴随指标、一样按币种写；「金额 ÷ 金额」没有币种，不问；「金额 × 金额」（平方）、「数量 ÷ 单价」（负一次方）、金额加它的平方（`low` 1、`high` 2）与金额的方差（平方）仍问伴随指标、混了币种仍遮住，只是哪里都不写成金额：表格、图、提示框、指标卡都按列上的 `writes` 决定写不写（`isAmount`），图上不同币种的平方仍提示「币种不同」（`heldCurrency`）。缺币种只数公式用到的字段都有值的记录（`missingCurrencyFilter`），少一个字段的记录本来就不进这个数。两个币种字段相加减，一个币种字段与固定币种相加减，或两个不同的固定币种相加减（「美元金额 + 人民币金额」，点名两个代码），是上面的 `currency-crossed`：不问伴随指标，数照画，话说清楚；同一个固定币种相加减还是那个币种，不说。**引擎认不出汇率**：「金额 × 汇率」与「单价 × 数量」写法相同，照金额处理，几种币种的行合起来会遮住；换算过的金额应当在数据源里发布成自己的字段，由那个字段说明它的币种。（见 test/rowMoney.test.tsx、test/formulaMoney.test.ts）
- **派生指标的币种沿操作数走同一套算式**（`analysis/derivedMoney.ts` 的 `metricsMoney`，与公式共用 `combined`）：金额与订单数加减乘除还是那个币种，同币种、同次方相除没有币种；次方随算式走，「指标 × 指标」是平方、「100 ÷ 指标」是负一次方，都不写成金额，`format` 是金额而没写币种时报 `analysis.derived.currency-unknown`；「平方 ÷ 金额」还剩一次方，不同币种的行仍不能相加。次方由投影记在行上（`powerOn`，挂在一个 symbol 下，不是列，也不进文件），图的判断因此与表格读同一个数；把两种币种合在一起（按记录的币种与固定币种、两个固定币种、两个币种字段），或引用了一个已经合在一起的指标，就是跨币种，再除以什么都不改变，报 `currency-crossed`。固定币种与跨币种的公式旁边没有伴随指标，只看行上的伴随列会把「美元总额 − 人民币手续费」当成美元：这样的派生指标由投影逐行算出币种，写在它自己的伴随列里（`tellCurrencies`，与源答的同名，不发给源、不占 `maxMetrics`），表格、图、指标卡与文件照常读。一行里确有两种币种时没有数、写「多种货币」；这一行的币种恰好就是那个固定币种时照写；币种谁也读不出时数照画、不写币种、话说清楚。`format` 写明币种只决定怎么写，不改变算式：引擎认不出汇率，所以「美元总额 × 7.2 − 人民币手续费」仍是跨币种，换算要在数据源里做。（见 test/derivedCurrencyUnit.test.ts「a derived metric over currencies no companion tells」）
- **没做的**：元素里按记录记币种的金额（详情里一个元素的金额读不到它同级的币种，写不带币种的数）；记录视图的全范围合计在能力答不了伴随指标时写不带币种的数、不另加提示（本页合计由屏上的行自己核对）；带条件的指标的伴随指标带同一个条件，所以只按它数到的记录判断。
