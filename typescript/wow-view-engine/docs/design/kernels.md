# 纯内核

四个目录都是同步纯函数，签名统一为"定义 + 配置 进，结果 或 Issue 出"。

纯内核报出的 `Issue` 与它们校验的配置类型见 [model.md](model.md) 与 [model-shapes.md](model-shapes.md)。

## 函数签名

```ts
// filter
validateFilter(fields: FieldDefinition[], tree: FilterTree, kinds: FieldKindRegistry): Issue[]   // 取字段表而非整份定义，Dashboard 可传 cfg.fields
isSimpleTree(tree: FilterTree): boolean                  // filterMode 'simple' 的准入判断：一个 AND 组，子节点是叶子或取反
isNegation(node: unknown): boolean                       // 取反：只含一片叶子的 nor 分组（D18-7）
negateAt(tree, path: FilterPath): FilterTree              // 给 path 处的叶子包一层 nor，已包着的则拆掉
conditionOf(node: unknown): FilterLeaf | null            // 这个节点问的那一条：叶子本身，或取反里那片叶子；不是单条（多子节点分组、坏节点）则 null
conditions(group: unknown, at?: FilterPath): GroupCondition[]   // 一个分组里读作单条的子节点，依次给 { leaf, index, path, negated }；path 是叶子自己的（取反的在包装里一层），at 传分组自己的路径即得整棵树的路径
removeConditionAt(tree, path: FilterPath): FilterTree     // 按叶子路径删这一条，取反的连它那层 nor 一起删；path 指别的（嵌套分组、独立叶子）就删它自己
compileFilter(fields, tree, kinds, ctx: { now: Date; timeZone: string }): FilterExpression
emptyFilter(): FilterTree
describeFilter(fields, tree, kinds): FilterSummaryItem[]     // 已应用条件的摘要：结构化的部件 + 英文兜底句

// record
defaultRecordConfig(def): RecordViewConfig                      // 按 RecordCapability.defaults 补全的完整初始配置
validateRecord(def, cfg: RecordViewConfig, kinds): Issue[]   // 见下方规则
compileRecord(def, cfg, kinds, ctx, page: RecordPageTarget): PagedQuery | CursorQuery   // 按 RecordCapability.paging 判别；首次查询为 { index: 1 } 或 { cursor: null }（Wow 页码从 1 开始）；两种都带 recordProjection 的 projection；排序末尾总是行键，方向跟随主排序（无排序时升序，见「Record 内核的规则」）
recordProjection(def, cfg): Projection                         // { include }：这一页要向数据源要的字段，见「一页要哪些字段」
projectRecord(def, cfg, page: PagedList<RecordData> | CursorPage<RecordData>, index?): RecordProjection   // 列语义、卡片布局（card，与列读同一份字段事实）、行、行键；paging 为 pagedPaging(...) | cursorPaging(...)
pagedPaging({ index, size, total?, maxWindow? }): PagedPaging   // 分页条读的全部事实，出自**跑过的**那一页与那个每页条数（不是草稿的）：pages（数得到时）= min(⌈total/size⌉, ⌊maxWindow/size⌋)——index × size 不越过窗口才够得到，所以窗口向下取整页；hasNext；reachable 仅在这些页够不到 total 时出现，等于 pages × size。无 total 时不给 pages，hasNext 只受窗口约束（见 test/recordPaging.test.ts）
cursorPaging(nextCursor): CursorPaging                          // hasNext 即有无游标
clampPage(paging, index): number                                // 跳页落点：至少 1，至多够得到的最后一页
compileSummaries(def, cfg, kinds, ctx): AggregationQuery | null    // 全范围汇总
projectSummaries(def, cfg, rows | aggregation): SummaryRow        // scope 是结果的一部分：'total' 来自自己的聚合，'page' 来自屏幕上的行

// analysis
defaultAnalysisConfig(def, limits?: RuntimeLimits): AnalysisViewConfig   // 按固定优先级从已声明能力挑选指标；有可分组字段时取其一并按指标降序排序，否则分组为空且 `sort` 为空（无分组聚合只有一行，Wow 拒绝对其排序）；`limit` 取 `limitBounds(capability, limits).fallback`——能力的 `defaultLimit`（缺省 100）压到 `max` 以下，`max` 是能力的 `maxLimit`、`limits.maxAnalysisRows` 与 Wow `AGGREGATION_LIMITS.MAX_LIMIT` 三者最小值，`limits` 缺省 `DEFAULT_RUNTIME_LIMITS`
validateAnalysis(def, cfg: AnalysisViewConfig, kinds): Issue[]   // 见下方规则
compileAnalysis(def, cfg, { kinds, context, limits? }): AggregationQuery   // 同构映射；三处 FilterTree 编译为 FilterExpression
compileAnalysisTotals(def, cfg, { kinds, context, limits? }): AggregationQuery | null   // 要整体时（`asksForWhole`：table.totals 为 true，或指标卡的趋势按「全部」读）的无分组聚合，否则 null
projectAnalysis(def, cfg, result, totals?, kinds?, ctx?): AnalysisProjection  // 表格列与行；图表系列（按 ctx 的引擎时区与提问时刻整形，运行时传 FilterCompileContext）；合计行取自 totals，metric 卡片趋势按「全部」读时的标题值亦取自 totals；多回来的那一行（探针）丢掉并记 truncated，探不成时退回 atLimit；kinds 读指标自己的条件（列的 condition）
metricCondition(metric, fields, kinds?): MetricCondition | undefined   // 指标自己的条件怎样进它的名字：整条（items）与「一个字段的一个值」时那个值的名字（value）
fitChartSlots(chart, groups, metrics, moments?): ChartSpec   // 当前图型的家族子对象，按现有维度与指标装槽；用户选过且仍有效的槽保留；量的槽不放时间点
metricFormat(metric, field?): NumberFormat | undefined    // 一个聚合值怎么打印（与字段自己的值怎么打印是两回事）
momentMetrics(metrics, fields): Set<string>              // 哪些指标是时间点（日期字段的最早／最晚／百分位／任一值）

// dashboard
emptyDashboardConfig(): DashboardViewConfig                     // 无面板、无全局字段的完整初始配置
validateDashboard(cfg: DashboardViewConfig, scope: ViewInstance['scope'], refs: Map<string, PanelReference>, kinds: FieldKindRegistry): Issue[]   // 含 bindings 的字段 kind 兼容性与引用实例的可见范围；PanelReference = { instance; definition; fields }，fields 就是被引用定义自己的字段，由 Engine 解析引用时给出：面板的 filter 是查询根，全局筛选也只能映射到根字段上，分析视图即便展开了 elements 也一样（元素里的事从根上只能由 elementMatch 条件去问，而那是一个根字段）
mergeGlobalFilter(panel, dashboardFilter, bindings): FilterTree   // 把 Dashboard 的整板条件（固定范围 fixed）经 bindings 映射后 AND 合并到面板已应用筛选
FILTER_TYPE_OPERATOR: Record<DashboardFilterType, FilterOperatorName>   // 六种筛选各用哪个操作符：日期 BETWEEN、是否 EQ、搜索 SEARCH、文本／ID／数字 IN（单值也是一项的列表）
filterOperatorOf(field, kinds): FilterOperatorName              // 筛选的条件用哪个操作符：六类读 FILTER_TYPE_OPERATOR；六类之外按种类的缺省操作符
filterCondition(field, value, kinds): FilterLeaf | null         // 一个值就是一条条件（在筛选自己的名字上）；空值为 null
admitFilters(config, wanted, kinds): { filters, refused }      // 此刻的值按板子准入：不认识的、值读不了的、单值给多个的不收并说出来；必填没值取默认值；单位不在 units 里取默认
panelFilterTree(config, filters, bindings, kinds): FilterTree | null   // 一个面板跑的筛选条件：接上它的、有值的筛选，映射到面板字段后 AND；没接上的不在其中
filterEditor(field, value, kinds): EditorDescriptor           // 编辑一个筛选的值用条件编辑器的哪个控件
bindPanel(config, name, panelId, panelField, fieldsOf): { config, connected }   // 亲手接一个面板，再按同名同类型自动接其余（任何标签页、任何定义）；搜索筛选按搜索框而不按名字接
boardFieldsOf(view, fields): FieldDefinition[]                // 面板上筛选接得到的字段：定义的字段，但搜索框只在记录视图上（fieldsOf 的宿主经它给；在 `src/dashboard/boardFields.ts`，不经根入口导出——只有 runtime、默认界面与测试用它）
autoBindings(config, fields, given?): PanelBinding[]          // 新加的面板自带的接线
wiredOptions(config, name, fieldsOf): FieldOption[] | null     // 筛选没列一组时，接上的字段声明的选项合成一组（同一代码一次）；没有为 null
filterReach(config, panel, fields | null): Record<string, FilterReach>   // 每个筛选对一个面板：接上了（经哪个字段、是否自动）或没接上与为什么
filtersOnTab(panels, tab): Set<string>                         // 在一个标签页上至少影响一个面板的筛选
```

## Dashboard 骨架与内容面板

- `validateDashboard` 先检查骨架：`fields`、`panels` 必须是数组，每个面板、字段、binding 与链接项必须是对象，Markdown 的 `content` 必须是字符串，否则以 `dashboard.shape.invalid` 在出错的路径上报 error 并跳过该节点，而不是让存储里的畸形配置以 `TypeError` 击穿 `open`；
- `DashboardRuntime` 读取 `panels` 与 `refresh.interval` 时同样把它们当作未信任输入，骨架未修好之前没有面板可加载，也没有计时器可开。`validateDashboard` 同时覆盖内容面板：Markdown 内容与链接数量有上限；
- `src` 与 `href` 只接受 http、https、mailto 与相对路径，其余产生 error 级 Issue。内容面板不进入 `mergeGlobalFilter`，`DashboardRuntime` 不为其创建子 runtime，它们只是布局中的静态项。（见 test/dashboard.test.ts「validateDashboard malformed configs」「validateDashboard content panels」「isSafeContentUrl」）URL 合法不代表资源可信，UI 层按 [ui/README.md#组件清单](ui/README.md#组件清单) 处理渲染安全。

## 定义准入

`validateDefinition(def, kinds): Issue[]` 是纯函数，但放在 `runtime/` 而不是某个内核里：它同时需要三个内核的 `validate*` 去校验系统视图，而内核之间不得互相引用。`ViewEngine` 在构造时对每份定义跑一次，结果经 `onIssue` 报出并留在 `definitionIssues(id)`；含 error 的定义仍在注册表里，但 `open`／`create`／`list` 一律以 `view.definition.invalid` 拒绝——比启动即崩溃温和，也比让它在用户打开视图时抛 `TypeError` 诚实。检查内容：

- 字段名必须匹配 Wow 的查询字段语法 `^@?[A-Za-z_][A-Za-z0-9_-]*(\.(?:@?[A-Za-z_][A-Za-z0-9_-]*|[0-9]+))*$`，根字段与 element 字段同样适用，否则编译期会抛 `TypeError` 而不是产生 Issue；
- 字段名在根字段内唯一，每个 element 的字段作用域内同样唯一；
- 配置中引用 element 字段一律写成从根起的完整路径（`state.orders.lines.sku`），因此与同名根字段不会混淆，能力查找也有确定归属；发给 Wow 时再按作用域剥成相对名；
- 反过来，声明按自身作用域写相对名——`elements[].aggregations[].field` 写元素内的名字，路径由 `qualify` 唯一合成，它一律加前缀，不再放过「已经以路径开头」的名字（两种拼写都接受等于没有约定，还会让 `items.sku` 在元素根部和在一个恰好同名的嵌套对象里含义不同）；
- `elements[].aggregations[].field` 必须是该元素声明过的字段，与根字段的同名检查对齐；
- `timePrecision` 只能写在读作 `datetime` 的字段上（kind 或 `cell`；否则 `definition.field.time-precision-misplaced`），取值只有 `'minute'`／`'second'`（否则 `definition.field.time-precision-invalid`）——拼错的值会悄悄按缺省读；
- `temporal` 只能写在 `date`／`datetime` 字段上（否则 `definition.field.temporal-misplaced`：写在不写时间的字段上是一句什么也不做的声明），且必须是引擎写得出的一种——`{ type: 'epoch', timeUnit?: EpochTimeUnit }` 或 `{ type: 'date' }`（否则 `definition.field.temporal-invalid`）。它决定每一条日期条件发出去是什么，读不懂的声明不会报错，只会按缺省发出、然后被服务拒绝或什么也匹配不到；元素字段同样检查；
- `numeric` 必须是引擎写得出的一种——`{ type: 'decimal', scale }`、`{ type: 'money', scale, currency }` 或 `{ type: 'money', scale, currencyField }`，`scale` 是 0～20 的整数（`MAX_NUMERIC_SCALE`），币种是三个字母（`CURRENCY_CODE_PATTERN`），`currencyField` 是字段名（否则 `definition.field.numeric-invalid`）：写不出的币种不会报错，只会让数不带格式地显示（[D50](decisions.md#d50-金额与小数按描述的语义读2026-09-25)）；
- `cell` 必须是 `FieldCellId` 里的一个（`definition.field.cell-invalid`），`options[].tone` 必须是四档语气里的一档（`definition.field.tone-invalid`，Issue 落在那一项选项上而不是字段上，好让一个有八个状态的定义知道该去改哪一个）。两者都是闭合取值：`/ui` 没有渲染器注册表，没人分派的键不会报错，只会悄悄走默认渲染，于是一列声明成链接的 URL 仍旧是一串点不动的字——正是这类沉默让"引擎给得出的，定义才写得出"（D4）在这里也成立；
- `elementTitle` 必须是该字段 `elements` 里声明过的字段（否则 `definition.field.element-title-unknown`，没有 `elements` 的字段同样报它：没有元素可题名），且它得自己持有值——无字段种类（搜索／元数据）不是元素的成员，又一层对象数组是一个列表而不是一个名字（`definition.field.element-title-not-a-value`）。它决定单元格按什么读每一个元素，读不到的名字不会报错，只会让每个元素都读成「未命名」（[model.md#数组对象在单元格里按元素的标题读](model.md#数组对象在单元格里按元素的标题读)）；
- `fieldGroups[]` 的 `id` 与 `label` 非空且 `id` 唯一（`definition.fieldGroup.invalid`／`duplicate`），其 `fields[]` 必须是已声明的根字段，且一个字段不得被两个分组同时列出（`definition.fieldGroup.field-unknown`／`field-duplicate`）；
- `views[].id` 在定义内唯一，否则按名称查找无法确定使用哪一份能力；
- `RecordCapability.rowFields` 的每一项都必须是已声明、且行里真有值的字段（不是搜索／元数据这类无字段种类），否则报 `definition.record.row-field-unknown`／`row-field-not-a-path`：它每一页都要被要回来，一个要不回来的名字只会让读它的动作永远读到 `undefined`；`RecordCapability.rowName` 同理（`definition.record.row-name-unknown`／`row-name-not-a-path`），每页也都要回来；
- `RecordCapability.layouts` 非空且 `rowKey` 指向已声明字段（`definition.record.row-key-unknown`），`AnalysisCapability.fields[].field` 同样必须存在，使各 `default*Config` 对任何被接受的定义都能返回合法完整配置；
- 行键字段还必须 `sortable: true`（`definition.record.row-key-unsortable`）：每条记录查询都以行键收尾（见「Record 内核的规则」），后端对不可排序的字段排序会整条拒绝，所以这件事在准入时说，而不是在第一次翻页时；
- `layouts` 写了 `'kanban'` 时，定义里至少要有一个声明了 `options` 的 `enum` 字段可作分栏字段（`definition.record.kanban-no-lane`，error）；可作分栏的字段都是对助手隐去的敏感字段时为 `definition.record.kanban-lane-withheld`：默认布局（`defaults.layout`，否则 `layouts[0]`）是看板时 error（默认视图画不出），否则 warning，看板视图不可用：看板视图没有分栏字段就画不出一栏（[D83](decisions.md#d83-记录视图的第三种布局看板视图2026-10-10)）；
- `AnalysisCapability.elements` 是一条链，按链自根向内走：第一层是根上一个声明了 `elements` 的字段，第 i 层必须是第 i−1 层元素里声明了 `elements` 的字段，否则报 `definition.analysis.element-undeclared`——并列的两个根数组就是在这里被拒的，那是一条断链而不是两条链；层数不得超过 Wow 的 `AGGREGATION_LIMITS.MAX_ELEMENTS`（5），否则报 `definition.analysis.elements-too-many`：再深的一层任何配置都展开不到；
- 每个 `views[].config.kind` 必须与所属定义的能力匹配：`kind: 'data'` 只接受 `record`／`analysis` 且对应能力已声明，`kind: 'dashboard'` 只接受 `dashboard`，否则报 error（系统视图不可覆盖，不能交付一个只能待修复的只读视图）；
- 每个系统视图的配置还要通过对应的 `validate*`（Dashboard 系统视图在此只做本地结构校验，面板引用需要加载被引用实例与其定义，因此由 Engine 在注册或首次打开时用 `validateDashboard` 的完整入参复验，失败按该面板不可用处理）；
- **看板自带的分析要整份过分析内核**：Dashboard 内核不得引用分析内核，它自己只看自带视图（`owned`）说自己是分析；只写了 `{ kind: 'analysis' }` 的自带分析因此曾通过准入，看板同步时读它的图表（期间锚定的 `trendAxis`）就抛 `TypeError`。现在准入对每个自带分析跑 `validateAnalysis`——所属定义与本定义一起注册时（`ViewEngine` 的注册表经 `options.definitions` 递进来）对照那份定义整份校验，查不到时只校验结构（`validateShape`）；有 error 就报 `definition.view.owned-invalid`（参数 `panel`，路径指到该面板的 `owned.config`），分析内核自己的发现跟在后面、改指到同一路径下，说明缺了什么。这是**那块面板的** error，不让定义用不了（`isUsableDefinition`，todo A）；板子打开时它的 runtime 用同一个 `ownedRefusals` 再判一遍（`admitBoard`），那块面板不跑、说明为什么，其余照画。`trendAxis` 本身也写成全函数：没有图表或维度的配置没有趋势轴，不抛错（test/definition.test.ts「a board that owns an analysis」、test/boardAnchor.test.ts「a board owning an incomplete analysis」）；
- `definition.id` 与每个 `views[].id` 都不得包含 `:`，否则合成的 `system:${definitionId}:${id}` 会歧义（`('a:b','c')` 与 `('a','b:c')` 撞车），报 error；
- `AnalysisCapability` 至少要能构造一个指标（`count` 为 true，或某个字段声明了非空 `functions`、`any`、`distinctCount` 或 `percentile`），否则该能力不可用，报 error。

`defaultAnalysisConfig` 按固定优先级取第一个可用者，因此总能返回合法配置：`COUNT` → 首个有非空 `functions` 的字段（取其首个函数）→ 首个 `distinctCount` 字段 → 首个 `percentile` 字段（`percentile: 95`）→ 首个 `any` 字段。分组可以为空，Wow 允许无分组聚合；此时默认配置不带 `sort`，因为 Wow 对无分组的 `sort` 与 `having` 都会抛错。默认的 TERMS 维度若落在单值字符串字段上，带一个 `missingKey`（`DEFAULT_MISSING_KEY`，`'(empty)'`）：**不写它，Wow 把没有该值的记录整条丢出结果**，屏幕上没有任何地方会说这件事。它是存下来、发出去、再作为桶键回来的**数据**，所以是一个固定字符串而不是一句译文；那一组在界面上叫什么由 `/ui` 决定（批 4）。这个默认维度与百分位的 `DEFAULT_PERCENTILE`（95）都出自下面那两个唯一的构造器，规则只有一处。（见 test/definition.test.ts「validateDefinition fields」「validateDefinition capabilities」「validateDefinition system views」「field groups」与 test/analysisValidate.test.ts「defaultAnalysisConfig」）

`analysis/defaults.ts` 里还有几样东西是「新建一条」这件事的公共答案，所以它们在内核而不在卡片里：

- **一个字段怎样变成维度，只有一个构造器**：`groupOfType(facts, type, alias, unit?)`。新配置的第一个维度、追问菜单的「按…拆分」（`drill.ts` 的 `groupFor`）、托盘上挑一个字段（`ui/analysis/editing.ts` 的 `defaultGroup`）、卡片上换一种分组方式，都从它造出来，各自只决定**哪种类型**和**哪个别名**；托盘与拆分选的类型都是定义给这个字段列的**第一种**——声明的顺序是研发在说这个字段首先该怎么看，追问没有理由另有一套偏好（test/analysisBuilders.test.ts「takes the type a definition lists first, in the tray and in a split alike」）。它只要构造所需的事实 `GroupFacts`——字段名、`missingKey`（单值字符串才担得起哨兵桶，`isSingleStringField`）、能力给的日期单位——于是定义里的字段（`groupFacts(field, dateUnits, kind?)` 读出来）与编辑器的 `AnalysisFieldOption` 是同一种输入。每个默认值只说一次：按值带哨兵桶（`DEFAULT_MISSING_KEY`），按日期取调用处推荐的单位、否则能力给的第一个、再否则 `DAY`，按区间宽度为 1，按日期部件取能力给的第一个部件（`datePartsOf`：定义没写 `dateParts` 即四种都给，次序是星期、时段、几号、月份）；
- **一个字段怎样变成指标，也只有一个构造器**：`metricOfSummary(facts, choice, alias)`。`choice` 是一个 `SummaryChoice`——数值指标的函数，或另外三种量一个字段的指标类型本身；`summaryChoices(facts)` 是一个字段给得出的那几种，`summaryOf(metric)` 反过来读。`firstMetric`、托盘的 `defaultMetric` 与卡片换汇总方式都走它，百分位统一是 `DEFAULT_PERCENTILE`；
- `firstMetric(count, fields)` 就是上面那条优先级本身，**从一组聚合能力算起**。新建一份配置问的是根能力，而展开之后 `withElements` 问的是新单位那一层的能力——同一条规则，两处调用；
- `groupableFields(fields, groups)` 是「还能按哪些字段加维度」：能分组、且 `groups` 还没按它分过的字段，保持原顺序。托盘的「添加维度」读草稿，追问菜单的「按…拆分」读跑出这份结果的配置——同一个函数，两份输入；
- `freeAlias(base, taken)` 是「一个没人在用的别名」：`base` 的词干加上第一个空出来的编号。按行数编号在删掉一行之后立刻撞车（删一加二，两行都叫 `amount_2`，React 当成同一个 key、准入报重复别名），第一个空号则怎么加怎么删都不撞。Wow 的别名是单段的，所以字段路径先拼成一个词；词干末尾已有的编号先剥掉，于是 `amount_2` 的复制件是 `amount_<下一个>` 而不是 `amount_2_1`；
- `metricWithCondition(metric, taken)` 是「复制并加条件」（D20 屏 H）：拿一个空别名、**不带显示名**（两张卡叫同一个名字正是显示名要消解的歧义）、汇总方式照旧，外加一个空条件等着填。派生指标没有 `filter`，所以返回 `undefined`，界面据此不画那一项。（见 test/metricCondition.test.tsx「copies a metric with an empty condition to fill in」「gives a derived metric no funnel at all」）

构造器的规则由测试钉住：两种输入造出同一个维度、每种类型的默认值、哨兵桶只给担得起的字段、每种汇总造得出也读得回、第一个指标出自同一个构造器、`groupableFields` 的筛法（见 test/analysisBuilders.test.ts「groupOfType」「the summaries a field offers」「groupableFields」）；托盘与追问菜单给出的是同一份字段（见 test/drillMenu.test.tsx「offers to split by exactly the fields the tray would add a dimension on」）；`groupFor` 造出的每一种维度，拿一行结果的桶键交给 `drillGroups` 与 `drillRecordConditions`，得到的条件**恰好**选中这个桶的记录、不多不少（见 test/analysisDrill.test.ts「a dimension groupFor builds, drilled back」）。

**从模型推出来的清单**：量一个字段的指标类型是 `model/analysis.ts` 的 `FIELD_METRIC_TYPES`（`NUMERIC`／`DISTINCT_COUNT`／`PERCENTILE`／`FIRST`／`LAST`／`ANY`，以 `satisfies` 对着指标联合声明，与 `ANALYSIS_PRESENTATION_MEMBERS` 同法），`SummaryChoice` 与 `summaryChoices` 的顺序都由它推出，不再手列一遍；「只保留」的比较 `HavingOperator` 是 `Extract<AnalysisHavingExpression, { type: 'CONDITION' }>['operator']`，`HAVING_OPERATORS` 与公式的 `EXPRESSION_OPERATORS` 都从一个以操作符类型为键的 `Record` 取键——Wow 多一个操作符，这里先编译不过，而不是托盘悄悄不提供它。（见 test/analysisBuilders.test.ts「the summaries a field offers」「the operator lists」）

## 未信任的配置：骨架与预算

配置来自持久化端口，不可假设结构可信：

- `validateFilter` 以同一次迭代遍历检查骨架与预算——根必须是分组，子节点必须是分组或带字符串 `field`／`operator` 的叶子，否则以 `filter.node.invalid` 在该路径报 error 并跳过该节点，畸形条目同样计入 `maxFilterNodes`；
- 超出 `maxFilterDepth`（缺省 8）或 `maxFilterNodes`（缺省 256）立即报 error 并停止遍历，且是唯一的发现。骨架有问题时不再按 kind 校验；
- 注册的 kind 在 `validateFilter` 里判一片叶子时抛异常，以 `filter.kind.failed` 报在那片叶子上（[extension.md](extension.md)），宿主的错不穿出内核；
- `compileFilter` 与 `describeFilter` 对同样的输入不抛异常而是跳过畸形条目，因此递归不会耗尽调用栈，`TypeError` 也不会击穿 `open`。`ViewConfigBase` 本身同理：非对象的配置报 `config.invalid`，`filter` 不是分组报 `config.filter.invalid`。`validateAnalysis` 先检查配置骨架（`groups`、`metrics`、`sort`、`table.columns`、`elements` 须为数组且成员为对象、别名为字符串，`table`、`chart` 须为对象），不满足只报 `analysis.config.malformed` 并停止；
- 随后对 NUMERIC／DISTINCT_COUNT／PERCENTILE 表达式、DERIVED 表达式与 `having` 树按同一份 `maxFilterDepth`／`maxFilterNodes` 以迭代遍历准入（与 Wow 的 `MAX_EXPRESSION_DEPTH`／`MAX_EXPRESSION_NODES` 同为 8／256；深度按每棵树计，节点数按同类树共享一份），超限报 `analysis.expression.too-deep`／`too-many-nodes` 或 `analysis.having.too-deep`／`too-many-nodes` 且不再递归。（见 test/filter.test.ts「malformed trees」与 test/analysisValidateShape.test.ts「a malformed skeleton」「expression budgets」）

## 已应用摘要是部件，不是句子

`describeFilter` 交出的每一项都拆成可被措辞目录重写的部件，而不是一句写死的英文：结果区最显眼的那一行以前由各个 kind 自己拼出来——原始操作符名、`is empty`、`on or before`——于是 `messages={zhCN}` 之下整页中文、唯独条件 badge 是英文。

- `FilterSummaryItem` 带 `path`、`unresolved`、`field`／`label`／`kind`／`cell`／`numberFormat`、`operator`（kind 认为操作符自己的词会说错时另带 `relation`：数组的 `IN` 问的是「这个数组含不含其中任一」，而 `is any of`／「是其中之一」说的是「这个值是不是其中之一」，两句话问的不是同一件事，所以 `array` 交出 `has-any`／`has-none`／`has-all`，界面按 `label.relation.*` 取词；这张表由种类在 `FieldKind.relations` 上声明一次，条件编辑器的操作符下拉读同一张，R1-P1-7），以及 `value`（`cell` 也要跟着走，显示规则是 `cell ?? kind` 而不是 `kind`）；分组不带 `field` 与 `value`，带 `group`（自身操作符）与 `items`（组内各项）。持有谓词的条件（`ELEMENT_MATCH`）同样带 `items` 与 `group`——它是一条条件而不是一层嵌套，`isGroupItem` 以"有 `items` 且没有 `field`"区分两者；谓词的 `unresolved` 由内层汇总而来（与分组同理）：元素定义里被删掉的字段在里面读不出来，而条上只画外层这一个 badge，标记只能落在它身上；
- `value` 是封闭联合 `FilterSummaryValue`：`none`（操作符本身就是全部条件）、`blank`（kind 读不出这个值，只有字段名是真的）、`text`、`list`（原始值，另带按位对应的 `labels`——**只放定义真的命名过的**，没命名的位置留 `undefined`，一个都没有就整个不带：标签是「定义管这个值叫什么」，不是值本身的替身，把值 `String()` 一下冒充标签会盖过字段自己的格式，开放式数组里的金额就成了光秃秃的数字）、`range`（日期条件自带运行时认识的时区时，它与单边的 `text` 都带 `timeZone`，界面按那只钟读，与日期控件一致，见 test/describeFilter.test.ts「gives a single bound the zone its condition names, when there is one」）、`relative`、`preset`、`period`、`periods`、`segment`。命名时段交成 `preset`，因此"下季度"到了界面仍是一个键而不是一句话；带时区的绝对区间恰好是那个时区日历上的一个周期（`periodOf`：一秒到一年，或从零点起的七天，两端精确到毫秒）时交成 `period { unit, from, timeZone }`，界面读成「事件时间 在 2026年9月22日」——追问里按下的一桶开出去的正是这样的区间（见 test/filterTime.test.ts「periodOf」、test/describeFilter.test.ts「carries a range that is one period of its zone as the period」）；恰好是**整数个**同一单位的周期（年、季、月、日，两个以上，首个的起点到末个的终点，按时区的墙上时钟走）时交成 `periods { unit, from, last, timeZone }`，界面读成「创建时间 介于 2026年9月1日 ～ 2026年9月3日」——框选的一段开出去的正是这样的区间（D33 Q52，见 test/describeFilter.test.ts「reads whole periods as the first and the last」）；「全部满足」下同一数值字段恰好一个 `GTE` 与一个 `LT`、下界小于上界时，两项合成一项 `segment { from, to }`，排在先出现的那一项的位置，`paths` 列出两个叶子的路径（已应用条的 ✕ 两个一起拿掉），界面读成「单价 在 ¥0～500」——数值区间那一段在轴上、表格里与追问菜单里印的样子；两个下界、空段、`LTE`、或在「满足任一」「都不满足」下的一对都照原样是两项（见 test/describeFilter.test.ts「a segment of a number line」）；
- **同一个存下来的值可能是两种条件**，部件必须分开说，否则摘要描述的是一次没跑过的查询：
  - `relative` 带 `bound`。`BETWEEN` 问的是"最近七天"那一段（`window`，以天计时是整天，D39），`GTE`／`LTE` 比的是那一段远离此刻的那条边（`instant`，`resolveDateTimeBound` 取的就是远端那条边）。它不是把操作符再说一遍：方向由 `direction` 说，比较朝哪边由 `operator` 说，而 `before`／`after` 这种拼法在某个 kind 提供 `LT` 的第一天就过时了；
  - `range` 的两条边都是必填。缺上界的绝对 `BETWEEN` 编译出来是 `filter.gte(from)`，所以那一项由 kind 自报 `operator: FilterOperator.GTE`、值交 `text`——一条边不是区间，而 `BETWEEN` 配一个日期在界面上读作"介于 1 月 1 日"，既不是区间也不是"从……起"。缺 `from` 的绝对值进不来：`isDateTimeFilterValue` 不认它，它走 `blank`；
- 持有谓词的 kind 交 `items` 前要先把 `describeFilter` 的**折叠**拆开：根是多子 `or` 或任意非空 `nor` 时，`describeFilter` 会折成一个自带该操作符的分组项——条件在栏里并排时没有别的地方能说清它们怎么合——而谓词自己已经在旁边说了一遍操作符，原样传下去就会读成"满足任一（满足任一 A、B）"，只有一条条件的 `nor` 更会读成双重否定。折叠项以"路径为空"认出：它代表根，不代表谁写下的分组；
- `text` 保留为**英文兜底**：宿主可能直接读 `FilterSummaryItem.text`，`wow-ai-tools` 把它交给模型、也写进导出前的确认框。**日期条件自带运行时认识的时区时，它把两端都写成那只钟上的时刻，并写出时区**（「2026-09-01T10:00+08:00 ~ 2026-09-01T11:59:59.999+08:00 (Asia/Shanghai)」）：图表上框出的一段改过一端后，一端是挂钟、一端还是 `…Z`，照存的样子写就像先结束后开始；偏移分得清时钟拨回时重复的那一小时；两端都只有日子的照写日子（见 test/describeFilter.test.ts「says a condition that names its zone on the clock of that zone」）。渲染成words 的是 `/ui`，见 [ui/README.md](ui/README.md#三态各有一处凭据)；
- 字段消失或 kind 抛异常的那一项 `unresolved` 为 true，`value` 为 `blank`，但 `operator` 仍在：值读不出来，问题本身还在。（见 test/describeFilter.test.ts「describeFilter」「describeFilter parts」）

## 一个分组内每个字段只出现一次

区间用一个 `BETWEEN`，多选用一个 `IN`，同一分组的直接叶子里同一字段出现第二次不是第二个问题而是笔误，`validateFilter` 在第二次出现处报 `filter.field.duplicate-in-group`；AND、OR、NOR 一律如此，要对同一字段叠加不同条件请建子分组——引用字段的「属于 x 或没有条目」（`IN` 与 `IS_EMPTY`，后者只在描述符允许的数组上出现）就是一个「满足任一」子分组。**唯一的例外**是「全部满足」下同一字段的一个下界与一个上界（`GT`／`GTE` 配 `LT`／`LTE`，一对，不多）：`BETWEEN` 两端都含，半开的一段 `[a, b)` 没有哪一个叶子说得出，而追问里按下数值区间的一段，开出去的正是 `GTE` 它的键、`LT` 下一段的键；第三个界、或在「满足任一」下的一对，仍是笔误。`ELEMENT_MATCH` 的谓词是独立的树，单独计。编辑器的字段选择器据此只列出本分组尚未使用的字段（`fieldsFor(parent)`）。（见 test/filter.test.ts「validateFilter」）

## 未填写的条件不是错误

用户选好字段、还没说要比什么，这是编辑器的正常中间态：这样的叶子不按 kind 校验，也不进入编译，因此加一行条件既不收窄结果也不阻塞 apply。`FieldKind.emptyValue` 因此返回"尚未填写"而不是某个可用默认值——给数字播种 `0`、给日期播种"今天"，会在用户还没表达任何意图时就把列表筛掉。

- 判断由 `isBlankLeafValue` 统一做：缺省认 `null`、`''` 与空数组；
- 值形状自成一体的 kind 用可选的 `isBlank({ value, operator, field, kinds })` 自述，它**替代**而不是补充缺省规则，所以同时也从 `''` 或 `[]` 起步的 kind（metadata 各 kind）必须一并认出这些形状，纯空白字符串同样算未填写。持有树的 kind（`elementMatch`）的空白就是其谓词的空白：谓词里没有任何有效叶子——没有条件，或每条条件本身仍未填写——即为空白，由 `isBlankFilter` 按与外层同一条规则判定；
- **`elementMatch` 的谓词编译时字段从数组内部起名**：Wow 读 `ELEMENT_MATCH` 谓词里的字段是相对元素的（`sku`，不是 `items.sku`——那会被当成 `items.items.sku` 去找），而配置从根写全名，所以编译前把谓词按容器前缀改写一遍，再对元素自己的字段声明编译；元素的元素由它自己那次编译再剥一层。校验、描述与空白判定仍按全名，那是条件面向用户的写法。（见 test/elementMatch.test.ts「compiles a predicate onto the array, its fields named from inside it」）
- **元素里的检索**（N4）：谓词里不收 Wow 所说的根过滤——元数据条件与不点名字段的检索问的是整条记录（`filter.element.root-filter`）；唯一的例外是元素自己声明的 `search` 字段，它的 `searchFields` 点名元素的字段，编译成 `ELEMENT_MATCH` 里一条带 `fields` 的 `SEARCH`，字段相对元素（元素的元素相对里层那个）；描述照常读作「明细 有一项满足 搜索货号 tea」。服务端做不做得到由描述说（[capabilities.md](capabilities.md) 4.2），根上与聚合元素的闸门里都不会出现它。（见 test/elementSearch.test.ts「a search inside an element (N4)」）
- 字段未知、kind 未注册或操作符不受支持的叶子不算空白，否则会藏掉 `validateFilter` 该报的问题。不需要输入的操作符（`IS_NULL` 一类，kind 把其编辑器声明为 `none`）永远不算未填写，否则条件会被当成空值丢掉。（见 test/filter.test.ts「unfinished conditions」）

## FieldKind 与时钟

`FieldKindRegistry` 是 filter 的核心扩展点，见 [extension.md](extension.md)。相对时间条件在 `compile*` 中依据注入的 `ctx.now` 求值，纯内核不读系统时钟。「过去／未来 N 天、周、月」按那个时区的**日历**走（`filter/time.ts` 的 `relativeWindow`：在日期上加减，再在时区里取零点），跨夏令时的窗口两端仍是当地零点——在带偏移的时刻上加减会留着旧偏移，纽约、柏林的边差一小时；仪表盘的「上一周期」（`runtime/dashboard/anchor.ts` 的 `periodBefore`）用的是同一个（第二轮评审 R2-20，test/filterTime.test.ts、test/boardAnchor.test.ts）。

**「早于现在」「晚于现在」不用 `ctx.now`**：`date`／`datetime` kind 的 `BEFORE_NOW`／`AFTER_NOW`（Wow 的 N6，服务端 9.2.0 起）原样编译成 `filter.beforeNow`／`filter.afterNow`，「此刻」由服务端在每次查询时读自己的时钟，所以存下的「已超时」不会过期，也不取决于哪台浏览器的钟。两者都是严格的（`<`／`>`），要含那一刻就写 `nor` 包住另一个（「未超时」= `NOR BEFORE_NOW`）。它们与 `IS_NULL` 一类一样不读叶子的值，编辑器是 `none`，摘要只说操作符（「到期时间 早于现在」）；条件本身不带单位：服务端按字段在查询 schema 里声明的存法写出那一刻（秒存的按秒，其余按毫秒）。偏移（`-PT30M`）暂不开放：还没有要它的视图。（见 test/fieldKinds.test.ts「compares with the service's clock」、test/nowConditions.test.tsx）

**「距另一时刻」是时间字段自己的条件**（N3）：`date`／`datetime` kind 多一个 `EXPRESSION` 操作符，值是 `DurationFilterValue`——`{ from: 早一点的时刻, comparison: GT|GTE|LT|LTE|EQ|NE, value: 数, unit: SECOND|MINUTE|HOUR|DAY }`，叶子的字段是晚一点的时刻，编译成 Wow 的 `EXPRESSION` 过滤：`DATE_DIFF(from, 叶子字段, unit) comparison value`（`filter/kinds/duration.ts`）。任一时刻缺值的记录不算。准入按条件所在的那组字段查 `from`：不在其中（`filter.value.duration-from-unknown`）、不是时刻（`…-from-not-time`）、就是字段自己（`…-same-time`）都报 error；没选 `from` 时是没写完的条件，不准入、不编译。它问的是两个时刻之间的差，不是字段自己的值，所以同一组里同一字段的「在本月」与它并存不算重复（`filter.field.duplicate-in-group` 跳过它）；Wow 不收 `ELEMENT_MATCH` 里的 `EXPRESSION`，谓词里的报 `filter.element.duration`，谓词编辑器也不给这个操作符（`useFilterEditor` 的 `durations: false`）。`from` 也是这个条件读的字段：`filterFields`、别名改名（`withCanonicalNames`）与分析里按作用域改名（`relativeTree`）都带上它（`durationFrom`）。摘要读作「发货时间 距 付款时间 > 48 小时」（`FilterSummaryValue` 的 `duration`）。条件编辑器只在旁边还有别的时刻时给这个操作符。（见 test/durationCondition.test.tsx）

## 日期条件：一个字符串算哪一刻

绝对日期的两条边是**存下来的字符串**，`resolveDateTimeRange`／`resolveDateTimeBound`（`filter/time.ts`）按下面三条读它，两条边各带一个 `RangeEdge`（`start`／`end`）——同一个字符串在两条边上可能是两个时刻，只有问的那一方知道是哪一边：

- **自带偏移的原样保留**：`...Z` 或 `...+09:00` 已经指定了唯一的一刻，再套一次时区就是把它挪走；
- **不带偏移的是挂钟时间**，按条件自己的 `timeZone`、没有则按 `ctx.timeZone` 解析。这是 `AbsoluteDateTimeValue.timeZone` 存在的理由，它一度被存下、被校验、然后被忽略，于是只差时区的两条条件编译成同一个查询；
- **只写了日子的那一条按区间读（D17-1）**：`2026-01-31` 作为起点是 `00:00:00.000`，作为终点是 `23:59:59.999`。`BETWEEN 01-01..01-31` 因此走完 31 号那一整天，`LTE 01-31` 不会把它自己命名的那一天排除在外；写了时刻的（`2026-01-31T15:30:00`）两条边上都是那一刻本身。

带时刻的字段（`withTime`，即 `datetime` kind）在界面上于日历旁给出时刻输入，**未填时刻存下来的就是只有日子的那个字符串**，于是走上面第三条；旧配置里只存了日子的值读法完全相同，不另作一份"保持原状"的读法。相对日期与预设不受这条影响：它们本来就是按 `ctx.now` 求出的一段区间，`BETWEEN` 取整段，`GTE`／`LTE` 取远端那一刻（见[已应用摘要](#已应用摘要是部件不是句子)）。**「至今」的预设**（D38：`weekToDate`／`monthToDate`／`quarterToDate`／`yearToDate` 与各自的 `last…ToDate`）从这一期（或上一期）的第一刻到**读的那一刻**（或上一期里同一刻：9 月 22 日 10 点往回一个月是 8 月 22 日 10 点；上一期没有的日子取它的最后一天，dayjs 把 3 月 31 日推成 2 月 28 日，所以上期同期从不比上期长）——「本月至今较上月同期」不用写两个会过期的绝对时刻（见 test/periodToDate.test.ts）。摘要侧同样分得清两者：`describeFilter` 交出的仍是存下来的字符串，带时刻的带着时刻，`/ui` 据此决定显示到日还是显示到秒。（见 test/filterTime.test.ts「a calendar day as a bound」「a bound with a time of day」）

### 求出来的那一刻按字段的存法发出

上面三条回答的是「哪一刻」，答案一律先写成 ISO 8601——时区、一天的末尾、预设都是日历问题，与存储无关。**最后一步才是存储的事**：`date`／`datetime` kind 的 `compile` 把每一条边（`BETWEEN` 的上下界、`GTE`、`LTE`、开区间退成的 `GTE`，绝对、相对、预设一视同仁）按字段的 `temporal`（[model.md#时间字段怎样存](model.md#时间字段怎样存)）写出：`epoch` 写成整数——毫秒是 `Date.parse` 的值，秒向下取整（闭区间上界是区间最后一毫秒，它所在的那一秒仍在区间内，所以两条边都取下整）；`date` 原样发 ISO 文本。解析不出时刻的文本原样放行：校验早已拒绝它，编译保持全函数。

这一步缺席时的样子是在真实的 Wow 补偿服务上量出来的：`eventTime` 在查询 schema 里是 `valueTypes: ["INTEGER"]`、`semanticType: TEMPORAL_EPOCH / MILLISECONDS`，而引擎发的是 `"lowerBound":"2026-09-19T16:00:00.000Z"`，每一条日期条件都被 `QuerySchemaValidation: Filter value does not match [eventTime]` 以 400 拒绝；改发毫秒后，一个绝对日、`lastMonth`、`thisMonth`、`yesterday` 的计数都与同一时区的 `DATE_HISTOGRAM` 桶相等。

这条规则落在 kind 的编译里，所以经由它的路径都自动遵守：元素字段在 `elementMatch` 里按**元素自己的**声明编译；分析追问把 DATE_HISTOGRAM 桶还原成带 `Z` 的 ISO 绝对区间（下文「分桶的反向映射」），编译时同样按字段写成整数。读回来的方向不变：单元格、导出、记录内核的最早／最晚都经 `readInstant`，数字、数字串与 ISO 文本一样读。（见 test/temporal.test.ts）

## 数字条件：source 精确读的字段保留数字原文（#9015）

`number` kind 的一个值是 `number`，或者一个数的精确文本（来自 `@ahoo-wang/wow-client/dsl` 的 `isExactNumberText`，不带指数、整数与小数各至多 400 位，与 `@ahoo-wang/wow-client` `decimalText.ts` 的 `MAX_PLAIN_DIGITS = 400` 对齐——`parseJson` 对标记为精确数的指数记法如 `1E-7`、`0E-8`、`1.2300E-8`、`1E-350` 按 `plainNumber` 保留标度展开成普通小数；309–400 位整数等超出 IEEE-754 双精度范围的数仍作为精确文本保留，显示时按原数字串输出而不经会溢出成 `∞` 的 `Intl.NumberFormat`，而 `finiteNumberOf`、`measuredNumber` 以及页均值/推导/同比等双精度计算对这类溢出文本返回 `undefined`/`null`、绝不产出 `Infinity` 或 `NaN`，使单元格、筛选、汇总与分析都能一致安全地处理）。**double 装得下的文本就是那个数**（同源的 `doubleHolds`：`Number(text)` 写回去是同一个十进制值，`'42'`、`'12.50'`、`'0.1'` 都是），**只有装不下的才留成文本**（`'9007199254740993'`、多于 double 位数的小数）。编译按 `readNumber` 发：装得下的发 `number`；装不下的，在 source 精确读这个字段时发文本，wow-client 的 `filterNumbers` 按它写成它拼出的那个数；别的字段经 `finiteNumberOf` 发有限数（溢出时为 `undefined`）。所以看板点一根柱子交来的 `'42'`（`int64` 字段被标 `true`，每个值都是文本）发 `42`，`9007199254740993` 原样到线上；不再报 `filter.value.expected-number`。`BETWEEN` 的先后按十进制比（`compareNumbers`），只差 double 精度以外的两条边分得出先后。摘要写在线上的那个值，不写舍入后的数。

**哪个字段被精确读，由 source 说**：`ViewSource.readsNumberExactly(path)`（wow-client 的 `QueryModelClient.readsNumberExactly`，按它的 marks；数据集的客户端按读到的描述符）。引擎每次收窄定义时（`SourceCapabilities.effective`，`runtime/exactNumbers.ts`）给每个 `number` 字段（元素里的按 `数组.元素`）写 `FieldDefinition.exactNumbers`：描述符说它的值只有 `integer` 的写 `'integer'`，说了别的（`decimal`、混合）写 `'decimal'`，没描述这个字段（或没有描述符）时照定义写的，定义也没写就是 `'decimal'`；source 不精确读的去掉定义给的标记；不答这个问题的 source（手写的）照定义。没变时还回同一个定义对象。

**编辑器按字段分**：`'integer'`（ID、计数，过 2^53 是真实情况，分组是噪音）给一个只收整数数字的框（`DigitsInput`）：可选的一个前导负号（连字符减号、减号 U+2212 或它的全角形），加十进制数字——ASCII，以及任何文字的数字、全角数字，按 Unicode 数字值一一换成 ASCII（`asciiDigits`：Unicode 把每种文字的数字放在从 0 起连续的十个码位里，相邻的也是整段相接，所以一个数字的值是它离前面连续数字的起点多远、取模十；不用文字表，也不用语言表）。只有**粘贴**时先去掉空白与界面语言的分组符（`Intl` 写数时用的那个）。别的一概不收：任何文字的小数符、指数、加号、第二个负号、空格、格式符。**不收的键，框里的字原样不动**，从不把数改成另一个数（`1.5` 不会变成 `15`）；粘贴两步去掉之后还有不收的字，整段不收。只有负号时原值不变、空框是没有值，与数字框一样；输入法组字时不读，组好了按同一条规则读，不收时回到组字前框里的字。框里显示打进去的字，不改写；外来的值写全部 ASCII 数字、不写指数。不步进不分组；iPhone 的数字键盘没有负号，那里用文本键盘。`'decimal'` 给同一个框的小数版（#9959）：同样的负号与数字，再加至多一个小数符——界面语言的那个（`decimalMarkOf`，`Intl` 写数时用的），值里写成 `.`（`decimalDigits`）；别的语言的小数符、分组符、指数、加号、百分号都不收。粘贴先去掉空白与放对了位置的分组符（只在小数符之前）。double 装得下的发 `number`，装不下的发原文（`exactValueOf`），所以打 `9007199254740993` 或 `0.12345678901234567891` 发的就是它，不再被 Base UI 截成 ±(2^53 − 1) 或舍入成另一个数。末尾只有小数符时原值不变，与只有负号一样；外来的值用界面语言的小数符显示。字段框装不下的外来值——`'integer'` 上不是整数的值，`'decimal'` 上语法写不出的值——原样只读显示（`HeldNumber`），带清除的 ×，Delete／Backspace 也清除；清除后字段的框接手、拿到焦点；条件里的值与框里显示的从不不一致。列表（`IN`／`NOT_IN`）的芯片与看板选项不按任何语言读：精确读的字段上只收 JSON 数的文本（`isExactNumberText`），按 `readNumber` 读——double 装得下的是那个数（点进来的 `'42'` 与打的 42 是同一个值），装不下的留原文；`+5`、`.5`、`007`、`1,5` 不收。别的字段照 `main` 用 `Number()`。仪表盘筛选的选项列表同样按 JSON 数的文本读、留原文，看板自己的数字筛选按 `'decimal'` 编辑，交给每个面板的字段各自按自己的 source 读。**仍按 `main`**：一个数以文本存进视图、后来字段不再被精确读，发它读成的数；舍入后存下的旧值丢掉的位数找不回来。存下来的视图：double 装得下的值仍是 JSON 数字，旧视图读进来发出的字节不变；只有精确字段上装不下的新值存成 JSON 字符串。（见 test/typedExactNumbers.test.ts、test/exactNumberFields.test.ts、test/exactNumberInput.test.tsx、test/exactNumberValues.test.ts）

## 软删除口径（D17-2）

`deletion` kind（`filter/kinds/deletion.ts`）编译成 Wow 的 `DELETION` 根筛选：`ACTIVE`／`DELETED`／`ALL` 三个值原样成为 `state`，别的值以 `filter.value.expected-deletion-state` 拒绝；空值走「未填写的条件不是错误」那条路——`compileFilter` 丢掉它，查询里没有 `DELETION`，源按自己的缺省只回未删除的记录。三种口径因此都有确定的查询：缺省与显式 `ACTIVE` 是同一个查询，只差前者是「没人写」。`impliedDeletion(fields, trees, kinds)` 回答「哪些声明了的 deletion 字段在这些树里都没被作答」，给已应用条说缺省口径用；它读的树与 `describeFilter` 描述的是同一批（跑出结果的那份自有条件、宿主的作用域）。作为根筛选，它在元素谓词与元素筛选里被 Wow 拒绝，与其它元数据种类相同。（见 test/deletionKind.test.ts）

## Record 内核的规则

`validateRecord` 先检查骨架：`sort` 必须是数组且每项是带字符串 `field` 的对象，`table.columns` 同样，`card` 必须是对象且 `title` 为字符串、`fields` 为字符串数组，`summaries` 若存在必须是数组且每项带字符串 `field` 与 `fn`，否则以 `record.sort.invalid`／`record.table.invalid`／`record.card.invalid`／`record.summaries.invalid` 在出错路径报 error，共享配置的 Issue 照常保留，其余规则不再运行。骨架完好时的规则：

- `layout` 在 `RecordCapability.layouts` 之内；
- `table.columns`、`card.title`／`fields`／`image` 引用的字段都必须存在且不是无字段种类（`record.field.not-a-column`）；
- `table.columns[].field`、`sort[].field` 与 `summaries[]` 的字段-函数对都不得重复，在第二次出现处报 `record.column.duplicate`／`record.sort.duplicate`／`record.summary.duplicate`；
- `pageSize` 为不超过 `RuntimeLimits.maxPageSize` 的正整数；
- `sort[].field` 必须存在且 `sortable` 为 true，游标模式下 `sort.length` 不超过 `MAX_CURSOR_SORT_FIELDS − 1`（31）：Wow 的上限是 32，行键占掉一格（`maxSortFields`）；
- `kanban` 若存在必须是对象、`lane` 为字符串、`hidden` 若存在为字符串或数字的数组（`record.kanban.invalid`，属骨架）；`layout` 为 `'kanban'` 时必须有 `kanban`（`record.kanban.missing`），`lane` 必须是已声明的、带 `options` 的 `enum` 字段（`record.field.unknown`／`record.kanban.lane-not-enum`），且不是对助手隐去的敏感字段（`sensitivity` 为机密级别或带 `mask`，`record.kanban.lane-sensitive`：看板的分栏会显示每条记录的值；默认看板也跳过这样的字段），显示的栏（选项减去 `hidden`）不超过 `MAX_KANBAN_LANES`（`record.kanban.too-many-lanes`）。`layout` 不是 `'kanban'` 时 `kanban` 只查骨架：存着的那一半等切回来再判，与 `card` 在表格布局下照样存着同理；
- 每个 `summaries[]` 的函数必须出现在该字段的 `summary` 集合中。（见 test/record.test.ts「validateRecord」「a record config that lost its shape」）

**排序以行键收尾，分页才不重不漏**（2026-09-22 生产复审；#9479 修订方向）。`compileRecord` 把配置里的 `sort` 原样编译，再在末尾追加 `{ field: rowKey, direction }`——方向跟随主排序（`sort[0].direction`，无排序时为 `ASC`），**分页与游标两种查询都加**，一条规则；配置的 `sort` 里已经有行键（哪个方向都算）就不加，因为那个顺序已经是全序。原因是实测：对真实的 Wow 补偿服务按默认的 `eventTime DESC` 逐页翻，许多失败执行的 `eventTime` 精确到毫秒都相同，50 个页边界里有 15 个落在相同时间戳上，30 页 × 20 行的扫描 12 次里 11 次出现**同一行出现在两页上**（于是另一些行哪一页都没有）；追加行键后 12 次里 0 次。方向跟随主排序，是为了让倒序主排序（如 `lastEventTime DESC, aggregateId DESC`）与 MongoDB 的 `@QueryIndex`（如 `{ tenant_id: 1, lastEventTime: 1, _id: 1 }`）保持全向一致，允许反向索引扫描而不触发全量内存 `SORT`。Wow 服务端的查询网关只给游标查询补唯一排序键，分页查询不补，别的后端更不一定补，而导出也是按页码翻的——一份文件可能重复一些行、漏掉另一些。所以一致性归引擎：行键按定义唯一，以它收尾的排序对任何后端都是全序。

- 行键因此**必须可排序**，准入以 `definition.record.row-key-unsortable` 拒绝不声明 `sortable: true` 的行键（见「定义准入」）；
- 这个收尾键是**查询的，不是用户的**：配置里存的仍是用户选的排序，表头的 `aria-sort`、排序位次、工具栏的「… ↓ +N」都读配置而不读编译结果，所以没人选过的行键不会在界面上以排序的身份出现；
- 游标模式下它占 Wow `MAX_CURSOR_SORT_FIELDS` 的一格，用户可选的上限因此是 31（`maxSortFields`）。

（见 test/stableOrder.test.ts「the row key breaks ties」、test/definition.test.ts「refuses a row key the definition does not declare sortable」、test/stableOrder.test.ts「a sort that ties, paged by index」与 test/recordWorkbenchInteraction.test.tsx「keeps the tie-breaking row key out of every sort control」）

## 看板视图：一栏一条查询

看板视图（`layout: 'kanban'`，[D83](decisions.md#d83-记录视图的第三种布局看板视图2026-10-10)）的问题不是「一页」，是「每一栏的第一页」。规则都在 `record/kanban.ts`：

```ts
kanbanLanes(def, cfg): KanbanLane[]                         // 显示的栏：分栏字段的选项按定义的顺序、减去 hidden，末尾一栏「其他」（value: null）
foldedLanes(def, cfg): number                               // 收起了几栏：分栏字段的选项里在 hidden 中的
laneConfig(cfg, lane, def): RecordViewConfig                 // 这一栏的问题：视图的条件 AND 这一栏的条件（选项栏 IN [值]，「其他」NOT_IN 全部选项），其余成员不动
compileKanbanCounts(def, cfg, kinds, ctx): AggregationQuery | null   // 各栏的条数与汇总：terms(分栏字段) 分组，COUNT 加配置的汇总，条件 AND IN [显示的选项栏值]
projectKanban(def, cfg, pages, counts, limits): RecordProjection     // 每栏投影后合成一份：rows 按栏的顺序接起来，lanes 记每栏的行键、条数、汇总与下一页
appendLane(def, cfg, view, laneId, page, limits): RecordProjection   // 「加载更多」：这一栏的下一页接在后面，其余栏原样
```

- **栏的条件是引擎的，不是用户的**：它在 `laneConfig` 里并进条件树（`mergeFilters`，与宿主注入的范围同一种合并），走 `enum` 种类同一套编译，不经准入——它不在配置里，用户看不到也改不了。筛选摘要、「已修改」、保存读的都是视图自己的条件。
- **栏的身份是选项的值**：`lane.id` 是 `option:` 加上值的 JSON（数字 `1` 与字符串 `'1'` 是两栏），「其他」是 `other`。「加载更多」按 id 找栏，栏的顺序变了也找得对。
- **一条记录只在一栏**：选项栏互斥（`IN` 一个值），「其他」是它们的补集；投影仍按行键去重——加载更多之间一张卡换了栏，后来的那一页不会让它在新栏里出现两次，留在先到的那一栏，刷新后归位。
- **条数**：`counts` 按分组别名读回每个选项栏的 `COUNT` 与汇总（`projectSummaries` 的 `total`，一栏一行）；没有聚合（失败、或这一栏不在结果里——聚合里没有的组就是零条）时选项栏读 0。「其他」不在聚合里，条数取分页源这一栏的总数，游标源为 `null`（界面写已载入的张数，`hasNext` 时加「+」）。聚合失败时选项栏同样退回分页源的总数、游标源的 `null`。
- **每栏的分页**：栏的 `next` 是这一栏下一页的目标（分页源 `{ index: n + 1 }`、游标源 `{ cursor }`），没有下一页为 `null`。`view.paging` 说的是整个看板视图：总数、页数与游标只属于各栏，它都不给，`hasNext` 说有没有哪一栏还有下一页。读它的地方（导出窗口、结果的播报、AI 工具）因此与遇到不报总数的数据源时说法一样，不会把一栏的条数说成全部。
- **一页要哪些字段**照「一页要哪些字段」：定义提供卡片或看板视图时都要卡片的标题、图片与正文字段（`recordProjection`）。**分栏字段也要**：栏的条件虽已说了它的值，但宿主的换栏规则（`RecordAction.moves` 的 `available`）与卡片菜单里「除了这一阶段」的选项读的是行上的值，不要回来就读到 `undefined`、把每一栏都判成不能去。
- **查询的重量**按最重的那一栏称——「其他」栏的 `NOT_IN` 带着全部选项（`weightIssues`）。

（见 test/kanban.test.ts）

## 一页要哪些字段

一份 Wow 快照是整份文档，而文档里装的远比任何人看的多：一条执行失败带着它自己的异常栈，每行几 KB。对补偿服务实测（2026-09-22，`execution_failed` 65 万条，100 行一页，按 `eventTime` 倒序）：**整份要 808 KB、约 2.9 s；只要视图显示的字段 46 KB、约 1.6 s**（只算表格列是 28 KB）。所以记录查询不再要整份文档，`compileRecord` 两种分页都带 `projection: { include }`，由 `recordProjection(def, cfg)` 从**执行时的配置**算出：

- **行键**——一行是谁：选择、行的 React key、每一个动作都读它；
- **表格的可见列**，以及定义提供卡片布局时**卡片的标题、图片与正文字段**。两种布局都要，不管当前是哪一种：表格／卡片是展示成员（`RECORD_PRESENTATION_MEMBERS`），两种布局画的是同一次查询的同一批行，切换当下即完成、不跑查询；只要当前布局的字段，切过去的那一刻卡片就是空的，得等第二次查询。多要的只是卡片那几个字段（默认 `defaultCardFields` 个），省下的仍是整份文档；
- **数组对象的一列只要元素标题**：声明了 `elementTitle` 的数组字段显示时（表格列或卡片字段），要的是 `字段.标题`（如 `body.bodyType`），不是整个数组——单元格、卡片、CSV 都只读标题，而元素的其余部分往往是这一页的大头：事件流的每个事件带着载荷与堆栈，实测补偿服务一页 100 条**只要标题 10 KB，要整个 `body` 860 KB**。没声明标题的数组按元素个数读，要整个数组；宿主在 `rowFields` 里点名整个数组时整个要回来（下面的祖先规则会丢掉 `body.bodyType`）；详情是另一条整条查询，不受影响。（见 test/recordProjection.test.tsx「asks for a shown array of objects by its element titles」）
- **排序字段**：Wow 自己的后端会为游标补上排序值，但 `ViewSource` 是谁都能实现的端口，按最后一行算下一页游标的数据源要在行里找得到它们。排序只给行排次序、不读行，所以它按视图读这个字段的读法要：数组对象只要元素标题（上一条），不因排序整个要回来——列隐藏了也一样（#9044；Wow 的描述从不给数组游标排序）。（见 test/recordProjection.test.tsx「a sort naming a shown array of objects」）；
- **除 `COUNT` 外每个汇总的字段**：「本页」那一行是屏幕上的行加起来（`pageSummaries`），全范围聚合失败时汇总行也退回它；`COUNT` 数的是行，不读值。全范围那一份走自己的聚合查询，不需要行里的字段；
- **`RecordCapability.rowFields`**：宿主自己的代码要从行上读、而视图未必显示的字段——行动作按 `state.isRetryable` 决定给不给「重试」、批量动作、自定义单元格。它写在定义里、写一次，准入时逐项对照已声明字段（[定义准入](#定义准入)）。**没有"有动作就整份要"这种隐含规则**：整份文档正是那 808 KB 的来源；宿主读了没声明的字段，读到的就是 `undefined`，这是要在定义里补一行的信号。

隐藏的列不画、不导出，所以也不要；把它重新勾上是一次 `edit` 加 `apply`（`setColumns`），带回这一列的那次查询同时带回它的值。卡片设置（`setCard`）同理。导出（`runtime/exportRows.ts`）走同一个 `compileRecord`、同一份已应用配置，所以导出的就是用户选的那几列——宿主自己的 `deliver` 拿到的行也只有这些字段。

只要定义声明过、且行里真有值的路径：配置来自存储，不可信；无字段种类的名字是句柄不是路径，要了也不会回来；行键总是路径。一条路径的祖先已经在要的时候丢掉它——祖先会把它带回来，而 MongoDB 把两者同时出现当作路径冲突拒绝。嵌套路径原样写（`state.error.errorCode`），Wow 返回的是只含这些叶子的嵌套对象，`recordValue` 照常按段读。（见 test/recordProjection.test.tsx「recordProjection」「compileRecord carries the projection」「RecordCapability.rowFields admission」「the query a view runs」）

## 导出序列化

`serializeCsv(rows, columns, format, options?)`（`record/export.ts`）是纯函数：表头是给过来的列的标签、顺序就是给过来的顺序（也就是投影后的可见列），每格的值由 `recordValue` 按 Wow 查询路径取出，再交给**调用方注入的** `format(value, column)` 读成文本。它把每格的值与文本一起交给 `writeCsv(header, rows, options?)`——**所有导出共用的唯一写手**，包内部件、不从入口导出（宿主要的只有 `serializeCsv`）：记录视图的行走 `serializeCsv`，分析的组（`ui/analysis/exportOffer.ts` 的 `analysisFile`，格子已按表格读好）直接走 `writeCsv`，所以转义与公式规则只有一份。包内没有 XLSX 写手，导出只有 CSV。

- **格式化注入而不是在这里决定**：枚举的标签、时间的时区、数字的格式都是 `/ui` 的答案（`cellText`），内核没有目录、没有语言、也没有渲染器，读法写在这里就等于第二份读法；
- 按 RFC 4180 转义：含 `,`、`"`、`\r`、`\n` 的字段加引号、内部引号翻倍，记录以 `CRLF` 结尾（含最后一条），前面加 UTF-8 BOM（`CSV_BOM`）——没有它 Excel 会按机器的 ANSI 代码页读，中文全成乱码；
- **公式缺省中和**（[D37](decisions.md#d37-导出文件缺省中和公式2026-09-24)，修订了原先的「值原样写，不改写」）：文本以 `=`、`+`、`-`、`@`、制表符或回车开头的格子，前面加一个单引号 `'` 再转义（OWASP CSV Injection），表头的列名也算——列名来自定义。两种格子不动，因为表格软件只会把它们读成数、不会求值：**数字本身的格式化读法**（`CsvCell.numeric` 为真，或直接调用 `serializeCsv` 时值为 `number`／`bigint` 且文本确实是带符号的格式化数字——负金额「-$1,204.50」、百分比「+3.5%」照写；数字 ID 的引用名或数值枚举的选项标签不是数字读法，以 `=`、`+`、`-`、`@`、制表符或回车开头时照样加单引号，#8455），以及**文本就是一个纯数**的（可选正负号、数字、一个小数点、指数，比如文本字段里的「-12.5」）——给它们加单引号只会让文件与屏幕不一致，换不来任何安全。纯数的判定故意窄：带千分位、货币、空格或运算符的都不算，照样加单引号。`options.neutralizeFormulas: false` 关掉，只给文件不进表格软件的宿主（把 CSV 当数据读回的管道）；缺省、`true` 或别的值都是开；
- **读法来自描述语义的数写原数**（[D50](decisions.md#d50-金额与小数按描述的语义读2026-09-25)）：`csvCell` 对带 `numeric` 的列写数本身；金额的币种由 `/ui` 在它后面另起一列（「{列名}（币种）」），分析导出同样；
- 零行时只有表头。`format` 由宿主提供，因此返回值再被强制成字符串：`undefined` 写成 `undefined` 这个词，是表格从没显示过的值。（见 test/recordExport.test.ts「serializeCsv」「formulas in an exported file」）

## Analysis 内核的规则

**命名只有一条规则**：读是 `is…`（`isStacked`、`isFormula`），写是 `with…`／`without…`——交回一份改过的新值（`withStacked`、`withSlot`、`withMovedTo`、`withStageOrder`、`withElements`、`withLevel`、`withoutLevelsFrom`、`withHavingRows`），推导是名词（`…Of`、`…Rows`、`nextExpansion`）。不用过去分词给写起名：placed、expanded 这样的名字摆在 `isStacked` 旁边读起来像判断，而它们其实是在改东西。

**分桶的反向映射**（`analysis/drill.ts`，K1／K6）：`drillGroups(config, fields, kinds, row, ctx)` 与 `drillRecordConditions(config, fields, kinds, drilled)` 把结果的一行还原成选出它背后记录的条件——TERMS 是一个值（kind 有 `EQ` 用 `EQ`，否则用它的「其中之一」：枚举 `IN [v]`、引用 `IN { items: [{ id, label }] }`；空字符串是 `IS_EMPTY_STRING`，因为 `EQ ""` 算没填完、会被丢掉，查出全部记录（#10406）；空桶与 `missingKey` 哨兵：列表种类或按描述标了 `FieldDefinition.list` 且字段收 `IS_EMPTY` 的（如引用列表）是 `IS_EMPTY`（发出「为空或空列表」，覆盖缺字段、`null` 与空列表，#10510），其余是 `IS_NULL`；只含 `null` 元素的列表（如 `[null]`）服务端也数在这一组里，但没有筛选算子问得到它——`IS_EMPTY` 问的是空列表或空值——所以这类记录会计入分组计数、不会在追问打开的列表里出现），HISTOGRAM 是半开区间 `GTE key` + `LT key+interval`，DATE_PART 没有反向映射（「每个周一」不是一段时间，条件存不下它），含它的一行交不出条件、`drillGroups` 返回 `null`，DATE_HISTOGRAM 是 `bucketRange(unit, start, timeZone)` 给出的 `[start, 下一桶起)` 写成 `BETWEEN`、上界减 1ms（给日期加 `LT` 会波及所有日期编辑器；一毫秒比一个控件便宜）。桶在分组自己的 `timeZone`、没有则 `ctx.timeZone` 里推进：日历单位按该时区的挂钟走（跨夏令时的那一天按日历长；零点被夏令时跳过的那一天从跳变的那一刻起，前一天也止于那一刻，与 Wow 的 `DateBuckets` 同一条：圣地亚哥 2025-09-07 的日桶从当地 01:00 起，见 test/analysisDrill.test.ts、test/analysisChartGaps.test.ts），时钟单位按长度走。**展开了一层 elements 的分析**（[D38](decisions.md#d38-分析视图补上零售场景的五项能力2026-09-24)）：分组是那一层元素的字段，记录视图看的是根文档，所以一行交出的是**一个**元素匹配——`{ field: 〈数组〉, operator: "ELEMENT_MATCH", value: 〈这一层自己的闸门 + 各维度的条件〉 }`：选出「有一个元素是这一组」的单，而不是「各个元素凑起来是这一组」的单；闸门与某个维度约束同一个字段时（一个组里同一字段只许一对上下界），闸门在匹配里自成一组（`drillRecordConditions`，见 test/elementDrill.test.ts）。数组的字段不许元素匹配（定义没给它 `ELEMENT_MATCH`）时交不出，返回 `null`。**展开了两层及以上**时维度照样命名（`drillGroups` 按最内层元素的字段、`drilledFields` 按链逐层拼出全名），但对根文档的条件够不到那一层：`drillConditions` 返回 `null`，`drillGap` 说 `nested-elements`，追问菜单留着「查看这些记录」、置灰并写原因。**每一条都照字段收得下的样子交**（`asTaken`，`analysis/drillValue.ts`，#10512）：按写出来的那样；定义只给了 `IN` 的，`EQ v` 写成 `IN [v]`；都收不下就是没有这一条——操作符被定义裁掉（时间桶要 `BETWEEN`、数值区间要一对界）、枚举的选项里没有这个值，或标了 `FieldDefinition.list` 却不收 `IS_EMPTY` 且没有 `emptyIsMissing` 的字段上的 `IS_NULL`（有 `emptyIsMissing` 时 `IS_NULL` 同样匹配空列表；没有时会静默漏掉空列表，#10510）。收不收由 `validateFilter` 说，与打开的视图准入是同一个判法。有一条收不下，整组就交不出：`drillRecordConditions` 返回 `null`，要带条件的追问一项也不给（在这之前打开的是一个被拒收、只有一句 issue 的视图）；`drillGroups` 与 `drillSpan` 照样命名这一组，板子的点击从它们读一个维度的值，用不着字段收条件。带到别的数据集（`crossDatasetDrillConditions`）按目标的字段判，收不下的一组进 `unmatched`；点击去另一个视图（`groupsOnto`）按那个视图的字段判——落在不收 `IS_EMPTY` 且无 `emptyIsMissing` 的列表字段上的 `IS_NULL` 返回 `null`、不打开视图（因为目标视图会收下 `IS_NULL` 并静默漏掉空列表），其余收不下的照原样带过去，由那个视图说它拒收了什么——丢掉它，打开的就比点中的多。（见 test/drillAsTaken.test.ts、test/drillEmptyList.test.ts、test/entityAndCrossDataset.test.ts、test/dashboardPress.test.ts、test/dashboardPressEmptyList.test.ts）**一段桶**（D33 Q52：时间轴上框出的一段，或表格里按住 Shift 选的两行）由 `drillSpan(config, fields, kinds, first, last, ctx)` 读回：日期维度从较早那一桶的起点到较晚那一桶的终点写成**一个** `BETWEEN`（终点同样由 `bucketRange` 在分组自己的时区里推，跨夏令时按日历长），两端同值的维度照样收窄成它的条件，两端不同或有一端没有的维度（框选不带拆分那一维）不收窄；一个日期维度都没跨时是两组而不是一段，返回 `null`。它不在根入口上：只有追问控制器与板子读它（见 test/analysisSpan.test.ts）。`drillFilter(applied, conditions)`（`analysis/drillFilter.ts`，与 `narrowsTo` 同住）：分析视图已应用的树是简单树就平铺成一个「都满足」组（记录视图因此以简单模式打开），否则嵌套。**这一行的维度就是范围已经约束的字段**时（按日分组、范围是「2025-10-15 至 11-20」；按状态分组、范围是「状态 属于 A、B」），平铺会让一个组里同一字段出现两次，那是准入拒收的（`filter.field.duplicate-in-group`），视图就停在没查询的空白上：范围那一条是定了时区或偏移的绝对时段、且整个装得下这一行的时段时，这一行的条件**顶替**它（说的是同一批记录，仍是简单树）；否则（相对／预设的时段随时钟走、只盖住一部分、状态列表、数值界）这一行在那个字段上的条件**自成一个「都满足」组**放在范围旁边——两者都成立，精确，按高级模式打开（`withFilterMode`）。**一起来的几条在同一个字段上**时也一样（`joined`，#10512）：两个维度分在同一个字段上（月与日），或板子的筛选与点中的一组交给同一个视图，第二条自成一个「都满足」组；元素匹配里、高级树旁边都照此办。顶替只对原来的范围，不对一起来的另一条——打开的视图按每一条认自己的名字（`narrowsTo`）；一起来的一条下界与一条上界是一对（准入的 `boundPair`，先后不论），仍在一组里。（见 test/drillSameField.test.ts）内核只交出条件（K6），开什么视图、带什么列由 `react/useWorkbench.ts` 与 `defaultRecordConfig` 合成，因为 `analysis` 与 `record` 互不引用。

留在分析视图里的那两问（D20 追问）也在这里，交出的同样只是一份配置补丁，由运行时 `edit` 后 `apply`：`focusOn(config, conditions)` 把这一行的条件加进范围（`drillFilter` 的平铺／嵌套规则，因此简单树仍是简单模式，已经进阶的才留在进阶）；`splitBy(config, conditions, group)` 在此之上把维度整个换成 `group`——同一个问题换一个维度问，不是多分一层——并且把**指名旧别名的东西一起放掉**：`top` 拿掉（只剩一个维度时没有组内可排名，#10771）、`sort` 清空、`table.columns` 清空（表的其余设置留着）、`chart` 过一遍 `fitChartSlots` 重新配槽，否则那份补丁一跑就会被 `validateAnalysis` 以别名未知／分组不足／分组未消费顶回来。`groupFor(field, offered, kind)` 是"这个字段当维度长什么样"：能按值就 `TERMS`，否则 `DATE_HISTOGRAM`，再不然 `HISTOGRAM`——它只挑类型，形状（哨兵桶、日期单位、区间宽度）出自唯一的构造器 `groupOfType`；别名用的是 `aliasOf(field, 'group')`，与新配置第一个维度的别名同一个写法，所以拆出来的视图存得下去。（见 test/analysisDrill.test.ts「bucketRange」「drillConditions」「drillFilter」「focusOn」「splitBy」「groupFor」）

规则按族分文件，`analysis/validate.ts` 只说它们跑的顺序：骨架 `validateShape.ts`、元素域 `validateElements.ts`、分组 `validateGroups.ts`、指标 `validateMetrics.ts`、别名 `validateAliases.ts`、having `validateHaving.ts`、组内 TopN `validateTop.ts`、排序与表列 `validateSort.ts`、上限 `validateLimits.ts`、图表 `validateChart.ts`；被它们共用的是预算 `budget.ts`（深度与节点数）、表达式走查 `expressions.ts` 与查询内筛选 `queryFilter.ts`（指标位与元素位）。加一条分析规则，先看它属于哪一族。

`validateAnalysis` 的规则：

- 别名在 groups 与 metrics 之间唯一，且必须是单段（不含 `.`）、不以保留前缀 `__wow` 开头、也不以保留币种伴随后缀（`__currency`、`__currencies`、`__currencyMissing`）结尾（否则报 `analysis.alias.reserved`），并且必须匹配 Wow 的查询字段单段语法（否则报 `analysis.alias.invalid`），与 Wow 的 `aggregationAlias` 一致；
- `sort` 只能引用已存在的 group 或 metric 别名，`having` 只能引用不是「一条记录的值」（`ANY`、`FIRST`、`LAST`，`isValueMetric`）、也不是时间点（见下「时间的最早与最晚」）的 metric 别名（前者 Wow 协议不支持，后者没有谁会键入的那个数）；
- 二者都要求至少一个分组，无分组时分别报 `analysis.sort.requires-group` 与 `analysis.having.requires-group`，与 Wow `aggregation.query()` 的 `validateSort`／`validateHaving` 一致，让存储的配置在准入阶段而不是服务端被拒；
- **组内 TopN**（D89，`top`，`analysis/validateTop.ts`）：数据源的能力要列出 `RANK` 并提供 `having`（否则 `analysis.top.unsupported`）；要两个及以上维度（`analysis.top.requires-groups`：只有一个维度时每组都是第一）；`within` 是其中一个维度（`analysis.top.unknown-within`）；`metric` 是能排名次的指标——记录数、数值、去重计数、百分位，不是派生指标、一条记录的值或时间点（`rankable`，`analysis.top.unknown-metric`），与 Wow 的 `RANK` 窗口同一条规则；`count` 是 1～`limit` 的整数（`analysis.top.count-out-of-range`）。编译（`analysis/top.ts`）给查询加一个隐藏的派生指标 `<指标>__rank` = `RANK(metric, within: [within], direction)`（别名被占用时接数字），`having` 变成「原来的只保留 且 名次 ≤ count」。Wow 在 `having` 之前对全部分组排名，名次并列者同名次（dense），所以并列的都留下；`narrowsGroups` 把它与「只保留」看成同一件事：结果可能少了组，缺的格子不补 0、时间轴不补窗口、拆分不并「其他」、结果标 `narrowed`。数据源答不了时它整个拿掉（`withoutUnavailable`）。（见 test/topWithin.test.tsx）
- `FIRST`／`LAST`（期初值／期末值，N1）要字段声明 `firstLast`（`analysis.first-last.undeclared`）；`orderBy` 写了就得是计数单位里的字段，展开了元素时必须写（`analysis.first-last.order-by-required`：明细项没有事件时间），根上不写即按模型的事件时间，编译时不带 `orderBy`；
- `DERIVED` 只能引用在它之前声明的、不是「一条记录的值」的 metric 别名，按 `metrics` 顺序维护可引用集合，前向引用与环报 error；引用一个时间点报 `analysis.derived.moment-operand`，公式里的日期字段报 `analysis.expression.date-operand`——两个时刻相加什么也不是，相减是一段时长，而这个引擎还没有时长的读法，只会印出一串没人要的毫秒数；
- **日期字段只有最早与最晚**：能力对日期字段（`cell ?? kind` 是 `date`／`datetime`）声明的 `SUM`／`AVG`／`STDDEV`／`VARIANCE` 由 `analysisScope` 滤掉（`model/field.ts` 的 `aggregationFunctionsOf`，与记录视图的 `summaryFunctionsOf` 同一条理由），于是准入报 `analysis.function.unsupported`、托盘的汇总方式里没有它、新配置的第一个指标也不会是它，`validateDefinition` 判「有没有可用的指标」时读的也是滤过的那一份；
- `percentile` 在开区间 (0, 100)，与 Wow 的 `aggregation.percentile` 一致，`100` 报 error；
- `HISTOGRAM` 的 `interval` 必须是大于 0 的有限数，与 `aggregation.histogram` 一致；
- 表达式中的每个 `CONSTANT.value` 必须有限（在预算准入之后递归检查普通表达式与派生表达式），与 `aggregation.constant` 一致；
- `BINARY` 的 `DIVIDE` 右侧为常量 0 报 error；
- `DATE_DIFF`（两个时刻之差，N3）要 `expressions`（`analysis.expressions.undeclared`）、单位在 `dateDiffUnitsOf` 里（`analysis.date-diff.unit-unsupported`）；两端都得是计数单位里声明了 `DATE_HISTOGRAM` 的字段（`analysis.date-diff.not-time`，Wow 就是凭这个认出一个字段存的是时刻），`expressionInput` 为假报 `analysis.expression.operand-unsupported`。它不是 `analysis.expression.date-operand` 说的那种算术：两个时刻相减的读法就是这里的时长，按单位读（`formulaFormat`：「12.5 小时」），箱线图的五个数、直方分组都能读它；
- 按表达式分区间的 `HISTOGRAM`（没有 `field`，读 `expression`）照公式的规则准入表达式、照区间的规则准入宽度；它交不出下钻条件（`drillGroups` 返回 `null`：一个算出来的数，条件存不下），展开到别的计数单位时它读的字段都还在才留下（`groupFieldsOf`）；
- **`elements` 是一条由外到内的链**（Wow 的口径，D20）：配置的第 i 层必须等于能力声明的第 i 层，可以只走链的前几层，链断在哪一层就从哪一层起不再往下判；能力从没声明过这个 path 报 `analysis.element.undeclared`，声明过但属于另一层（例如越过父数组直接展开 `lines`）报 `analysis.element.out-of-chain`；
- **展开之后，计数单位是最内层元素**，维度、指标、数值表达式与指标条件的字段只能是那一层的；根字段或外层元素字段写在这些位置报 `analysis.field.outside-scope`。例外是维度：描述符给出 `analysis.rootGroups`（Wow 9.9）时，维度可以是根字段，按元素所属的记录分组，编译时带 `scope: 'ROOT'` 并排在元素维度之前（D92）；指标、表达式与指标条件仍只认最内层（Wow 以「requires its declared element scope」拒绝，字段确实存在，所以不说「未知」）。根 `filter`（范围）反过来只认根字段——它在任何展开之前执行，要问元素里的事由 `elementMatch` 条件去问；第 i 层元素自己的 `filter` 只认该层持有的字段。（见 test/analysisCapability.test.ts「the expansion chain」「element scope」）
- `any`、`distinctCount`、`percentile`、`expressions`、`having` 等未在能力中声明却被使用报 error；
- 每个 group 的 `type` 必须在该字段的 `groups` 中，`DATE_HISTOGRAM.unit` 必须在其 `dateUnits` 中，`DATE_PART.part` 必须在 `datePartsOf` 给出的部件中（`analysis.group.part-unsupported`），`NUMERIC.function` 必须在该字段的 `functions` 中，能力未声明即报 error；
- `limit` 必须是 1～`limitBounds(...).max` 的整数，出界一律是一条 `analysis.limit.out-of-range`（带 `max`）：从前 2.5 得到的是「必须是正数」——它是正数——而 -3 与 20000 犯的是同一条规矩却听到两句话；准入、默认配置与托盘的「前 N 组」读的是同一个 `limitBounds`，界面说出来的范围就是应用被拒的那个范围。`groups`、`metrics`、`elements`、`sort` 的数量与 `limit` 始终受 Wow `AGGREGATION_LIMITS` 约束，`AnalysisCapability.limits` 只能进一步收紧（取更小者）；
- `sort[].alias` 不得重复（`analysis.sort.duplicate`），`sort[].direction` 只能是升序或降序，认不得的词不当升序猜（`analysis.sort.direction-invalid`），`DATE_HISTOGRAM.dense` 与 `DATE_PART.dense` 都只能用于唯一分组（`analysis.group.dense-not-alone`）；
- `metrics` 不能为空，报 `analysis.metrics.empty`，与 Wow `metrics must not be empty.` 一致；
- `metrics[].type` 不在六种之内报 `analysis.metric.type-unknown`，`compileMetric` 对此抛错而不发出空洞（定义准入另行检查这些上限与 `defaultLimit` 本身是正整数且 `defaultLimit` 不超过 `maxLimit`）；
- `TERMS.missingKey` 与 `DATE_HISTOGRAM`／`DATE_PART` 的 `timeZone` 若存在则不能为空白字符串，与 Wow 的 `aggregation.terms`／`dateHistogram` 一致；**`missingKey` 只能给单值字符串字段**（Wow 只允许这一种，多值／数字／布尔在 schema 校验处被拒），否则报 `analysis.group.missing-key-unsupported`。判据由 kind 自述 `FieldKind.singleString`（内置里 `string` 与 `enum` 声明它，`reference` 不声明：远端候选的 id 可能是数字），再由字段自己的 `options` 否决——一组数字码是数字字段，不管 kind 叫什么（`isSingleStringField`，`model/field.ts`；见 test/analysisValidate.test.ts「allows a missing-value bucket on single-valued text only」「gives a text dimension a bucket for the records with no value」）；
- **显示名给了就得是个词**：group 与 metric 的 `label`（`AnalysisNamed`，D20 显示名）不给则罢，给了必须是字符串（否则 `analysis.config.malformed`）且不能是空白（否则 `analysis.label.blank`）——一个空名字顶在列头上什么也没说。它是视图自己的东西，`compileAnalysis` 逐成员拼 Wow 对象，因此永远不会被发出去（见 test/analysisValidateShape.test.ts「a display name」「is admitted when given, refused when blank, and never sent to Wow」）；
- `table.columns[].alias` 必须是当前 groups 或 metrics 的别名且不重复。

### 展开链把问题重新划一遍范围：expand.ts

D20 屏 G。展开一个数组就是换掉计数单位：`订单 → 明细项` 之后，一行是一个明细项，维度与指标只能指明细项的字段，而一个按订单仓库切的维度问的是另一件事——Wow 以「requires its declared element scope」拒绝它（服务端提供 `analysis.rootGroups` 时，按根字段的维度改为以 `scope: 'ROOT'` 放行，见 D92）。所以进出这条链的每一步都要把配置重新划一遍范围，这就是 `withElements(config, elements, definition, capability)`：

- **不再指向新单位字段的维度与指标离开**。`COUNT` 永远留下（能数记录就能数条目），`ANY` 看它那个字段，`FIRST`／`LAST` 看它的字段与 `orderBy`，其余看它表达式里的每个字段；
- **指标自己的条件指着外面的字段时，条件离开而指标留下**：那句话问的是错的东西，但这个数本身还问得出来；
- **操作数走掉的派生指标离开，并且连锁**：它引用的是别名，别名没了就算不出来；读它的派生指标跟着离开（`withoutDangling`，见下「一次编辑要捎上什么」），展开前就读不到东西的留着；
- **什么都不剩时指标重新起头**：`firstMetric(capability.count, 新单位的聚合能力)`，跟一份全新的分析一样。一份没有指标的聚合查询什么也答不上来，所以"空着"不是一个可选项；
- **还指得着的东西原样留着**：明细项的货号维度在收起批次之后仍然是明细项的货号维度，不该因为链动了一下就重挑一遍。

图表、排序、表列与「只保留」跟着这次形状变化走的方式，跟它们跟着任何一次分组／指标变化走的方式完全一样（`useAnalysisEditor` 的 `reshape`），所以这里只回答"分什么组、测什么数"。链本身的三个动作也在这儿：`withLevel(elements, path)` 往里走一层，`withoutLevelsFrom(elements, index)` 从这一层切断（里面的层一起走），`nextExpansion(declaredChain, elements)` 是能力声明的下一步——链是一条线，所以至多只有一个可展开的东西；`levelLabel` 与 `nextLevel` 把层与下一步按它们的字段显示名说出来，给界面用。（见 test/expand.test.ts「withElements」与 test/elementsSlot.test.tsx「the expansion slot」）

### 粒度推荐（K4）

新加的时间维度从哪个粒度起步，是 `analysis/granularity.ts` 回答的。从前它起步于字段声明的第一个单位，不管范围有多长：一年的订单按小时切是八千个没人要的桶，一周按月切是一个。**它只决定「起步」**——粒度选择就在卡片上，手选过的单位永远优先，推荐只给新维度播个种。

- `recommendDateUnit(span, offered)`：在字段声明的那些单位里，挑**仍能切出至少 6 个桶的最粗那个**；没有一个切得够就取最细的那个（桶太少总好过没法看），连单位都没声明就取第一个。单位长度按近似值算（月 30.4375 天、季 91.3125 天、年 365.25 天）——它选的是一档粗细，不是一个要对齐到日历的边界；
- `rangeSpan(filter, field, now, timeZone)`：已应用的范围在这个字段上圈出的毫秒数。**只有树 AND 在一起的叶子算数**——OR／NOR 子树里的条件是一种可能而不是一道边界，整棵跳过；`BETWEEN` 两端都给，`GTE`／`GT` 是下界（`GT` 取那一天的末尾，`GTE` 取开头），`LTE`／`LT` 是上界（`LT` 取开头，`LTE` 取末尾），多个同向的边界取更紧的那个。**只有下界就一直算到现在**（「三月以来」是一段真实的跨度），只有上界则什么也说明不了——数据从哪天开始没人知道——返回 `null`；
- `resultSpan(rows, groups, field, timeZone)`：已经有结果时退而读结果，从第一个桶的开头到最后一个桶的末尾（末尾由 `bucketRange` 给，与下钻用的是同一个反向映射）。字段上没有时间维度或没有行就 `null`；
- 两者的顺序在 `react/useAnalysisEditor.ts` 的 `dateUnitFor` 里：范围优先（它是分析师刚刚说的话），其次结果，都没有就是字段的第一个单位。（见 test/granularity.test.ts「recommendDateUnit」「rangeSpan」「resultSpan」与 test/analysisCards.test.tsx「the granularity a new time dimension starts at」）

### 图表规则

**这些是一张画出来的图的规则**（D20：怎么看是展示，不是问题）。`validateAnalysis` 只在 `layout === 'chart'` 且当前图型画得了这个形态时问它们（`chartFindings`）：表格布局下图表不参与校验——表格画得了任何形态，是永远的出路，存着的图等切到图表时再按形态装槽（`setLayout`）；图表布局下当前图型画不了这个形态（`chartUnfit`，与图型网格同一条判据：`fitCharts` 只看维度、指标与其中的时间点，不看行）时，不问下面的规则，只给一条 `note` `chart.as-table`（`params`：`type`、`reason` 为 `chart.fit.*`），结果以表格显示，`projectAnalysis` 也不为它整形（不出 `chart`）。从前三个维度的分析存着装好的柱状图，第三个维度报 `chart.group.unconsumed`，连表格也跑不起来。发现里的维度与指标按别名放在 `alias`／`metric` 参数里，界面说成列标题（[ui/analysis.md](ui/analysis.md)「图表的提示说列标题，不说别名」）。（见 test/tableWayOut.test.tsx「a shape no chart can draw」）

- **系列是作者的**：一张只画两个指标里那一个的笛卡尔图，要熬过其余的每一次编辑——改个显示名、加个维度、旁边添个指标都会各跑一次 `fitChartSlots`，每次都把系列重新铺满，「只看金额」就成了只活一次编辑的选择。所以只有**指标已经没了的系列**才离开，只有**一个都不剩的列表**才重新铺满全部指标（透视时同理：留下的第一个仍是作者选的那个）。（见 test/analysisChartSlots.test.ts「keeps the series the chart names, and fills the list only when it is empty」「pivots on a second dimension and opens back up when it goes」）
- `chart[族(type)]` 必须存在；
- `x`、`splitBy`、`category`、heatmap 的 `x`／`y`、`funnel.group.category` 必须是分组别名，`series[].metric`、`value`、scatter 的 `x`／`y`／`size`、`metric`、`compare.metric`、`funnel.metrics.items[].metric` 必须是指标别名；
- `splitBy` 不等于 `x`，且存在时 `series` 恰有一个指标；
- `combo` 的每个系列必须有 `type`；`fitChartSlots` 给刚换进组合图、没有 `type` 的系列补标记（`comboMark`）的同时补轴：量纲（`metricMeasure`，按汇总方式与字段声明的格式读，不看数值；没声明单位的数以它量的字段为单位，公式与派生指标以别名为单位——两个单位不明的数只在量同一个字段时算一种量纲，2026-09-23 审查）与第一条系列不同的去另一侧（`comboAxis`），已写的 `axis` 不动；量纲由调用方传入（`fitChartSlots` 的 `measures`：编辑器用 `metricMeasures` 按定义读，结果区用 `measureColumns` 按列读），不传时全体算一种量纲（见 test/comboAxis.test.ts）；
- `percentStack` 只能用于可加指标（与 `maxSlices` 同一判据），否则报 `chart.cartesian.percent-not-additive`；`fitChartSlots` 在系列里出现不可加的指标时把它去掉；
- heatmap 的 `x`、`y` 不同，scatter 的 `x`、`y` 不同；
- `maxSlices` 必须是不小于 2 的整数（NaN 与小数会让全部分类并入"其他"）；
- **饼图只量可加的指标**（`COUNT` 或 `SUM` 的 `NUMERIC`，D33 Q56 结清 Q9）：扇区是整体的占比，并出的「其他」是它吞下的扇区之和，`AVG`、`MIN`／`MAX`、`DISTINCT_COUNT`、百分位都没有占比可言，报 `chart.pie.not-additive`；图型网格里只有不可加指标时饼图置灰，写「占比只对可加的指标成立」（`chart.fit.needs-share`），`fitChartSlots` 给饼的值只填可加的指标；
- 轴的 `scale` 只能是 `linear` 或 `log`（`chart.axis.scale-unknown`）；值里有没有 0 与负数是这一次结果的事，不是配置的错：选项页按屏上的数把「对数」置灰并写原因，已存的对数刻度按线性画、图上方写一句（`analysis/logScale.ts` 的 `logScaleFits`，渲染层与选项页读同一条）；画出的轴最小值大于最大值（两端都是有限的数）时准入拒绝，问题落在这根轴的路径上并带两端的值（`chart.axis.min-above-max`，#9935）；没有系列坐着的右轴不画，它的范围不读；
- **投影在色板用完之前并「其他」**（`shapeChart`，不是准入规则）：`maxSlices` 不写时饼图按 `CHART_COLOR_SLOTS`（8）并，写了更大的数也按 8 读——第九片会拿到第一片的颜色。**拆分超过八条同理**（D33 Q56，`analysis/splitOther.ts`）：指标可加、没有「只保留」、拆分的各组不重叠时（`foldsSplit`），运行时多问一次只按横轴分组的查询（`splitWholeConfig`，问到查询上限——`limitBounds` 的 `max`，缺省是服务端守卫收的 1,000（D42）——只在超出时问；结果在 `AnalysisProjection.splitWhole`，交给 `ShapeContext.splitWhole`），内核画最大的七条（`seriesSizes`：量到的数取绝对值相加）、其余并成一条「其他」（`foldOther`：每个横轴值的整体减去这七条；有一条量不到、或整体没答的地方，「其他」画成空而不是猜），与饼图的「其他」同色同义、按下去不追问；不可加、有「只保留」或那次查询失败时照画全部，`CartesianData.crowded` 为真——查询失败时结果还带一条 warning `analysis.split.whole-failed`，写着服务端的原因，不静默换图（D42）；换成这种图而行是没问整体时跑的，工作台再跑一次（`useAnalysisResult`，与指标卡要整体同一个做法）；**时间维度坐的轴按时间升序排**（直角坐标横轴、热力图行列、指标卡迷你趋势，以及按时间拆分的系列），不管视图按什么排序，类目轴与饼图照结果行的次序——热力图的类目行列例外，字段列了取值的按宿主列的次序（`ShapeContext.valueOrder`，`projectAnalysis` 与 `useAnalysisResult` 从字段定义填）；**按类目拆分的系列按量从大到小排**、「其他」在末，按数值区间拆分的从低到高（`splitOrder`，不靠数据源回行的次序）（[ui/analysis.md#analysischart-与-shapechart](ui/analysis.md#analysischart-与-shapechart)）；
- **时间轴末尾未结束的当期**（`shapeChart` 的 `ShapeContext.now`，`analysis/timeAxis.ts` 的 `unfinishedBucket`、`cutPeriodBuckets`、`configWindow`）：直角坐标、日历、河流图里第一个在提问时刻还没结束的期，数据带 `unfinished: { at }`，与指标卡的 `skipped` 同一个判断（`bucketSpan` 加条件窗口）；条件窗口（`configWindow`）同时合入展开元素（`config.elements`）上落在该字段的条件，不再只读 `config.filter`。日期列（`AnalysisColumnView`）在 `projectAnalysis` 里除 `unfinished` 外另带 `cutPeriods`（`cutPeriodBuckets`）：已结束的期两端任一端被截短都算、未结束的期只在起点被截短时算（「近 90 天」止于今晚不算截短，「近 7 天」在月中读既截短又进行中）、还没开始的期不算；没有行但轴按 `knownWindow` 补出的截短期也算，写法同 `withoutHoles`。画与读怎么对待它见 [ui/analysis.md](ui/analysis.md)「未结束的当期」（第二轮审查 R2-P1-7、#10310）。直角坐标还带 `partial`（`partialBuckets`）：不完整的各期——还没结束的这一期，和被条件窗口截掉一截的期（「近 90 天」按月的第一个月）——照画，但不进「较上一期」（`bucketChange`）、平均线与中位线（`placeLines`）、最高最低（`seriesExtremes`），趋势线也不拿它们拟合（`trendLine`），与指标卡同一条规则（#9905）。（见 test/partialPeriods.test.ts、test/chartHonesty.test.tsx）
- **缺的格子是 0 还是「不知道」，由内核说**（`shapeChart` 的 `absenceReader`，2026-09-23 图表审查 P0-3／P0-4）：结果里没有的一组，只有在**确知它没有记录**时才是 0——源不藏小组（能力的 `hidesGroups`：数据集策略的最小分组数把记录太少的组与没有记录的组一并略去，#10806），没有「只保留」（`having` 按数字丢组，丢掉的不知道是多少），且行没有被上限截断（行数少于 `limit`，就是全部分组），或者被截断了但排序的第一键把截断推到了别处（按那个维度排，只有截断处那个值可能缺了一部分，排在它前面的值都是完整的——按日倒序的「近三十天」是三十个完整的天）。「前面」是数据源的次序：有行的值，不是截断处的就在它前面；没有行的值（漏斗点名的一段、时间轴补的洞），只有引擎知道数据源怎么排它时（日期桶的时刻，`sourceOrder`）才算，名字的排序规则是数据源的，算不出就不确知。截断处一般是最后一行；按日期排时投影把没有日期的那一组挪到末尾（`undatedLast`），而升序时数据源把它排在最前，于是最后一行与最后一个有日期的行都可能是截断处，两个都不算完整。确知没有记录时，**可加指标**（`isAdditiveMetric`：记录数、合计）补 0，其余（平均、去重计数、百分位、极值……）补 `null`，画成断开——没有记录的平均数不是一个数；不确知时一律 `null`；
  - **分析师可以要一律留空**：`cartesian.missing: 'gap'`（显示页「缺值：留空（断开）」）时上一条一个 0 也不补，洞仍补在轴上、值是 `null`；不写或 `zero` 按上一条。这是画法，不是问题：`chart` 整个是展示成员，改它不重跑（见 test/analysisChartGaps.test.ts「leaves every hole empty when the chart asks for gaps」「with nothing when the chart asks for gaps」）；
  - **拆分补齐缺的组合**：直角坐标图按 `splitBy` 透视时，某个横轴值上没有某个拆分值的行，按上一条补——「华东没有已取消」是 0，从前留空，堆叠面积与折线只剩悬在累加高度上的孤点。热力图不在此列：它把「没有这一组」画成没有格子（`heatmapOption`）；
  - **周期轴走满一圈**：横轴、拆分或热力图的行列是 `DATE_PART` 时，按部件自己的次序排（周一到周日、0 到 23 点），部件的每个取值都在轴上（`alongPart`，`DATE_PART_DOMAINS`）——没有单的周三还是周三；补出的点由 `absenceReader` 说是确知的 0 还是空：行数少于上限、源不藏小组时是确知的 0；截满上限时引擎不知道数据源怎么排部件（它可能先按自己的编号排，Wow 才起名字），补出的点一律是空。热力图补出的格子是空格。缺值哨兵排在一圈之后。按周期拆分时图例同样从周一读起（`inNumberOrder`，见 test/datePart.test.ts「a chart along a cycle」）；
  - **日期轴不留洞**：横轴（以及指标卡迷你趋势、热力图的行或列）是 `DATE_HISTOGRAM` 时，首尾两个桶之间按单位缺的桶补上（`withoutHoles`），值按上一条补。桶用下钻同一个 `bucketRange` 推进，在分组自己的 `timeZone`、没有则引擎时区（`shapeChart` 的 `context.timeZone`）里走——运行时的投影（`executeDataConfig` 把编译条件用的 `FilterCompileContext` 交给 `projectAnalysis`）与工作台的重画（`useAnalysisResult` 传 `runtime.environment.timeZone`）都传引擎时区，只有不传的调用方才落到宿主时区（与 `runtime/environment.ts` 的缺省同一个）；从前两处都没传，引擎时区与浏览器不同时，跨夏令时的日桶对不上格点，就一个也不补（见 test/chartTimeZone.test.tsx）；写成挂钟日期的桶键（`2026-09-18`）按 UTC 走，那是 `readInstant` 读它的时区。补出的桶键照第一个桶的写法（数字、数字串、挂钟日期、ISO 串）。**补不准就不补**：已有的桶有一个不在推进出的格点上（换了时区切的、周从别的日子起算的）、分组开了 `dense`（Wow 已经补过；源藏小组时不算，它把补出的空桶又略去了，引擎照没开 `dense` 补，`unfilled`，#10806）、补完超过 `AGGREGATION_LIMITS.MAX_LIMIT` 个桶（任何 dense 查询也答不出那么多），都照原样画。读不出时刻的桶（缺值哨兵）仍排在最后。**时间轴补到条件自己的窗口两端**（D39，`knownWindow`，`analysis/timeAxis.ts`）：指标卡的迷你趋势、柱／线／面积／组合的横轴、热力图的时间行或列同一条规则：跑的条件（卡自己的「近 7 天」、锚定时板子给的窗口，都在合并后的 `filter` 里）在时间轴字段上钉住的范围，按问的那一刻读、止于那一刻所在的桶（没来的日子不是确知的空），首尾之外缺的桶也补上——只有这天有单时，前六天是确知的 0，「较前一日」比得出来。只在确知时补（D14）：没有「只保留」、行数少于上限（整份结果，两端没被截），有问的那一刻、字段上有下界；否则照旧只补首尾之间。可加的指标补 0 并标 `filled`，不可加的留空；源藏小组时轴照样补到两端，值一律留空——停在回来的最后一桶，会把更早的一期读成最近的。所以这样的源上，字段没有下界，或结果按时间倒序被上限截掉的只是最早的几桶（`latestFirst`），轴也从回来的第一桶走到问的那一刻（条件有更早的上界就到上界），只是起点不确知、不往前补（`TimeWindow.from` 不写）；升序或按指标排序而被截的，最近的几桶可能是截掉的，照旧只补首尾之间（见 test/hiddenGroups.test.ts「the latest month hidden, and no date the question starts at」）；拆分按组合补（每一条系列在窗口里缺的桶各自按上一条补），热力图补出的行或列里格子照旧是空（没有组就没有格）；窗口里一桶都没有时也是一条轴，补出的桶键写成 Wow 直方图答的毫秒数（见 test/metricCardPeriod.test.ts「a metric card over its own window (D39)」、test/analysisChartGaps.test.ts「a time axis over its own window」）；
- **漏斗缺省不累计**：按维度分阶段时每一段就是这一组自己的数，与表格、柱图、下钻出来的记录数同一个数（与 Metabase 一致）。从前 `cumulative` 不写按 `true` 处理，把后面各段加进前面——那只对「每个对象只停在一个阶段」的流程状态成立，对事件类型、仓库这类维度是错的：补偿服务「事件类型分布」的漏斗写「首次失败 1,831,229」（七类之和），表格写 65.9 万。写了 `cumulative: true` 才累计，`FunnelData.cumulative` 随之为真，图上方写「累计：至少到达这一段」（`label.chart.column.cumulative`），读屏表的数值列同一句。（见 test/analysisChart.test.ts「draws each group stage as its own number by default」与 test/analysisChartGaps.test.ts「a split fills the combinations it lacks」「a date axis runs without holes」）
- `referenceLines`／`referenceBands` 引用的轴必须有系列；参考线要么站在一个有限的 `value` 上，要么是 `statistic`（`average`／`median`）加一个画在这根轴上的指标 `metric`（`chart.referenceLine.value-missing`／`statistic-unknown`／`metric-not-drawn`）；目标区间 `from < to`（`chart.referenceBand.order`）；`derived` 的 `kind` 是三种之一、`metric` 是画着的指标、`window` 只给移动平均且是 2～`MAX_MOVING_WINDOW`（366）的整数（`chart.derived.*`）。这些是形状规则（`analysis/validateReferences.ts`）；**依赖行的不是准入发现**，见下一条；
- **参考与算出的系列都在内核算**（D33 批 B，`analysis/references.ts`、`analysis/derived.ts`，由 `shapeCartesian` 交进 `CartesianData`）：
  - **统计量只按量到的值算**：平均线、中位线取这条系列每个点上**行里有**的数，内核补出的 0（`filled`）与没有数的点都不算——库自带的平均线会把补出的每一天当成 0，把线往下拉（[ui/analysis.md#echarts-的边界内核整形库只画](ui/analysis.md#echarts-的边界内核整形库只画)）。拆分时（一条线说不清量的是哪一个值的系列）与百分比堆叠时（轴是占比）不画，一个量到的值都没有时也不画；**平均线**读的各行若是每条记录自持币种的金额、各行各一种却不是同一种（美元的一天挨着日元的一天），也不画（`not-additive`，`currenciesAcross`）——平均要把各点相加，不同币种的金额加不起来；中位线照画，它是其中一个金额，与旁边的柱同样比较（#8008）。各在 `CartesianData.gaps` 里写原因（`placeLines`）；
  - **最高点与最低点**（`extremes`）同样只在量到的值里找，同值取先出现的；一条系列只有一个量到的值、或全都一样时不标（`seriesExtremes`）；规格没要，但柱状图（含组合图的柱）没说写不写数、类目有 12 个及以上时也找（`peaksOnlyLabels`：柱多时默认只标峰谷，Storybook 审查 P1-6），画不画由画法定；
  - **趋势、移动平均、累计、累计占比沿整条时间轴算**，补出的 0 是确知的 0、照算（这正是「整条」的意思）。趋势是按桶等距的最小二乘直线（只拿完整的期拟合，不到两期完整就不画，`too-few`；#9905）；移动平均是这一期连同前 `window − 1` 期的平均，窗口没满之前**没有数**（少于窗口的平均是另一个统计量）；累计是逐期相加，累计占比是累计除以全部之和（全部为 0 时没有数）。**两种累计也沿类别轴算——帕累托**（D38）：横轴是类别时，行的顺序就是结果的顺序，只有结果**先按这个指标排序**（`sort[0]` 是它）时「前 N 组占了多少」才有意义，否则报 `not-sorted`；累计占比画在另一侧的轴上，那条轴是 0～100% 的占比（`cartesianPlan` 的 `sharesOn`），有一段为负时累计会超过 100%，轴跟着延到它（`sharesReach`，#7901），提示框与读屏表写成占比。**行不完整时不画，而是说原因**（Q53，`derivedGap`）：拆分（`split`）、横轴不是时间（`not-time`，趋势与移动平均）、类别轴没按这个指标排序（`not-sorted`，两种累计）、百分比堆叠（`shares`）、「只保留」（`narrowed`）、结果被截断（`cut-short`，交出截在第几组；截断由投影的 `cutShort` 交给 `ShapeContext.cutShort`，运行时与工作台的重画都传）、源藏小组（`hidden`，只说两种累计：它们要把每一组加起来，趋势与移动平均只看下一条，#10806）、时间轴上有不确知的空缺（`holes`：这条系列有 `null`，或 `timeline` 没标）、累计的指标不可加、或各组重叠（`not-additive`，见「按列表字段分组」）、点比所需的少（`too-few`：趋势两个，移动平均一个窗口）。依序判，读者按这个顺序修。**源声明了窗口时**（D87，能力的 `windows` 列出 `RUNNING`，累计占比还要 `TOTAL`），两种累计与移动平均由 Wow 在全部分组上算：查询为每条线带一个隐藏的派生指标（`<指标>__cumulative`、`<指标>__share`、`<指标>__moving<窗口>`，`analysis/serverLines.ts`），线从行里读它——于是不再报 `narrowed`、`cut-short`，两种累计也不报 `holes`（没有行的桶只在确知没有记录时（`absenceReader`）停在上一点的值，被「只保留」或行数上限裁掉的桶不给数、画成断开，#10769）；移动平均仍在没满窗口时没有数，有一点不是一行时仍报 `holes`（Wow 的窗口数的是行）。投影把这个指标读作空的地方（日期对不上 `withoutOutOfReach`、币种不一 `settleRow`），Wow 算线用的仍是它给的那个数，隐藏指标投影又不管，所以这条线也不画、报 `holes`——与内核自己算同一条线时的结果相同，不因数据源会不会算而不同（#7967）。行不是全部分组（被截断、「只保留」或前 N 组）而指标是每条记录自带币种的钱时，没回来的那些组可能一组里币种不一，投影没见过它们、读不成空，Wow 算线时照加，所以这条线也不画，照截断报 `cut-short`、照「只保留」报 `narrowed`——除非合计行的伴随指标说整体只有一种币种（那每一组都只有这一种，`currencyUnseen`，#7970），或截断留下的正是这条线顺着走的前几组（`readsKept`：时间轴按时间升序截、类别轴按这个指标截——Wow 沿时间往前算、沿类别按结果自己的顺序算，于是留下的每一点只读留下的行；累计占比读的是全部，照报）。去年同期读的是今年的行与合计行都没读过的记录，截不截都一样，这里不拦它（见 #7978）。拆分、横轴不是时间的移动平均、类别轴没按这个指标排序、不可加的累计、窗口数超过 Wow 的上限或别名撞上的线不带隐藏指标，照上面的规则在内核算。**上一期与去年同期**（D88，`previous`、`previous-year`）只由 Wow 算：查询带 `PREVIOUS` 的隐藏派生指标（`<指标>__previous`、`<指标>__previousYear`），线读它；数据源没有 `PREVIOUS`、或按周分组要去年同期时报 `unsupported`，拆分与横轴不是时间照旧报 `split`、`not-time`，此外不因截断、「只保留」或洞置灰——没有行的桶没有点。投影读作空的一期（日期对不上、币种不一）是下一期的「上一期」，所以它不是最后一个点时上一期这条线也不画、报 `holes`（不在轴上的行也算，不知道谁在它后面）；去年同期读的是投影没读过的另一段记录，今年这里读作空说明不了那边，照画（#7967）。提示框在它的值后写较之的变化（「较去年同期 +12.3%」）。选项页判断这些勾选框时按数据源会不会算（`draftGap`，读编辑器的 `windows`），也读屏上的行，投影读作空的指标照上面报 `holes`，不会勾得上、图上又不画。图表改动多要了一个隐藏指标、而跑过的行没有它时，工作台就地再跑一次（`useAnalysisResult`，D90）——从前勾上「上一期」要等下一次运行，这一次被说成 `unsupported`。这些**不是准入发现**：配置没错，是这一次的结果不完整；图照画，只少这一条线，图上方写一句原因（见 [ui/analysis.md](ui/analysis.md)「参考与算出的系列」）；
- **图表必须消费全部分组别名**（cartesian 用 `x` 加可选 `splitBy`，pie 用 `category`，heatmap 用 `x`／`y`，scatter 用 `category`，group 漏斗用 `category`，metric 卡片要求无分组或仅 `trend.x`），否则结果里同一坐标会有多行，而 AVG、百分位、DISTINCT_COUNT 无法在投影层安全再聚合，报 error——没用上的维度一个一条，各带自己的 `alias`；
- 漏斗至少两个阶段，每一段量的都是可累加的指标（`group` 形态的 `value`、`metrics` 形态的每个 `items[].metric`：记录数或总和，与 `maxSlices` 同一判据），否则报 `chart.funnel.not-additive`——转化率是一段除以另一段，平均数、去重计数、百分位、极值之间没有这回事；`metrics` 形态要求分组为空，`group` 形态的 `order` 无重复，且它的 `category` 要是**类别维度**（`TERMS`）：阶段是流程里有名字的一步，日期桶与数值区间是一把尺子切成的段，从一天到下一天谈不上转化——它们的桶键也不是文本，按名字读不回阶段（`chart.funnel.stages-need-category`）；
- `metric` 无 `trend` 时要求分组为空，有 `trend` 时要求恰有一个 DATE_HISTOGRAM 分组且别名等于 `trend.x`，且 `metric` 与 `compare.metric` 必须**读自和**（`readsOffSums`，D38）：可加指标（与 `maxSlices` 同一判据），或只由这样的指标与常数算出的派生指标——客单价 = GMV ÷ 订单数，源对每一行按这一行自己的操作数算派生指标，所以一个桶的客单价是这个桶的两个和相除，合计行的是全部的两个和相除，从来不是各桶客单价相加或平均；否则报 `chart.metric.trend-not-additive`。没有合计行时「全部」读法把可加指标按桶相加，再按声明顺序用这些和算出派生指标（`summed`）——只在桶是全部分组时；被上限截了或有「只保留」时没有数（见下「由数合成的数同样不读空为 0」）。每个和在它触得到且量到的各桶（`outAt` 之外且为数，与 `currenciesAcross` 同一组桶）读得出币种的桶同一种货币时带上它的币种（谁也读不出的桶什么也不说），与源在一行旁写的伴随列同一对（`currencyCompanions`），所以与另一个指标的差、由这些和算出的派生指标都读得出两边是否同币种：美元的订单与日元的退款没有差（`apartIn`），`总额 − 退款` 也没有数，与源答的一行同一条（`settleRow`，#8008）；合并读数守「`mixed > unknown > one`」（`joinCurrencies` 与 `currencyOfRows` 同条，#8043）：谁也读不出币种的操作数或行不再盖掉已见到的多币种，只有一个读得出的币种与未知并存时仍为未知、不硬印该币种，源答的一行与按桶相加的「全部」完全一致。这条在「全部」读法下有它的理由（没有合计行时主数是各桶之和）；「最后一期」读法下主数是一个桶，本不需要，但两种读法守同一条：读法是展示开关，切换它不许把一张跑得起来的卡片变成被拒的配置。
- **指标卡带 `trend` 时的主数**（`analysis/metricCard.ts`，2026-09-23 用户拍板、审查 P1-6，参照 Metabase 的 Trend 卡片）：`trend.headline` 不写或 `last` 时是**最后一期**——整形后（时间升序、补洞）最后一个在**提问时刻**（`ShapeContext.now`，运行时即编译相对条件的那个 `ctx.now`；工作台重画用结果的 `receivedAt - elapsedMs`）之前已经结束的桶（`bucketSpan`：桶按下钻的 `bucketRange` 推到终点；挂钟日期的桶按引擎时区的挂钟比）。还没结束的那一期（今天、本周）不当主数：半天对一整天，每天早上都读成下跌；它照样画在迷你线上，卡片写明它没计入（`MetricPeriod.skipped`）。一个结束的桶都没有时（范围里只有当前这一期），主数是这一期至今（`unfinished`），不比较。与**紧挨着的上一期**比（`previous`：终点等于主数那一期起点的桶；补洞后就是前一个点，补不了洞时前一行可能隔了几天，那不是「上一期」，不比），交出差值与相对上一期绝对值的比率（`change`；上一期没有数时为 `null`，上一期为 0 时比率为 `null`）。补洞的桶也是一行：可加指标确知没有记录时是 0，所以「昨天一单没有」读作 0，而不是没有上一期。`headline: 'whole'` 时是**全部**：合计行（`asksForWhole` 另问的无分组查询），没有时按各桶相加，`MetricCardData.whole` 为真；这时不比上一期。**`compare` 与 `target` 与主数同一个跨度**：最后一期读法下比较的是同一期里另一个指标的值、目标是一期的目标（日趋势就是日目标）；全部读法下是全部的值与全部的目标。**还没结束的那一期还剩多久**由 `periodRollover(config, rows, { timeZone, now })` 说（毫秒；读法是全部、没有走势、或所有桶都已结束时为 `undefined`）：主数「最后一期」是关于一个时刻的话，页面开着过了那一期的结尾，话就不对了，运行时在那时再问一次（见 [runtime.md](runtime.md) 的「期末再问一次」）。**一期是桶落在提问日期里的那一段**（2026-09-26 审查 P0-1）：`bucketSpan` 带上 `appliedWindow` 读出的窗口，桶被条件截短时主数那一期写 `MetricPeriod.span`（`[from, to)` 与读它的时区），卡片写这一段而不是桶名——按月看、板子筛到 9 月 21 日，卡上是「2026年9月21日」，那一天过完这一期就结束了；「过去 7 天」是「9月16日–22日（至今）」；窗口止于提问那一刻（「本月至今」）不算截短，仍读作「2026年9月（至今）」。**截短的一期只与截法相同的上一期比**（离桶起点同样远、同样长），否则不比，写 `unmatched`，卡上说两期覆盖的长短不同。**行在上限处被截、又不是按走势轴倒序时，最近一期不知道**（P0-2：按日不设日期，按时间升序取 400 行，第 400 天被当成最新）：不给主数、不写期，`MetricCardData.cut` 带上限，卡上说明原因；倒序时截掉的是最早的，照常读。**指标自己的日期与提问的日期对不上**（`metricReach`，`analysis/metricWindow.ts`）：完全不相交是 `out`——板子筛到 9 月 21 日时的「上月同期」一天也没数到，它的 0 不是那一期的数——投影把它（与读它的派生指标）读作空，运行时带一条 note `analysis.metric.out-of-reach`；被截短是 `clipped`。**按桶也一样**（`bucketReach`，#7970）：按指标自己钉了日期的那个字段的日期直方图分组时，整桶落在指标自己日期之外的那一桶也一条记录没替它数——按日看「上月销售额」，本月的每一天——投影把那一桶的它（与读它的派生指标）读作空，内核补洞时那一桶也不补 0（直角坐标——日期分组当拆分时也一样、指标卡的迷你线；河流图把那一点记进 `uncertain`）；没有合计行、「全部」按桶相加时，这样的桶不加进去（它的记录不是这个指标的，全部就是其余各桶之和）；只被截短一部分的桶照旧是量到的数。对比指标的卡只要两边有一个 `out` 或 `clipped` 就不比（`compare.unmatched`）。**较去年同期**（D90，`trend.against: 'previous-year'`）：最后一期不与上一桶比，而与主数那一行上的隐藏指标 `<指标>__previousYear` 比（Wow 按一年平移范围读的 `PREVIOUS`，`cardLineMetrics`），`MetricPeriod.against` 为 `previous-year`，没有 `previous`、也不会 `unmatched`（平移保持截法）；行里没有它时没有 `change`。数据源没有 `PREVIOUS`、按周分组、主数是派生指标或时间点时不问（`yearAgoGap`）。（见 test/metricCardPeriod.test.ts、test/metricCardUi.test.tsx、test/metricCardSpan.test.tsx 与 test/periodRollover.test.ts）

### 哪些图型画得了这个形态：`fitCharts`（K3）

`validateChart` 回答的是「这份配置对不对」，它只在用户选完之后说话；列出图型的地方要在用户选之前就说清「这一个为什么不能选」。同一套规则正着读一遍就是 `fitCharts({ groups, metrics })`，交出每个 `ChartType` 的 `{ available, reason?, recommended? }`（`analysis/fitCharts.ts`，结清 Q6）。每个图型答的是它所属**家族**的那一条：规则按家族写在 `analysis/chartFamilies.ts` 的 `CHART_FAMILIES` 里，一个家族一行——选项有哪几页、有没有图例、能不能在图上写数、画得了什么形态都在这一行，加一个家族就是加一行，而不是在几个内核与组件里各添一个 `switch` 分支（阶段 2 审查 E1）。**正着读与事后读是同一条规则**：对每一种形态、每一个图型，「列表里可选」当且仅当「`fitChartSlots` 为它填好的槽能过 `validateChart`」，这由一个遍历形态的测试守着；两边从前分开写，已经漂开过——三个维度时柱状图可选、两个维度时散点可选，选了都报 `chart.group.unconsumed`。**能力决定在不在，形态决定灰不灰**（D4）：定义没声明的图型根本不在列表里，声明了的由这里判灰，`reason` 是文案目录的键（`chart.fit.*`），因为灰掉的卡片要把缺什么写在自己身下：

- 直角坐标系的四个（bar／line／area／combo）各要一个维度当横轴——没有维度就没有轴（`chart.fit.needs-dimension`）；再多只能拆一层（`splitBy`），所以**最多两个维度**，第三个会让每个点下有几行，平均、去重计数这类指标在投影里加不回去——置灰并写「最多两个维度」（`chart.fit.too-many-dimensions`），而不是悄悄丢掉一个维度（D20，用户 2026-09-22 定）；
- 饼图与按维度分阶段的漏斗要**恰好**一个维度（`chart.fit.needs-one-dimension`），漏斗另有「按指标分阶段」的形态，那一种要零维度加两个以上指标；
- **按维度分阶段的漏斗还要看行**（`fitCharts` 的 `rows`）：一选中，阶段就按结果行来的顺序从那个维度的文本值里填（`withStagesFrom`），所以画不画得出是行说了算——维度不是类别（`TERMS`）、或行里一个文本值都没有时写 `chart.fit.needs-category`（「阶段要一个类别维度」），只有一个不同的值时写 `chart.fit.needs-two-stages`（「要至少两组作阶段」）。从前只按形态判，结果只有一组时漏斗照样可选，选中只得到一句「漏斗至少要有两个阶段」和一张空图（2026-09-23 审查）。没有行（还没跑、或一组也没有）不算零个阶段，只按类型判——除非同时交来图本身（`fitCharts` 的 `chart`）：一个配置被拒、从没跑过的视图没有行可填阶段，它的漏斗就只有图已经点名的那几段（`order`，去重计），于是一段的漏斗写「要至少两组作阶段」。这是从图型网格修一个存下来画不出的视图时的读法（[ui/analysis.md](ui/analysis.md)「存下来画不出的漏斗能从图型网格修好」）；
- **漏斗只量可累加的数**：漏斗是「进来多少、留下多少」，平均、去重计数、百分位、极值与任一值之间没有转化可谈，所以按维度分阶段时要至少一个、按指标分阶段时要至少两个可累加的数量（`isAdditiveMetric`：记录数或总和），不够时写 `chart.fit.needs-additive`（「要记录数或总和」）。有可累加的数而主指标不是时仍可选：填槽时取第一个可累加的；
- 热力图要两个维度（`chart.fit.needs-two-dimensions`）；
- **瀑布图与矩形树图也只量可累加的数**（[D33](decisions.md#d33-分析视图释放-echarts-能力的九条裁定2026-09-24) Q55）：瀑布图把每一步加成一条累计，矩形树图的每一块是整体的一部分，平均之类加起来什么也不是，所以同漏斗一样写 `chart.fit.needs-additive`，填槽时取第一个可累加的（`chartSlots.ts` 的 `summed`）。瀑布图要**恰好**一个维度（`chart.fit.needs-one-dimension`）；矩形树图要一到两个维度（没有写 `chart.fit.needs-dimension`，三个起写 `chart.fit.too-many-dimensions`），第二个维度是外层（`parent`），换走一个维度时外层跟着走。规则在 `validateChart`：`chart.waterfall.not-additive`、`chart.treemap.not-additive`、`chart.treemap.same-levels`，外加照例的消费全部分组；
- **整体的一部分跨币种不画**（#8008 B）：每条记录自带币种的金额，行各自一种币种、彼此不同时（美元的店挨着日元的店），饼图、矩形树图、旭日图、树图、桑基图、瀑布图把所有行加成整体或累计，堆叠（柱、面积，普通或百分比）与河流图把同一点上的各段加成高度，都加了不能加的数。判据在一处（`analysis/shareCurrency.ts` 的 `shareRefusals`）：前六种看值的所有行（`currenciesAcross`），堆叠与河流图逐点看——同一点上各段（每一行、每个堆叠里可加指标的伴随量）合起来不止一种币种才算；每个点都是一种币种的堆叠没加不同币种的数，各点的高度并排比，同只比较的图一样照画（#8019）。堆叠按图怎么堆来分（`stackPlan`：同名、同一根轴的柱与面积，折线不堆），只判可加的值（计数与和）：平均之类的堆叠照旧画，不可加的值由草稿自己的校验去拒。图因形态画不了、画成表格时（`chart.as-table`）不再说币种。不画时报这一族已有的 `not-additive` 码（堆叠是 `chart.cartesian.percent-not-additive`），措辞改成两种原因都对（不可加的指标，或不同币种的金额），这里是关于行的警告；没有新码、新键、新声明。四处读它：运行时把它放在结果旁（`executeAnalysis`），按画在这些行上的那张图再判一次（`drawnResultIssues`，换图不重跑，状态行与面板都读这里；那张图是 `drawnChart`：草稿的图，有维度或指标等着应用时按跑过的形态重填槽位，与钩子画的同一张，#8028）；投影不为它整形（`projectAnalysis`，同 `chartUnfit`）；钩子的 `drawable` 为假，表格画在图的位置（`useAnalysisResult`，工作台、仪表盘面板、演示与嵌入都走它），表格每行按自己的币种写。被拒的拆分照旧问「其他」要的整体：换图解除拒绝（关掉堆叠）时立即画得出；问不到时，等那张图画出来才说。（test/shareShapesAcrossCurrencies.test.ts）
- **按列表字段分组，各组重叠，加起来不是整体**（`analysis/overlap.ts`）：维度的字段装着一个列表（`FieldDefinition.list`）时，一条记录有几个值就进几个组——带「加急」与「大客户」两个标签的订单两组都有，各组之和大于订单总数，与指标可不可加无关。每一组自己的数是真的，组与组比较也是真的，加起来不是。所以：
  - **总在相加的图不提供**：饼图、矩形树图、旭日图、树图、桑基图、瀑布图、河流图与带走势的指标卡（`addsUpItsGroups`）在图型网格里置灰，写 `chart.fit.overlapping-groups`；存着这种图的视图照跑，画成表格，旁边一条 `chart.as-table` 说原因，与别的「画不了这个形态」同一条路（`chartUnfit`）；
  - **看设置才相加的图，照跨币种的做法**（`overlapRefusals`，与 `shareRefusals` 合成 `viewRefusals`）：按这种维度拆分又堆叠（普通或百分比）的可加指标、按它分阶段的累计漏斗，画成表格并报 `chart.group.overlapping`。这里的可加也算派生指标（`isAdditiveSeries`）：由可加指标相加减，或乘、除一个固定的数得来的（利润 = 收入 − 成本），各组之和同样把一条记录数了几次；两个指标之比（客单价）与平均不算，照旧画。这是 **warning 而不是 error**：error 会让今天能打开的已存视图不再查询，而它的行都是对的。百分比堆叠与累计漏斗光看配置就知道，准入时也说；
  - **不并「其他」，不累计**：拆分超过八条时照画全部（`splitFoldable`）——整体减去最大的七条不是任何一组的数；两种累计线以 `not-additive` 说原因；直接调用 `shapeChart` 画饼图时也不并片、不写占比与合计（`PieData.overlapping`）；
  - **照画的**：不堆叠的柱、线、点，热力图、雷达，以及沿着这种维度排、按别的维度堆叠的柱——每一摞只在一组之内。按这种维度拆分的时间图，读屏摘要句不说走向（`CartesianData.splitOverlapping`）：100 单各一个标签、下一期 90 单各两个标签，各条相加是 100 到 180，单数却在降。追问里的「按…拆分」选到列表字段时，直接换成比较各组的图（`splitBy`）。
  - 哪些维度重叠由定义答（`overlappingOf`：展开元素时元素里的列表与根上的列表都算，展开的那个元素本身不算），投影把它记在列上（`AnalysisColumnView.overlapping`），只有结果在手的读者照列读。（见 test/overlapCharts.test.tsx、test/overlappingGroups.test.ts、test/chartFamilies.test.ts「one rule, over groups that overlap」）
- **瀑布图的整形**（`analysis/waterfall.ts` 的 `shapeWaterfall`）：从 0 起，每一行一步，记下这一步前后的累计；时间维度按时间升序，其余按结果行的顺序（即视图的排序——步骤的读序是分析师的）；**行里没有的那一期不补 0**，它不是一步，补一个 0 等于替查询说话。每一步都量到时，最后一根合计一律是画出来各步之和，所以图总是闭合的——行被「前 N 组」截断且合计行量到了整体时同样闭合在显示各步之和上，并由图上方说一句（`label.chart.waterfall.total-basis`）；只有某一步本身没量到时才改用合计行的整体（`totalWhole`，#7951）。**行里有、数没量到的一步**另有规矩，见下「没有量到的数不是一个数」。
- **矩形树图的整形**（`analysis/treemap.ts` 的 `shapeTreemap`）：一行一块，每层按大到小排；两个维度时按外层取值（`seriesKey`，数字 1 与文本「1」分开）聚成块，块的数是里面各块之和。数不大于 0 的行没有面积，不画、记在 `omitted` 里，图上方说出个数，读屏表也只列画出来的块，表格布局照有全部行。
- **没有量到的数不是一个数，不进任何标记**（#7900）：一族图从行里读指标只有一个读法，`analysis/chartRows.ts` 的 `measure`——行里是数就是数，其余（没有记录可平均的平均数、投影因日期对不上或币种不一读作空的那一格、行里没有这个指标）一律是 `UNMEASURED`。它是一个符号而不是 `null`，`measure(...) ?? 0` 得到的不是 `number`，编译不过，所以每一族都得在自己的代码里说出没量到时画什么，三种之一：
  - **不画、记个数**（`measuredRows`）：散点（横轴、纵轴与写了 `size` 时的大小缺一个）、饼图、地图、箱线图、K 线、雷达与平行坐标、矩形树图、旭日图、树图与桑基图（后三者连同不大于 0 的行；饼图不大于 0 的行另记在 `notAboveZero`，与没有数的行一样说在图例上方、没有图例时在图上方（`label.chart.pie.not-above-zero`），一片也不剩时这句就是空态的话，#9933）。数据上的 `omitted` 是个数，图上方说出来（散点 `label.chart.scatter.omitted`、饼图 `label.chart.pie.omitted`，饼图说在图例上方，没有图例时在图上方），读屏表只列画出来的；饼图的「其他」只合并量到、且是正数的片。饼图于是只是量到的组的占比：图例首行照行被截时那样说「占比只含显示的组」，环形图的洞里不写合计；一组也没量到时不画饼，也不说「没有符合条件的组」（组是有的），而说「N 组没有数值，没有画出」。散点与饼图的 `omitted` 只在有时才写。从前这两族按 0 画，一组没有平均数的仓库落在原点上，正是读图的人当作「量过、是零」的那个位置；
  - **留着位置、没有数**：直角坐标的点、热力图的格子、指标卡与仪表盘的数是 `null`，画成断开、空格或「—」；日历那一天是空的；
  - **一族自己的规矩**：漏斗的一段与瀑布的一步，类型上的 `value` 是必填的数，API 冻结后放宽不了，于是没量到的那一段、那一步 `value` 写 0 作占位，另标 `unmeasured: true`——标了，`value` 就不是一个量。包里读它们的地方只走一个读法（`stageValue`／`stepValue`，标了的给不出数），test/measuredAccess.test.ts 用编译器的类型逐个找 `src` 里对这两个类型读 `.value` 的地方，读法之外有一处就不过。漏斗：没量到的一段没有转化、占第一段的比与流失，下一段也没有较上一段的转化与流失；第一段没量到，哪一段都没有占第一段的比；累计漏斗里把它加进来的每一段都没有数；有一段没有数时不指最大流失（`largestDrop` 不写）——进出那一段的两步各流失多少没人说得出，最大的可能就在那里（100、空、10，两步里总有一步流失了三分之二以上）；行里没有的一段（按分组值分段，或不分组的问题一行也没回来），只在指标可加且这一组确知没有记录时是 0（`absenceReader`，与直角坐标补洞同一条），否则没有数（从前一律是 0）。图上那一段是一条空带：照上一段的宽画、不填色，上一段因此保持自己的宽到底，而不是收成一个尖、读成「全流失了」；字写在旁边，读成「—」，读屏表与提示框同样。瀑布：没量到的一步不画柱（ECharts 的空数据，连最细的一条也没有），名字留在轴上，起止都停在当前的累计上，累计跳过它，图上方说有几步（`label.chart.waterfall.unmeasured`），读屏表那一步的变化与累计都读「—」——它停在的累计是上一步的，写出来就读成这一步没有变化（一步也没量到时读成 0）；它之后各步的累计只含量到的步，提示框与读屏表写上「只含有数值的步」（`label.chart.waterfall.measured`）。合计三种：每一步都量到时是各步之和（照旧，行被截时说「合计只含显示的组」）；有一步没量到时，合计行量到了整体就画整体（`totalWhole`，各步不必走到它，被截也不再说只含显示的组），否则画量到的各步之和，另标 `totalPartial: true`——它只是一部分步的和，读 `total` 的不必再去翻各步才知道——提示框的脚注与读屏表那一格写上「只含有数值的步」（那一步的名字还在轴上，「只含显示的组」不对）；一步也没量到、也没有合计行时不画合计（`total` 不写、`totalUnmeasured: true`），读屏表读「—」。河流图一条流不能断，没量到的那一格照它原有的规矩画 0、记进 `uncertain`，图上的话放宽成「没有数值」（`label.chart.themeRiver.uncertain`），读句不说总体上升或下降，改说「有的点没有数值」（`label.chart.sentence.uncertain`）——那些 0 不是量到的；数据说出是哪几点（`guessed`，与 `values` 同形，有猜的点时才写，并入「其他」的一点只要有一份是猜的就算猜的），提示框与读屏表在没有量到任何一份的点写「—」而不是 0（#7949），在并入「其他」且既有量到的份又有猜的份的点写出量到的部分之和并标上「只含有数值的组」（#9940）；若任一量到的格为负数，河流图不画负宽带，界面以 `label.chart.themeRiver.negative` 说明原因，读屏表仍照实列出原数（#9940）；
  - **由数合成的数同样不读空为 0**：指标卡没有合计行时按桶相加的「全部」，有一个桶没量到就是 `null`（「不确知时一律 null」），桶不是全部分组时（被上限截了、有「只保留」、或源藏小组）也是 `null`——截掉、丢掉的组不确知是 0（`absenceReader` 同一个判断），卡上说为什么没有数（`wholeUnknown`，「结果只含部分组，整体那一次查询也没有返回」，`label.chart.period.whole-unknown`）；拆分并出的「其他」，只有每一条系列在那里都是内核补的确知 0 时才是 0，有一条没量到就画成空；矩形树图的外层块、旭日图与树图的父节点、桑基图的节点与带是画出的各部分之和，下面有一组没量到时标 `partial: true`（#7970）：旭日图、树图与桑基图的提示框和桑基图读屏表的那一格写「只含有数值的组」（`label.chart.treemap.measured`；矩形树图的外层块只写名字、不写数）；树图与桑基图把数写在节点上，这样的节点数后标「 _」，图上方说「_ 标星号的数只含有数值的组」（`label.chart.treemap.measured-mark`）；这四族把没量到的行与不是正数的行分开计（`unmeasured` 是 `omitted` 里没有数的那几行），图上方各说一句，有组被略去时占比按画出的部分算，与被截断时同样说「占比按显示的组计算」——饼图没有图例可写时，这句写在图上方；时间图与指标卡迷你线的读句里「总体上升／下降」是穿过量到的那些期的直线，没量到的一期留着位置、不拉这条线（`fittedDirection`），量到的不到两期时没有这条线，读句说「有的点没有数值」而不是「总体持平」，拆分的几条系列相加的那一期有一条没量到，它就不是这条线上的一点；一摞堆叠有一段没量到时没有整体：不写这一摞的合计，百分比堆叠在那里不画、不说占比（`stackSums`、`stackPlan`；补的确知 0 照样算一段）；普通堆叠照样按量到的几段画出，提示框把没量到的那一段列成「—」，图上方说「部分堆叠缺少一部分」（`missingParts`、`label.chart.stack.missing-part`，#9934）。表驱动的测试按 `FAMILY_RULES` 的每一族、每个指标位置放一个空值，断言没有一个标记为它带数（test/chartUnmeasured.test.ts；折叠、相加与投影见 test/chartUnmeasuredFolds.test.ts，读句与图上的话见 test/chartUnmeasuredUi.test.tsx，漏斗与瀑布画出来、说出来的见 test/chartUnmeasuredDrawn.test.tsx）。
  - **源自己补的空桶仍是确知的 0，投影写的空不是**：分组开了 `dense`（日期直方图或日期部分，它只能是唯一的分组）时，Wow 补出的空桶里 `SUM` 答 `null`，那是确知没有记录的 0（见下「源自己补的空桶」）。桶里有记录、却没有一条带值时，MongoDB 与 Elasticsearch 也答 `null`，那不是一个数（#10469）；分开两者的是计数：这个 `SUM` 读了几条记录（`recordCounts`）。同一列里投影自己也写 `null`——指标的日期与问题对不上（`withoutOutOfReach`）、一桶的记录币种不一（`settleRow`）——没人量到，不是 0；前一种没读到记录，计数也是 0，分得开它的只有投影自己的标记。投影写空时按行的身份记下写的是哪几列（`withProjectedNulls`，行此后一直是投影的那个对象；在内核之外复制出的行读作源的回答），于是确知的空只有一个读法 `answeredEmpty(config)`：`dense` 或不分组、`null`、它的计数是 0、不是投影写的。**不分组的问题也是源说了怎么答的**（#7970）：Wow 不分组的聚合总有它那一行汇总，一条记录也没有时照 `EmptyAggregationValues` 答——计数 0、取值类 `null`（核心的 `QueryBackend.aggregate`，`/testing` 的 `summarise` 同样），所以那里没读到记录的 `SUM` 也是确知的 0：指标卡与仪表盘的数、按指标分阶段的漏斗各段，一条记录都没有时是 0；合计行也是这样一个不分组的回答，指标卡「全部」与瀑布的整体读它时同一读法（`wholeReader`）。不可加的、投影写的空照旧没有数。直角坐标图、指标卡的迷你走势与没有合计行时按桶相加的「全部」、经 `rowReader(config)` 读行的散点、饼图、瀑布、日历、雷达、平行坐标、矩形树图、旭日图、树图与桑基图都走它（#7950：日历那一天画成 0，雷达与平行坐标那一轴是 0；矩形树图的 0 没有面积，照旧不画，但记作「不是正数」，不再说成「没有数值」）；不可加的照旧没有数。**结果表、它的合计行与导出的文件也是同一读法**（#7978 d）：它们手里没有配置，于是投影按行的身份记下读那一行用的读法（组的行 `rowReader(config)`，合计行与「全部」`wholeReader(config)`；`readWith`），表格与文件经 `analysisCellValue` 读一格，图上画 0 的那一桶表里也写 0；合计行去掉 `ANY` 时复制出的那一行带着投影写的空（`withoutAliases`），币种不一的合计照旧没有数（test/analysisTableReading.test.tsx）。按族的表见 test/chartUnmeasuredDense.test.ts（站不上一条孤立的 `dense` 轴的族写明为什么），投影的两种空经 `projectAnalysis` 见 test/chartUnmeasuredProjected.test.ts；不分组的汇总、按桶的日期、源算的线的币种与河流图猜的点见 test/chartUnmeasuredSummary.test.ts。
  - **跨记录读的金额也一样不是数**（#7978 b、c；#8009）：每条记录自带币种的金额，投影只能在一行之内看出币种不一（`settleRow`）。上一期与去年同期读的是伴随量没问过的桶（第一个点之前的那一桶、一年前），所以每条这样的线旁边带它自己那一期的伴随币种数（`previousCompanion`，`previous('<alias>__currencies', …)`，指标卡的去年同期同样），这个窗口与线一起记在 `serverLineMetrics` 那一个计数里；两者合起来超过 `MAX_WINDOWS` 时，图表布局在准入阶段即以 `chart.derived.windows`（位置 `['chart', 'cartesian', 'derived', i]`，参数 `{ max }`，D532 ④）拒绝，先前已保存的超窗视图打开时不发查询、可切到表格或删减算出的线修复；直接编译或表格布局下 `serverLineMetrics` 仍按图里列出的次序保底不越 `MAX_WINDOWS`（超了的那一条两者都不要，后面的照计）；某一点那一桶币种不止一种时这一点没有数，行里没带伴随量的线读作源不算，每个点都由自己的伴随量作保，截短或「只保留」时不再拿合计行作保。累计、累计占比、移动平均与趋势是跨行相加的，行各自一种币种、彼此不同（这天全是美元、那天全是日元）时也是加不起来的数，记作 `not-additive`（`currenciesAcross`），图上与选项页同一判断；它的话改成两种情形都成立的说法。（test/moneyAcrossRecords.test.ts、test/derivedWindowLimit.test.tsx）
  - **跨行读的单个数也一样**（#8008 A、#8010）：行各自一种币种、彼此不同时，指标卡自己把桶加起来的合计（没有合计行时，`summed`）没有数；指标卡与上一期的变化、提示框里与上一桶的变化（`bucketChange`）、与上一期那条线的变化，两数币种不同时没有变化（指标卡的 `change` 为 null，仍写出上一期）；指标卡的去年同期（`yearAgo`）与提示框里读不到前一桶确知币种的变化（去年同期、上一期线的第一个点、桶不连续的轴、或前一点无行／无可读币种，`earlierCurrencyUnverified`），因 `PREVIOUS` 窗口只读数值、带不回去年或窗外桶的币种码，每条记录自带币种的金额一律不作差（指标卡 `change` 为 null、提示框不写变化，折线本身照画，#8010）；指标卡主数与对比指标币种不同时没有差（`compare.delta` 为 null）；折叠出的「其他」读的是合计查询那一行的币种；漏斗两阶段币种不同时两者之间没有转化率、占首阶段比与流失，最大流失不写，累计阶段跨币种的那一级起没有数（`unmeasured`）。点与它读的行之间靠 `CartesianData.points` 旁边的登记（`registerCrossings` / `crossesCurrencies` / `earlierCurrencyUnverified`）对上，因为公开形状已冻结；凡展开数据的副本都留着同一个 `points`。均值参考线跨币种不画（`not-additive`，`placeLines`，见上文统计量一条，#8008 ③）；中位数是其中一个金额，与柱子并排比一样，照画。（test/moneyAcrossRows.test.ts、test/currencyJoinMixed.test.ts、test/currencyEarlierChange.test.ts）
- 散点把两个指标画成一个点、一个维度值一个点，所以要**恰好**一个维度（多了写 `chart.fit.needs-one-dimension`）再加两个指标（`chart.fit.needs-two-metrics`）；
- 指标卡是一个数：没有维度时成立，有**恰好一个时间维度且主数可加**时也成立（那是迷你趋势，判据与 `maxSlices` 同一条），其余写 `chart.fit.needs-no-dimension`；
- **图形量的是数量，不量时间点**：`fitCharts` 另收 `moments`（`momentMetrics`，见下「时间的最早与最晚」），除指标卡外每个家族只数不是时间点的指标——维度对得上而可量的指标不够时写 `chart.fit.needs-quantity`（「要数量指标，时间画不成图」）；指标卡把主数写出来，时间点可以是它的主数；
- **推荐只有一个，而且只推荐画得出来的那个**：没有维度推指标卡，一个日期维度推折线，其余推柱状；三个维度起、或者指标全是时间点时不推荐任何一个——那是表格的活。推荐是记号不是动作，不自动换图（D20）。

表格不经过这里：它画得了任何形态，所以它在列出图型的地方是一张永远可选的卡片，而不是一条规则。（见 test/fitCharts.test.ts「fitCharts」「a funnel’s fit」、test/chartFamilies.test.ts「chartFamilies」与 test/chartPicker.test.tsx「the visualization panel」「a funnel is offered where it draws」；遍历形态的那个测试同时遍历两组、一组与桶键不是文本的行，另一个「one rule, before anything ran」遍历没有行、只有存下的漏斗点名两段／一段／重复一段／零段时的形态）

可视化面板第二层上那些"改一个设置不许弄坏另一个"的规则同样是内核的，不在组件里：`analysis/chartOptions.ts`（D20 屏 J）。`optionTabs` 说一个图型有哪几页；`withSlot` 让两个槽对调而不是重复（选中另一个槽正拿着的别名时）；`without` 是"取消一项"的写法；`isStacked`／`withStacked` 与 `lineOf`／`withLine` 把堆叠与连线方式（直线／平滑／阶梯）当作整张图的一个选择，全体加入或全体退出——连线只问画线的系列，组合图的柱不动；`offersPercentStack`／`isPercentStacked`／`withPercentStack` 说百分比堆叠在哪儿给、勾上即堆叠，`withStacked` 取消堆叠时把它一起去掉；`withMovedTo` 排阶段、系列与层级；`stageValues`／`withStagesFrom`／`withStageOrder` 让按分组值分阶段的漏斗一被选中就有顺序可画——业务顺序内核不知道，但"结果行来的顺序"总好过空白。它们都是纯函数，不用 DOM 就能钉住；面板怎么用它们见 [ui/analysis.md#可视化的第二层选中图型的选项三个页签](ui/analysis.md#可视化的第二层选中图型的选项三个页签)。（见 test/chartOptions.test.ts「chartOptions」）

### 图表的槽跟着形态走：`fitChartSlots`

图表按别名寻址自己的行，所以它不是一份能熬过「问题换了形状」的设置。从前换一个图型只改 `chart.type`、不建家族子对象，于是 `chart.family.missing`、图消失；加减一个维度之后图表仍念着旧别名，于是 `chart.group.unconsumed`／`chart.group.unknown`。两件事是同一个问题——哪个别名坐哪个槽——所以只有一个答案，图型、维度、指标任一改动都过它，`defaultAnalysisConfig` 的第一张图也过它：

- **用户选过的槽只要还指着存在的东西就保留**，只有别名没了、或新形态放不下的槽才重填；其余家族的子对象原样带着，换走再换回来还是那一套设置；
- **列表类的槽也是"用户选过的槽"。** 笛卡尔家族的 `series` 与按指标分阶段的漏斗的 `items` 从前每次都按当前指标从头排一遍，而这个函数在每次重画时都要跑——于是可视化面板上「移除系列」按下去又长回来、阶段下移一格又弹回原位，两个按得动却不生效的控件。现在 `series` 只有两种时候重填：列表空了（或它点的指标全没了），以及**拆分维度刚刚离开**——收成一个系列那一次是形态逼的，不是谁选的，所以维度走了它就该开回去；漏斗的 `items` 按 spec 自己的顺序排，没被点到的指标补在末尾（那里够得着上移），而不是把手排的顺序抹掉；
- **形态放不下时图型跟着动，而不是把配置变红**：除了指标卡与按指标分阶段的漏斗，每个家族都要靠维度寻址，所以没有任何维度时只有指标卡画得出来；而指标卡是一个数，所以有一个它画不成迷你趋势的维度时它就不是指标卡了（趋势要恰好一个时间维度，且主数可加——「全部」读法下无合计行时主数就是各桶之和，两种读法守同一条）。删掉最后一个维度改的是问题不是图，用户没有放弃过哪个选择；
- **量的槽只从数量里填**（`moments` 参数）：系列、饼的值、热力格子、散点的两轴与大小、漏斗的阶段都跳过时间点；指标卡的主数可以是时间点，但那时比较、目标与数值格式都拿掉——没有什么跟一个时刻比，也没有数值格式印得出它。**有维度而一个数量都没有时**，任何图型都变成没有系列的柱状图：一张合法而什么也不量的图（拆分维度下一个系列都没有也合法，`chart.splitBy.needs-one-series` 只拒两个以上），于是只看表格的这份配置照样过准入；列图型的地方把它判灰，结果区把它画成表格（`useAnalysisResult` 在当前图型不可画时交出表格）；
- **有时间维度时指标卡的主数取可加的那个**：选中的主数不可加而另有可加的指标时，取第一个可加的，而不是退成柱状——`fitCharts` 说「可画」是因为形态里有可加的指标，填槽就得用上它；
- **漏斗的阶段只从可累加的数量里填**：按维度分阶段时的阶段值不可加（换图型带进来的主指标是平均数也一样）就取第一个可加的，按指标分阶段时不可加的那几段离开列表——同一个理由，`fitCharts` 说漏斗「可画」是因为有可累加的数；一个都没有时阶段值留空，由 `validateChart` 说缺什么。按维度分阶段的 `order` 去重（列了两次的一段就是一段）；
- **不替形态编东西**：一个维度的热力图、一个指标的散点、以及阶段没人命名过的漏斗都不可表达，槽留空，于是 `validateChart` 说的是缺哪个槽而不是整个家族不在。这些是用户对着装不下它的形态选的图型；「某个形态提供哪些图型」是另一个问题，在列出它们的地方回答（阶段 5）；
- 维度或指标的改动同样带走指向消失别名的 `sort` 与 `table.columns`（新加的别名不必写进 `table.columns`：投影自己把它接在列出的那些后面），没有维度时 `sort` 清空（Wow 拒绝对无分组聚合排序，而它本来就只有一行）——这一步在 `react/useAnalysisEditor.ts` 的 `reshape` 里，它是「一次编辑要捎上什么」的那一处。（见 test/analysisChartSlots.test.ts「fitChartSlots」与 test/analysisUi.test.tsx「re-fits the chart and the sort when the shape changes」）
- **指标本身也跟着走**（`analysis/dangling.ts` 的 `withoutDangling`）：一个派生指标读不到它的某个操作数了——那个指标走了、换成了「一条记录的值」或时间点——它就离开，按顺序连锁，读它的派生指标一起走；「只保留」里比较一个不再可比的指标的那条规则**不再约束**：从 `AND` 里拿掉，它所在的 `OR` 整个拿掉（一边对每组都成立，整个 `OR` 就对每组都成立），一条不剩就没有 `having`；没有维度时 `having` 清空（`analysis.having.requires-group`）。组内 TopN（D89）跟着它排名的维度、它按的指标走，维度少于两个时也走。删指标、换汇总方式、删维度、展开与收起都经过 `reshape`，所以每次普通编辑之后配置都能过准入，而不是在下一次运行时停在 `analysis.derived.unknown-metric`／`analysis.having.unknown-metric`。**只拿掉这次编辑弄断的**：拿编辑前的配置比一比（`before`），编辑前就读不到东西的派生指标或规则留着，交给准入去指，不在一次无关的编辑里悄悄消失；这次编辑自己改过的指标（不再是编辑前那个对象）也留着——正在填的卡片不是连带的后果；跟着走会让指标一个不剩时，编辑照原样做（「只保留」照样跟着走），由准入说缺什么。「只保留」里还没填数的行在编辑器里，同样跟着指标走（`HavingRows` 的 `useHaving`）。它交回离开的派生指标别名（`removed`），`withElements` 用它做连锁。（见 test/danglingMetrics.test.tsx）

### 指标的数怎么读：`metricFormat`

字段的 `numberFormat` 描述的是**一个存下来的值**，把它原样套到该字段的每一个聚合上，说出来的是查询从没算过的东西：整数字段的平均值成了整数，金额字段的去重计数成了钱。决定读法的是**这个聚合是什么**：

| 聚合                                               | 读法                                           |
| -------------------------------------------------- | ---------------------------------------------- |
| `COUNT`、`DISTINCT_COUNT`                          | 整数，不带任何货币（数的是记录）               |
| `AVG`、`STDDEV`                                    | 字段格式 + 两位小数（金额的平均仍是金额）      |
| `VARIANCE`                                         | 两位小数的普通数（单位是平方，不带货币）       |
| `SUM`                                              | 字段格式（金额的总和仍是金额）                 |
| `MIN`、`MAX`、`PERCENTILE`、`FIRST`、`LAST`、`ANY` | 字段格式与字段自己的 `cell`／`options`         |
| `DERIVED`                                          | 自己的 `format`（D38）；没写时两位小数的普通数 |

**派生指标的读法**（D38，`DerivedFormat`）：`number`、`percent`、`currency` 三种，外加固定的小数位（0～`MAX_DERIVED_DECIMALS`，没写时百分比 1 位、其余 2 位）。百分比读的是**比值本身**——0.259 读「25.9%」，不先乘 100。金额没写币种时取操作数共有的那一个（GMV ÷ 订单数的币种是 GMV 的，订单数不带币种；`derivedOperandFormat`），操作数没有币种、有两种，或算出来不是一次方的金额（「金额 × 金额」「100 ÷ 金额」）时准入报 `analysis.derived.currency-unknown`：猜出来的币种是错的数；按记录的币种旁边再加一个固定币种也是两种（`metricsMoney`，见 [capabilities.md 第 21 节](capabilities.md#21-数值语义的落地记录2026-09-25d50)）。形状不对报 `analysis.derived.format-invalid`，小数位越界报 `analysis.derived.decimals`，不是币种代码报 `analysis.derived.currency-invalid`。`format` 只是视图的，从不发给 Wow。声明了单位的派生指标按这个单位量（`metricMeasure` 写成 `value:<单位>`），所以两个百分比率在组合图里同一根轴。（见 test/derivedFormat.test.tsx）

`projectAnalysis` 把结果写进 `AnalysisColumnView.numberFormat`，表格、合计行、坐标轴、提示与指标卡因此都按同一份格式打印；列另带 `fn`（这一列是哪一种汇总），供界面把表头拼成「〈字段〉的〈汇总方式〉」，同一字段的两个汇总方式于是是两个不同的表头。（见 test/analysisProject.test.ts「metricFormat」）

指标带着自己的条件时，列另带 `condition`（`analysis/metricCondition.ts` 的 `metricCondition`，D20 显示名）：`items` 是整条条件，与已应用条件栏同一种读法（`describeFilter`）；`value` 只在条件**恰好是一个字段的一个值**时才有——一个条件、字段还在、操作符是「就是这个值」（`EQ`，或只有一个候选的 `IN`），且这个值自己说得出是什么：选项的标签，或一段文字。「不等于 已发运」不是「已发运」，「· 100」「· 是」在一个点后面说不出它说的是什么，所以这些都只算「有条件」。界面据此把表头说成「金额的合计 · 已发运」或「金额的合计 · 有条件」；分析师起了显示名则显示名就是整个表头，`condition` 仍在，给表头的说明用。读不了条件（没有 `kinds`、条件还全空着）就不带——猜出来的名字比没有更糟。派生指标引用一个带条件的指标时，`metricReferenceText` 把那一段也写进引用（第三段：那个值，或空串表示「有条件」），于是「金额的合计 · 已发运 ÷ 记录数」与不带条件的那个比值是两个表头。托盘里的 `metricReference` 对草稿调同一个 `metricCondition`，排序、「只保留」与卡片上的控件与结果说的是同一个名字。（见 test/metricConditionName.test.ts）

### 时间的最早与最晚：`readsAsItsField` 与 `momentMetrics`

`MIN`、`MAX`、`PERCENTILE`、`FIRST`、`LAST` 与 `ANY` 取的是**字段自己的一个值**（`readsAsItsField`）：日期字段的最晚就是一个时刻，不是十三位的纪元毫秒——真实 Wow 服务上 `MAX(eventTime)` 回来的正是 `1790115665062`。所以这几列像维度列一样带上字段的 `kind`、`cell`、`options`，界面按字段读值的那一条（`displayValue`）于是在表格、合计行、指标卡、提示与读屏表里都读成界面时区下的日期／日期时间，表头按 `summaryFunctionKey` 说「最早／最晚」而不是「最小／最大」，与记录视图的列汇总同一个词。`SUM`、平均、方差与计数是查询算出来的新数，照旧不带。

其中字段是日期的那些是**时间点**（`momentMetrics(metrics, scope.fields)`，按别名）。时间点不是数量：没有零点可以让柱子从那里长，没有整体可以让扇区占它一份，两个加不出什么。于是：

- 图形只量数量（见上 `fitCharts`、`fitChartSlots`）：`validateChart(config, moments)` 对系列、饼的值、热力格子、散点的轴与大小、漏斗阶段里的时间点报 `chart.metric.moment`，对以时间点为主数的指标卡上的 `compare`／`target`／`format` 也报；`validateAnalysis` 从作用域读出 `moments` 传进去；
- 「只保留」与派生指标不引用时间点，公式不以日期字段为操作数（见上准入规则）；
- 只拿着结果的读者（结果区、可视化面板）用 `momentColumns(view.schema)` 读同一件事：投影给了日期读法的指标列就是时间点，不必再去问定义；
- 排序可以按时间点——「最晚的在前」正是要问的；
- 时区与格式是字段读值的那一套：瞬时值按界面时区读，墙钟字符串按写下的样子读。（见 test/dateMetrics.test.ts 与 test/dateMetricsUi.test.tsx）

### compileAnalysis 与 projectAnalysis

`compileAnalysis` 因同构而退化为映射：

- 查询级、指标级、元素级三处 `FilterTree` 分别编译为 `FilterExpression`，各按自己的作用域：查询级是根字段（绝对名），第 i 层元素级是该层字段，指标级是最内层元素的字段；
- **名字按作用域剥前缀**：配置存从根起的全名（`state.orders.lines.sku`），Wow 读的是相对名（`sku`），因此 `compileGroup`／`compileMetric`／`compileExpression` 与两处 `compileFilter` 都先把当前作用域的前缀去掉（`relativeName`／`relativeFields`／`relativeTree`，`analysis/capability.ts`；持有谓词的叶子连它的谓词一起剥，因为谓词的名字也是从根拼出来的）。`elements[].path` 本身已是相对上一层的写法，原样发出。原样发全名的后果不是报错而是错数：Wow 按 `parent.append(field)` 解析，`lines.sku` 在 `lines` 之下成了 `lines.lines.sku`；
- 未声明时区的 DATE_HISTOGRAM 与 DATE_PART 补上 `ctx.timeZone`（周一、20 点都按这只钟读），否则 Wow 按 UTC 切桶，东八区的"一天"从早上八点算起；
- `projectAnalysis` 的结果列为全部 group 别名加全部 metric 别名，`DERIVED` 也是普通列。这份别名清单是默认列序与 `schema` 的来源，**不导出**：它从前以 `resultSchema` 的名义对外宣称自己是「结果行的校验依据」，而没有任何人校验过结果行——行从 Wow 回来就直接投影，合同因此删掉而不是改写；
- 分组列与取字段自己的值的指标列（`MIN`／`MAX`／`PERCENTILE`／`ANY`，`readsAsItsField`）带上字段的 `kind`、`cell`、`options`，DATE_HISTOGRAM 列另带 `dateUnit` 与所声明的 `timeZone`，DATE_PART 列只带 `datePart`、**不带**字段的 `kind`／`cell`（键是部件的整数，1 是周一而不是 1970 年的某一刻，界面按部件读成「周一」「20时」「9月」「3日」，表头写「下单时间（星期）」），HISTOGRAM 列另带 `interval`（键只是一段的下界，界面凭它读出整段），设了空值组的 TERMS 列另带 `missingKey`（界面凭它把引擎的哨兵 `(empty)` 读成「（空）」，分析师自己写的键原样显示，见 [ui/analysis.md](ui/analysis.md)），供界面按字段显示（见 [ui/README.md#值按字段显示](ui/README.md#值按字段显示)），其余指标是算出的数，不带；
- **`table.columns` 定顺序与宽度，不定有哪些列**（2026-09-23 审查 P0-1，参照 Metabase：新加的汇总或分组总是成为一列，列设置只记住隐藏与顺序）：`columns` 先按 `table.columns` 列出的别名排，其余别名接在后面——维度在前、指标在后，各按配置顺序，也就是列表为空时的那个顺序；列出的别名结果里已经没有就跳过，重复的只画一次（准入会拒绝这两种，但投影是导出的）。它从前是白名单：声明过列的视图在托盘里加一个指标，查询跑了、读法也说了，表里却没有那一列；再加一个维度，同一个仓库出现两行而没有一列分得开。模型里没有「隐藏」，所以没有一列能被藏起来；将来要有，是显式的 `hidden`（记录表 D17-8 那一个词），而不是「没列出」。补在内核而不在编辑器里，所以每个宿主——工作台、嵌入、仪表盘面板——拿到的是同一张表。`schema` 以同样的描述按配置顺序覆盖每个别名——图表的类目与结果那句读法按问题的顺序说，不跟着表被拖成的列序走；（见 test/analysisProject.test.ts「table.columns orders and sizes, never hides」）
- 合计行来自 `compileAnalysisTotals` 的独立结果，因此 `AVG`、`DISTINCT_COUNT`、百分位等不可加指标也正确。**合计行上的每一格要么是整个范围的正确值，要么空着，绝不写一个误导的数**（零售场景第 3 批，scenarios.md 6.4 第 6 条），逐类判定：
  - `COUNT`、`SUM`（含公式指标：每条记录上的算式再求和）——整体就是它们的合计，正确；
  - `AVG`——无分组查询算的是全部记录的平均，不是各组平均的平均，正确；
  - `DISTINCT_COUNT`——全部记录里的去重数（不是各组之和，一个买家在两个渠道都买过只算一次），正确；
  - `PERCENTILE`——全部记录的那个分位（近似，与各组一样近似），正确；
  - `MIN`／`MAX`（数字、日期、文本）——全部记录里的最小／最大，是某一条记录的值，但它**就是**整体的最小／最大（最早的下单时间、最高的单价），正确，保留；
  - `DERIVED`——由各操作数的整体值算出（GMV 合计 ÷ 订单数合计 = 整体客单价），正确；
  - **`ANY`——空着**。它是「某一条记录的值」，对整个范围来说是随便一条记录的昵称，放在「合计」底下读成「整体的昵称」，属于谁都不是。`projectAnalysis` 的 `totals` 去掉 `ANY` 的别名（`wholeOf`），那一格与导出文件里都是空的；`overall`（指标卡的整体读法用）不动。（见 test/analysisTotals.test.tsx「a metric the whole range has no value of」）
- **源自己补的空桶（`dense`）上，`SUM` 是确知的 0，知道它空靠的是旁边的计数**：Wow 给 `dense` 的日期直方图（与日期部分）补出来的空桶按 `EmptyAggregationValues` 作答——计数 0、取值类指标（`SUM` 在内）`null`。但 `null` 自己说不出这一桶没有记录：有记录而没有一条带值的桶，`SUM` 在 MongoDB 与 Elasticsearch 上也是 `null`（#10469）。所以查询旁边多要一个隐藏的 `COUNT`（`analysis/askedBeside.ts`，别名 `<指标>__records`），带着这个 `SUM` 自己的条件——数整组的话，「已付金额」在只有未付订单的那个月就从确知的 0 变成没有数。条件相同的 `SUM` 读的是同一批记录，只要一个计数，按其中第一个起名；问题自己就有条件相同的 `COUNT` 时读它，不另要（`recordCounts`）。这个别名已被问题自己的分组或指标用了，就不要这个计数，也不把那一列读成它：同名要两次源会拒，读回来的又是别的记录的数。只在源对「没有记录」有答法的地方要：唯一的 `dense` 日期分组（别的类型上留下的 `dense` 不算数）、不分组的问题，以及每个问题的合计（`compileAnalysisTotals`）。它占 `maxMetrics` 的位置，排在币种的伴随指标之后、源算的线之前；它的条件占 `maxQueryFilterNodes` 的节点（守卫把每个指标的条件都数进去），合计那一条查询单独算。没有位置，或源不给计数（`analysis.count`），就不要，那里的 `null` 没有数——问题自己装得下的，不因这个计数被拒；币种的伴随指标同样遵守 `maxMetrics`（含 Wow 的 `MAX_METRICS` 天花板）与 `maxQueryFilterNodes`：余量放得下整套才发，放不下就不发，按混合币种（缺币种）读（#9910）。计数是 0，`SUM` 就读成 0 并标 `filled`（投影自己写的空除外，见上「没有量到的数不是一个数」的 `answeredEmpty`：日期与问题对不上的 `SUM` 计数也是 0，却没人量过它）（与内核自己补的洞同一条 Q14 规则：只在确知时补 0），`AVG`、派生等不可加的照旧 `null`；`missing: 'gap'` 时一律不补。这一桶因此不再是「谁也说不准的洞」，累计线、移动平均能穿过它（从前「每日退款金额」一补空桶，没有退款的那天是 `null`，累计线就不画了，scenarios.md 6.4 第 9 条）。它仍是补出来的：不写值标签，提示框说「0（这一天没有记录）」——与「补出来的 0 不标数」一致；指标带自己的条件时只写「0」，因为它的计数只说满足条件的一条也没有，说不了这一桶有没有别的记录（只在 `dense` 的轴上：别的轴上补的是行里缺的组，那里一条记录也没有，不管什么条件，照说；列上的 `dense` 分得开）。数据集的策略藏小组时（描述符的 `analysis.hidesGroups`，#10806）不要这个计数：回来的每一组里，每个指标都至少读了下限那么多条记录，计数不会是 0，而策略给每个指标读的那批记录各加一个计数，多要一个就多占一份 Wow 的 64 个指标。补出的空桶与藏起的小组一样整个不回来，引擎把缺的桶补在轴上、值是 `null`，不读成 0。不藏小组时，直角坐标图（`shapeCartesian`）、指标卡的迷你走势（`metricCard` 的 `trendRows`）与它没有合计行时按桶相加的「全部」同一读法（`answeredEmpty`），经 `rowReader` 读行的各族也是（全表见上「源自己补的空桶仍是确知的 0，投影写的空不是」）；那些族的 0 只是一个 0，不标 `filled`，提示框也不另说。（见 test/analysisChartGaps.test.ts「over a histogram the source filled (dense)」、test/metricCardPeriod.test.ts）
- 补出来的值说自己是补的：直角坐标图的点带 `filled`（这一点上哪些系列的值是补出来的——缺的时间桶、拆分缺的组合、源补的空桶），指标卡迷你趋势的点带 `filled: true`；画法据此不在它上面写数、提示框说「这一天没有记录」（源补的空桶上，指标带自己的条件时不说；[D23](decisions.md#d23-搁置待议的六条拍板2026-09-23) 的 Q14，见 [ui/analysis.md](ui/analysis.md) 的「缺值」一条）。只有补出的非空值带它：补成空（断开）的不是标记。
- 该查询与主查询共享同一调度预算，失败只使合计行不可用，不影响主结果。图表所需的派生整形也在此完成：`splitBy` 透视、饼图"其他"合并、漏斗累计与转化率、热力图矩阵、metric 卡片的比较值。metric 卡片带 `trend` 时的标题值按 `trend.headline` 取：最后一期（缺省）取那一期的桶，全部取合计行（`projectAnalysis` 的 `totals`），无合计行时按分桶求和；
- `compare` 与 `target` 在有无 `trend` 时同样生效，量的是与主数同一个跨度（见上「指标卡带 `trend` 时的主数」）。
- **分组值写成文本只有一种写法：`groupKeyText`**（`analysis/chart.ts`，null 与缺值为空串，数字、布尔按 `String`，其余按 JSON）——`ChartSpec.colors` 的键、透视系列的图例标签都是它，饼图与笛卡尔图查钉住的颜色也都经过它，所以同一个键在两种图里给同一个分类上色，而不是两条碰巧一致的路。（见 test/analysisChartView.test.tsx「colours a number, a boolean and null by one key in a pie and in a split」）
- **分组查询要的是 `limit + 1`，多出来的那一行是探针**（`analysisProbeLimit`，D20 Ⅷ）。聚合回答的是至多 `limit` 行，并不告诉调用方它省略了多少，所以"正好填满上限"曾是唯一可用的信号，而它本身是二义的：刚好这么多组，和被截到这么多组，长得一模一样。多要一行把猜变成问：那一行回来了，就是还有更多组；没回来，就是没有。`compileAnalysisTotals` 不受影响——合计查询本来就不带 `limit`；
- **探针不越过天花板**：天花板是 `limitBounds(capability, limits).max`——能力声明的 `maxLimit`、运行时的 `limits.maxAnalysisRows`（缺省 1,000，服务端 HTTP 守卫缺省收的，D42）与 Wow 自己的 `AGGREGATION_LIMITS.MAX_LIMIT` 取小，与「前 N 组」的准入同一个数，所以 `compileAnalysis`／`projectAnalysis` 收运行时的 `limits`，越过任何一个的查询是被**拒绝**而不是被回答，拿整份结果换一行探针不划算。因此**配置上限已经顶到天花板时不探**——没有行可要了——这一种保留旧读法：行数填满上限时记下 `AnalysisProjection.atLimit`，报成"可能被截断"（`analysis.result.at-limit`）。没有分组时也不探：无分组聚合按定义只答一行，`limit: 1` 于是被每一次成功的查询填满，而没有任何分组可以被截掉。上限缺失或不是正整数时原样发出，把拒绝留在它本来在的地方（Wow）——准入会拒绝这些，但编译是导出的，宿主可能拿没被准入的配置来编译；
- **`projectAnalysis` 把探针行读回来再丢掉**：回来的行数多于 `limit` 就是 `AnalysisProjection.truncated: true`，否则 `false`；`rows` 永远至多 `limit` 行，图表整形（占比、饼图的"其他"、漏斗）也只看这些行，否则屏幕上会出现一个表里没有的组的份额。`truncated` 与 `atLimit` 不会同时成立：前者是问出来的答案，后者是问不出来时剩下的那点线索。运行时据此报 `analysis.result.more-groups`（事实）或 `analysis.result.at-limit`（可能），见 [runtime.md#规则](runtime.md#规则)。**合计行不受影响**：它来自无分组查询，截没截断都覆盖范围内全部记录，这正是可见几行之和小于合计的原因。（见 test/analysisCompile.test.ts「the probe row」与 test/analysisProject.test.ts「the probe row read back」）

### 只保留与写出来的指标：`having.ts` 与 `formula.ts`

D20 屏 B 的两件事各有一个内核文件，都只是纯函数——托盘因此只剩标记，而「这份配置说得出来吗」只有一处答案：

- **`analysis/having.ts`** 把 Wow 的 `having` 读成／写成**一行一条比较**。`havingRows(having)` 交出 `{metric, operator, value}[]`：一个 `CONDITION` 是一行，一棵一层的 `AND` 是几行，**其余一律 `null`**——区间、集合、空值判断、任何位置上的 OR、嵌套的 AND 都不摊平。摊平会把作者写的那份配置换成一份他没写过的、下一次保存就覆盖掉原件的配置，而「我读不出来」是一句可以老实说的话。`withHavingRows(rows)` 反过来：一条写成 `CONDITION`，几条写成一棵 `AND`，一条都没有就整个不写；**没有值的行直接落掉**，所以存下去的配置永远是 Wow 收得下的那一份，编辑到一半的状态归组件自己拿着。`HAVING_OPERATORS` 是那六个比较，顺序就是选择框里的顺序；
- **`analysis/formula.ts`** 是两种写出来的指标的第一形态与它们的读法。`formulaMetric(left, right, fn, taken)` 造 Wow 的 `NUMERIC` 套 `BINARY`（两个字段相减再汇总），`derivedMetric(left, right, taken)` 造 `DERIVED`（前一个指标除以后一个）——都是**一张待改的卡片**，不是一个猜出来的答案。`expressionText`／`derivedText` 把式子说成作者会说的那句话（「金额 − 成本」「金额的合计 ÷ 客户数」，嵌套的加括号），列头、图例与图表的文字读法共用它。内核没有文案目录，说不出「金额的合计」或「记录数」，所以派生指标引用别的指标时，`metricReferenceText(fn, label, condition?)` 在列头文字里用控制字符标出「这是一个什么汇总的哪个指标」，界面的 `columnTitle` 用 `wordReferences` 把每一处换成那个指标自己列头的说法——被引用的指标有显示名时就是显示名本身，被引用的是派生指标时就是它自己那一句（已经标好）（test/formula.test.ts「wordReferences」、test/analysisProject.test.ts「marks the metrics it reads, each with its summary」）；`isFormula` 是「这条指标是卡片编得动的那一种吗」——一个操作两个操作数；`durationMetric(from, to, unit, taken)` 造「两个时刻之差」的平均（N3，卡片再换最小、最大、合计或百分位），`isDuration` 认它（`NUMERIC` 或 `PERCENTILE` 套 `DATE_DIFF`），它的读法是「付款时间 → 发货时间」。`EXPRESSION_OPERATORS` 与 `OPERATOR_SIGN` 是那四则运算和它们在任何语言里都一样的符号。

两者都不知道目录也不知道语言：`expressionText` 接一个 `nameOf` 回调，字段叫什么由调用处说。（见 test/having.test.ts「having rows」「formulas」；界面见 [ui/analysis.md#只保留一行一条比较](ui/analysis.md) 与 [ui/analysis.md#公式与派生写出来的指标](ui/analysis.md)）

### 条件的值取自数据：`candidates.ts`

一个文本条件（`EQ`／`NE`／`IN`／`NOT_IN`，`VALUE_CANDIDATE_OPERATORS`）的值可以从字段在数据里真有的值里挑，而不是闭着眼打。**问的是一次普通的分析**，不是另一种查询：`valueCandidatesConfig(definition, field, kinds, query?, limits?)` 造一份 `AnalysisViewConfig`——按字段取值分组（`TERMS`，别名 `value`）、数记录（`COUNT`，别名 `count`）、按数降序再按值升序（同数时顺序稳定）、前 `valueCandidateLimit` 个——于是它走 `validateAnalysis` 准入、`compileAnalysis` 编译、`withScopeFilter` 合并宿主作用域，与分析视图同一条路；Wow 聚合没有第二种写法要跟着同步。

- **哪些字段给**（`valueCandidateField`）：定义允许按值分组（能力里该字段的 `groups` 含 `TERMS`）且允许数记录（`count: true`）——这是 Wow 已经收得下的问题；一条记录在那儿只存一个字符串（`isSingleStringField`），分组键才是等值条件能比的值；字段**没有** `options`（封闭集合自己列、带标签）也没有 `remote`（宿主去搜）。只看根字段：元素里的字段按记录数出来的数不是谓词逐条判的那些元素；
- **上限**：`VALUE_CANDIDATE_LIMIT`（50：几十个值的字段——处理器、错误码——一次列全，又短得能读而不是滚），再被 `limitBounds` 的 `max`（定义的 `maxLimit`、`limits.maxAnalysisRows` 与 Wow 的 `AGGREGATION_LIMITS.MAX_LIMIT` 取小）压住；
- **全不全是问出来的**：编译照常多要一行探针（`analysisProbeLimit`），`readValueCandidates` 据此给出 `complete`——探针回来了就是还有更多值；顶在天花板上不探时，填满就算不全（可能不全）。**源隐去记录少的组时**（`analysis.hidesGroups`）从不算全，答案另带 `hidesGroups: true`：探针只说得出还有没有更多的组，说不出隐去了哪些，所以少一个值不等于数据里没有它；
- **分组不带哨兵桶**，和 `groupOfType` 给维度的默认相反：维度不能悄悄丢掉没有值的记录，而一张「可比的值」清单用不着它们——「没有值」是 `IS_NULL`，自己就是一个条件。同理，键不是非空字符串的行（空串、数字）读回来时落掉：空串是 `IS_EMPTY_STRING` 问的，数字不是文本条件比得了的；
- **打字缩小范围**（`valueCandidateNarrowing`）：字段给了 `CONTAINS` 就用子串（打「saga」要找到「QuotationSaga」），否则 `STARTS_WITH`，都没有就是 `null`——源缩不了，只能在手里缩（`narrowValueCandidates`，大小写跟字段的 `stringComparison` 走，与源的读法一致）。条件照字段自己的条件编译，大小写在内。

真实服务上验证过（Wow 补偿服务 `execution_failed`，2026-09-22）：`POST /execution_failed/snapshot/aggregation` 收 `groupBy: [{ type: 'TERMS', field: 'state.function.processorName', alias: 'value' }]`、`metrics: [{ type: 'COUNT', alias: 'count' }]`、`sort: [count DESC, value ASC]`、`limit: 51`，答回 51 行（处理器多于 50 个，于是 `complete: false`）；加上 `{ op: 'CONTAINS', value: 'saga', stringComparison: 'CASE_INSENSITIVE' }` 答回 43 个，齐了；`state.error.errorCode` 答回 11 个，其中一个是空串（落掉）。（见 test/valueCandidates.test.ts「offers the values of a text field the data can group by value, and of no other」「compiles the candidates as a count by value, most frequent first, one row past the limit」「narrows at the source by substring, else by prefix, else not at all」「reads the probe row as more values, and leaves out what cannot be compared with」） <!-- the request as the 9.x service received it on 2026-09-22, before D352b spelled the protocol in lower-kebab -->

## Dashboard 内核的规则

`validateDashboard` 的规则：

- `cfg.fields[].name` 非空、符合字段语法且唯一；`required`／`multiple` 只能是 `true`；必填要有默认值；默认值按筛选自己的种类判、单值筛选只有一个值；`options` 是空数组时 warning；最多 `MAX_DASHBOARD_FILTERS` 个（`src/dashboard/validateFilters.ts`，规则见 [model.md#dashboard-配置](model.md#dashboard-配置)）；
- `timeGrouping` 有至少一个、不重复的 Wow 日期粒度，默认值在其中；
- `panels` 数量不超过 `RuntimeLimits.maxDashboardPanels`，该检查先于创建任何子 runtime；
- `panels[].id` 非空且全局唯一，重复或为空报 error（面板 id 是运行时查找、布局 key 与错误归属的依据）；
- `layout` 的 `x`、`y` 为非负有限整数，`w`、`h` 为正有限整数，且 `x + w` 不超过栅格列数，否则面板会在适配层消失或重叠；`y + h` 不超过 10 000 行（`dashboard.layout.out-of-rows`，点名面板 id 与这个上限；#9925），否则放一个面板要一行一行走到它那里，页面卡死；摆放（`placePanel`、`arrangePanel`、`freeSpot`）只在准入收下的面板之间进行，存着的越界面板不参与，手势也就不会走到它那里；这个上限只是兜底，摆放仍是一行一行地走，改成在候选行之间跳是后续的事；
- `bindings[].dashboardField` 必须在 `cfg.fields` 中，`bindings[].panelField` 必须在被引用实例的定义中，且两者是同一筛选类型（`sameFilterType`：`datetime` 接得上 `date`，`string` 接得上 `enum`；六类之外的种类只接同一种类）；`auto` 只能是 `true`；
- 全局筛选按 `cfg.fields` 与传入的 `kinds` 走 `validateFilter`，因此自定义 kind 与值形状同样受检；
- 同一面板内 `bindings[].dashboardField` 不能重复（一个筛选叶子只能替换成一个目标字段，一对多展开的布尔语义未定义）；
- **每个数据面板必须绑定整板条件树（`boardCondition`：固定范围 `cfg.fixed`；板子没有自己的 `filter`，D27）实际引用的全部字段**，否则部分映射无法保持布尔语义（`region = CN OR product = X` 丢掉一支会错误收窄，视为真会抹掉整个条件），缺绑定报 error。**板子的筛选不在此列**：它们之间是 AND，没接上的筛选不到这个面板只是问得更宽（D22 F「不受此筛选影响」），见 `panelFilterTree`；
- 映射后的树——固定范围，AND 上每个接上的筛选的默认值——还要以被引用定义的字段与 `kinds` 再跑一次 `validateFilter`，因为目标字段可能限制了操作符或候选，类型相同不等于可接受同一条件（一个 `enum` 字段收不下它选项之外的默认值）；
- 该次校验同时重新核对深度与节点预算，两棵各自合规的树 AND 合并后仍可能超限，超限记为该面板的 error 而不进入编译；
- 被引用实例必须是 Record 或 Analysis；
- **被引用实例的可见范围必须覆盖 Dashboard 自身的范围**：`personal` Dashboard 可以引用任何可读实例，`shared` Dashboard 只能引用 `shared` 或 `system` 实例，`system` Dashboard 只能引用 `system` 实例（系统视图全局可读，共享视图只属于一个租户，D81；`coversScope`），否则产生 error 级 Issue，UI 提示先把被引用视图另存为共享。打开时若某个被引用实例不可读（已删除或无权限），只有该面板显示"不可访问"，其余面板照常工作。内容面板规则见 [Dashboard 骨架与内容面板](#dashboard-骨架与内容面板)。
