---
title: 从服务发布数据集
description: 通过单个 JSON 文件基于服务数仓表声明数据集，自动继承访问策略与脱敏规则，并以统一查询语言进行分析查询。
outline: deep
---

# 从服务发布数据集

只需一份 JSON 声明文件，即可将服务的数仓表发布为受治理、可对接 BI 的分析接口——无需手写 SQL 控制器，也无需重复维护安全规则。数据集会自动从服务 Manifest 继承 `@Sensitive` 脱敏与聚合访问策略，按调用方的租户、所有者与空间隔离数据，并与快照模型共享同一套统一查询语言。（跨服务或免发版发布的数据集见[分析目录](../data/datasets)。）

## 声明数据集 {#declare-a-dataset}

在类路径 `META-INF/wow/dataset/` 下放置名为 `<context>.<dataset>.json` 的文件。*（数据集文件格式在 10.0 中仍为实验性，10.x 次版本可能调整键名或结构。）* 以下示例展示 eShop 订单服务如何基于 ClickHouse 扁平订单视图发布销售数据集：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/META-INF/wow/dataset/eshop-ordering.sales.json -->

```json
{
  "title": "Sales",
  "identity": "id",
  "eventTime": "commit_time",
  "scope": { "tenant": "tenant_id", "owner": "owner_id", "space": "space_id" },
  "storage": { "table": "eshop_ordering__order__state_flat" },
  "fields": {
    "id": { "types": ["string"], "nullable": false, "description": "The commit of the order's current state: ref@version." },
    "tenant_id": { "types": ["string"], "nullable": false },
    "aggregate_id": { "types": ["string"], "nullable": false, "description": "The order's id." },
    "owner_id": { "types": ["string"], "nullable": false, "description": "The buyer whose checkout the order is: its owner." },
    "space_id": { "types": ["string"], "nullable": false },
    "version": { "types": ["integer"], "nullable": false },
    "commit_time": { "types": ["string"], "semantic": { "type": "temporal-date" }, "nullable": false },
    "deleted": { "types": ["boolean"], "nullable": false },
    "status": { "types": ["string"], "nullable": false, "description": "SUBMITTED, AWAITING_VALIDATION, STOCK_CONFIRMED, PAID, SHIPPED or CANCELLED." },
    "totalAmount": { "types": ["decimal"], "nullable": false, "description": "The order's total: each line's unit price times its quantity." }
  }
}
```

| 属性 | 说明 |
| --- | --- |
| `title` | 数据集展示名称 |
| `identity` | 租户内唯一标识一行的列：作为 `id` 过滤的目标，并在租户列之后充当列表、分页与游标的决胜排序列。非时间字符串与整数键支持 `id`/`ids` 过滤（整数键仅匹配规范 ASCII 整数文本 `0` 或 `-?[1-9][0-9]*`，非规范文本不命中任何行）；小数与时间类型的 `identity` 仍参与行排序，但拒绝 `id`/`ids` 过滤。`cursor` 或 `stream` 读到游标位置相同（租户、`identity` 与排序值均相同）的两行时会失败，而不是漏掉其中一行，未加 `FINAL` 读到的未合并 `__state` 行就可能如此：请声明每行唯一的 `identity`，或不声明。严禁指向敏感列（[见下文](#protection)） |
| `eventTime` | 相对时间过滤的默认列及 `FIRST`/`LAST` 指标的排序列，同样严禁指向敏感列 |
| `scope` | 映射每行 `tenant`、`owner`、`space` 的列，确保调用方仅看到自身作用域内的行。作用域键列必须为非时间字符串或整数（布尔、小数、浮点与时间作用域键会在绑定时被拒绝）；整数作用域键仅匹配规范 ASCII 整数文本（`0` 或 `-?[1-9][0-9]*`），非规范调用方标识按空结果静默收口。无租户列的表可设为 `"tenantless": true`（归属默认租户；ClickHouse Sink 写入的表均含 `tenant_id`，对其声明 `tenantless` 或改用其他租户列会被拒绝）。配置 `access` 可改由聚合访问策略控制可见行（[见下文](#rows-of-an-aggregate-with-an-access-policy)） |
| `storage` | 后端存储绑定：ClickHouse 下指定 `table` 及可选 `deduplicate`（默认 `"NONE"`，合并类 MergeTree 引擎，或本地引擎为合并类且分片键仅引用本地排序键列的 `Distributed` 表可设 `"FINAL"`）。因 `<ctx>__<agg>__state` 为 `ReplacingMergeTree`，直接读取且未设 `"deduplicate": "FINAL"` 会读到未合并的历史提交行；优先使用已按 `_state FINAL` 构建的 `<ctx>__<agg>__state_flat`，或在 `_state` 上设置 `"deduplicate": "FINAL"` |
| `lineage` | 保护血缘来源：`source`（默认）或 `none`（[见下文](#protection)） |
| `fields` | 各列定义（`types`、`nullable` 及可选 `semantic`、`enum`、`description`）。状态中的 `BigDecimal` 对应 `decimal`、`BigInteger` 对应 `integer` 并保留完整精度（[ClickHouse](../operate/clickhouse#the-columns-and-the-ddl)）；ClickHouse 返回小数时会省略末尾零（`2.50` 返回 `2.5`） |

- **字段级脱敏：** 字段可声明比来源更严格的脱敏规则，如 `"sensitive": {"level": "confidential", "keepSuffix": 4}`；将 `keepSuffix` 替换为 `"redact": true` 则返回 `null`（保密级数值字段因无文本片段可保留，须采用此方式）。
- **运行期覆盖：** 工作目录下 `<wow.query.dataset.config-directory>/wow/dataset/`（默认 `config/wow/dataset/`）中的同名文件优先于类路径文件，便于运维免构建微调数据集。

## 保护跟随来源 {#protection}

无论数据集 JSON 是否显式写出 `sensitive`，只要底层表是 ClickHouse Sink 为本服务 Manifest 中聚合生成的表，列就会自动继承状态属性的 `@Sensitive` 保护——Wow 复用 Sink 写入 `wow_catalog` 时的同一解析函数读取 Manifest，避免维护两份规则。`CONFIDENTIAL` 列在结果中自动脱敏，且禁止按值过滤或排序。完整的跨场景脱敏与可见性规范见[脱敏与可见性](../reference/masking-and-visibility)。

| 表 | 自动继承保护的列 |
| --- | --- |
| `<ctx>__<agg>__state_flat` | 所有对应状态 `@Sensitive` 属性的扁平列，脱敏方式与状态读取一致 |
| `<ctx>__<agg>__state` | 上述扁平列，外加含受保护值的 `state`、`state_numbers` 文档列 |
| `<ctx>__<agg>__state_events`、`<ctx>__<agg>__events` | 含受保护值的 `state`、`state_numbers`、`events`、`body` 文档列 |
| `<ctx>__<agg>__state_mv`、`<ctx>__<agg>__events_mv` | 与其填充并读取的 `_state`、`_events` 相同 |

启动时强制执行的数据集保护规则：

- **声明只能收紧，不能放宽：** 字段可提高敏感级别或减少保留字符数；若比来源更宽松，节点拒绝启动。放宽保护须随代码评审修改 `@Sensitive`，或改用[分析目录](../data/datasets#sources)。
- **`identity` 与 `eventTime` 严禁受保护：** 两列均按原值参与过滤、决胜排序和 `FIRST`/`LAST` 指标计算，指向敏感列会导致节点拒绝启动。
- **禁止暴露含敏感值的文档列：** 脱敏只能整列生效而无法遮蔽 JSON 文档内部字段。请改读 `_state_flat` 中的独立标量列；`_state_events` 的 `events` 与 `_events` 的 `body` 始终按 `confidential` 拒绝读取。
- **非状态表须声明 `"lineage": "none"`：** 由作者断言自建视图或非 Wow 表不含状态 `@Sensitive` 值（在含受保护列的已知 Sink 表上声明 `none` 会被拒绝；未知表未声明 `lineage` 时返回 `409 wow.query.dataset-unavailable`）。完整血缘不变量见[脱敏与可见性](../reference/masking-and-visibility#dataset-and-ai-tool-visibility-alignment)。

## 有访问策略的聚合的行 {#rows-of-an-aggregate-with-an-access-policy}

若数据集每行对应某个受访问策略保护的聚合（[编写访问策略](./ownership#write-an-access-policy)），可在 `scope` 中绑定该聚合及其 ID 列，由策略的 `read` 规则替代所有者和空间列：

<!-- sample: fragment -->

```json
"scope": { "tenant": "tenant_id", "access": { "aggregate": "shop.order", "id": "order_id" } }
```

访问策略在数据集上的判定规则：

- **以聚合当前状态为准：** 调用方能否读取某行，取决于其**此刻**是否有权读取所属聚合，与该行写入时的历史状态无关。在 ClickHouse 上，属性取自 `<context>__<aggregate>__state` 中该聚合的最新提交，因此所有者转让或属性变更在 Sink 写入后即刻生效。新版本新增的访问属性会在新版 Sink 启动时创建 `access_<name>` 列，待旧节点全部停机后的访问遍历完成盖章（[重放](../operate/replay#access-attributes)）或聚合下次提交后生效。
- **按聚合全有或全无：** 策略谓词仅基于聚合属性判定（绝不依赖行内业务列），列表、分页、计数与聚合统计看到完全一致的行集。
- **无属性则不可见：** Sink 尚未写入某聚合的属性前，受策略限制的调用方看不到该聚合的任何行（被授予全量读权限的调用方则可看到全部行）。
- **服务自身与受信任代码：** 服务以自身身份（`Caller.service`）读取时绕过访问策略，但仍限定在自身租户内。`NodeQueryApi.trusted()` 不带调用方，会跨**所有**租户读取——向调用方返回结果时必须自行按租户过滤（处理器中的 `SubscriptionContext.queries` 固定在提交所属租户内）。
- **绑定校验守卫：** ID 列必须为 `String` 类型，且目标聚合须属于本服务。在已知 ClickHouse Sink 表上（[保护](#protection)），绑定该表对应聚合时必须使用 `aggregate_id` 列（指定其他列会被拒绝）。基于受访问策略保护聚合的表（本服务声明了 `accessPolicy(aggregate = …)` 或 Manifest 声明了访问属性）构建数据集时，必须绑定该聚合，否则节点拒绝启动；绑定后仅由承载该聚合的节点提供查询。若数据集文件读取的是本服务某聚合的表，而本节点并不承载该聚合，则无论如何声明都会拒绝启动，因为只有承载它的节点才知道它是否受访问策略保护：请由承载该聚合的节点提供该数据集。未配置访问策略的聚合照常沿用所有者与空间列过滤。

## 行从哪里来 {#where-the-rows-come-from}

装配任一数据集后端后即自动启用数据集能力：

- **ClickHouse：** 类路径引入 `wow-clickhouse`，并配置 `wow.clickhouse.endpoint`（或提供 ClickHouse `Client` Bean）。开启 `wow.clickhouse.sink.enabled: true` 即可自动将已发布聚合的提交写入 `<context>__<aggregate>__state_flat` 等查询表（[ClickHouse](../operate/clickhouse)）。
- **PostgreSQL：** 引入 `wow-postgres`、提供 `DataSource` Bean 并开启 `wow.postgres.dataset.enabled: true`（[PostgreSQL 数据集](#postgresql-datasets)）。

## PostgreSQL 数据集 {#postgresql-datasets}

PostgreSQL 数据集后端**默认关闭**（`wow.postgres.dataset.enabled: false`），避免使用 PostgreSQL 做事件溯源、同时使用 ClickHouse 做分析数据集的服务在启动时产生冲突。需要直接基于 PostgreSQL 表或视图提供只读数据集时显式开启：

<!-- sample: fragment -->

```yaml
wow:
  postgres:
    dataset:
      enabled: true
      schema: analytics
      metadata-ttl: 30s
      max-offset-window: 5000
      fetch-size: 128
```

- **读取对象：** `"storage": { "table": "orders" }`（默认解析到 `wow.postgres.dataset.schema`，默认为 `public`）或带 schema 限定名 `"storage": { "table": "analytics.orders" }` 指向的任意已有只读表或视图。当同一节点同时启用 ClickHouse 与 PostgreSQL 数据集后端时，每份数据集文件还须在 `storage` 中显式声明 `"backend": "postgres"` 或 `"backend": "clickhouse"`（其他未知 `storage` 属性会在绑定时被拒绝）。
- **血缘与脱敏：** PostgreSQL 数据集不自动继承 Manifest 敏感血缘，因此必须声明 `"lineage": "none"`（否则数据集会以 `409 wow.query.dataset-unavailable` 不可用状态暴露），并在数据集字段上显式声明所需 `sensitive` 脱敏规则。
- **`wow.postgres.dataset.data-source`：** 可选指定 Spring `DataSource` Bean 名称；未配置时使用唯一的 `DataSource` Bean。
- **`wow.postgres.dataset.metadata-ttl`：** 从 `pg_catalog` 读取的列元数据缓存时长（默认 `1m`；设为 `0` 则每次查询重新加载）。
- **`wow.postgres.dataset.max-offset-window`：** 偏移分页（`paged`）可到达的最大位置 `offset + limit`（默认 `10000`；设为 `0` 移除存储上限，仅受查询预算约束）。深分页请优先使用 `cursor` 游标。
- **`wow.postgres.dataset.fetch-size`：** 流式列表查询每次 JDBC 往返拉取的行数（默认 `256`）。
- **`wow.postgres.operation-timeout`：** 默认 `30s`，与 PostgreSQL 事件溯源存储（日志、快照、租约、检查点）共用；对数据集仅约束 `pg_catalog` 元数据读取，数据集查询本身受各自查询预算超时约束。

## 企业级数据集策略 {#dataset-policy-resolver}

第 3 层企业级策略用于在源聚合访问策略（第 1 层声明式规则与第 2 层服务策略）之上对接外部策略决策点（例如 CoSec 数据策略）。注册一个或多个 `DatasetPolicyResolver` Spring Bean，宿主会自动通过 `DatasetPolicyResolver.allOf(...)` 组合：

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import org.springframework.context.annotation.Bean

@Bean
fun enterpriseDatasetPolicy(): DatasetPolicyResolver = DatasetPolicyResolver { caller, _, _ ->
    if (caller.hasRole("analyst") != true) {
        DatasetPolicyDecision.deny()
    } else {
        DatasetPolicyDecision.of(
            rowFilter = AccessPredicate.Comparison.of(
                AccessAttribute.single<Any, String>("region", String::class.java),
                AccessOperator.EQUAL,
                listOf("us-east"),
            ),
            columnActions = mapOf(
                "customer_phone" to ColumnAction.MASK,
                "customer_ssn" to ColumnAction.DENY,
            ),
            minGroupCount = 10,
        )
    }
}
```

每条 `DatasetPolicyDecision` 均**只能收紧、绝不放宽**——永远不会削弱租户隔离、源聚合访问策略或静态 `@Sensitive` 脱敏：

- **行过滤（`rowFilter`）：** 始终与源聚合策略按 `AND` 求交（`DatasetPolicyDecisions.intersect`）。返回 `DatasetPolicyDecision.deny(code)` 会立即拒绝读取（默认返回 `403 wow.auth.forbidden`）。
- **按列动作（`columnActions`）：** 支持 `ALLOW`、`MASK`（禁止参与过滤/排序；保留静态脱敏形态，否则文本列脱敏为 `***`、非文本列返回 `null`）、`REDACT`（返回 `null` 或省略）与 `DENY`（禁止投影、过滤、排序与聚合）。多条策略合并时严格取更严动作（`DENY > REDACT > MASK > ALLOW`），底层静态敏感度不变；任何指向未知列的非 `ALLOW` 动作均按闭失败拒绝本次读取。
- **最小分组数（`minGroupCount`）：** 可选 k-匿名最小分组阈值（`>= 1`）。大于 `1` 时，拒绝行级读取（`SINGLE`、`LIST`、`PAGED`、`CURSOR`、`STREAM`）与窗口指标（`TOTAL`、`RUNNING`、`PREVIOUS`、`RANK`），将小于 `minGroupCount` 的 `COUNT` 结果归零为 `0`（`exact: false`），并隐藏命中记录数不足 `minGroupCount` 的 `AGGREGATION` 分组（或未分组汇总行；请将 `minGroupCount` 保持在不大于 `wow.query.budgets.*.count-limit`，或将 `count-limit` 设为 `0`）。存在多个解析器时取所有 `minGroupCount` 的最大值 `max`。
- **服务身份与受信任读取：** 以服务自身身份（`Caller.service`）发起的读取会绕过 `DatasetPolicyResolver`（第 3 层），但仍限定在自身租户内并保留静态 schema 脱敏。`NodeQueryApi.trusted()` 不带调用方，绕过第 3 层并跨**所有**租户读取（必须自行按租户过滤；除非显式调用 `revealed()`，静态脱敏仍然生效；处理器中的 `SubscriptionContext.queries` 固定在提交所属租户内）。

## 查询它 {#query-it}

| 请求 | 返回内容 |
| --- | --- |
| `POST /wow/dataset/<context>/<dataset>/query` | 对数据集执行查询 |
| `GET /wow/dataset/<context>/<dataset>/query` | 返回数据集的能力描述 |
| `GET /wow/dataset` | 列出当前调用方可见的数据集 |

请求体使用统一[查询语言](../reference/query-language)（例如按 `status` 分组并对 `totalAmount` 求和的 `aggregate` 查询）。调用方自动限定在自身租户、所有者与空间范围内。在 Kotlin 中可通过 `QueryApi.of(caller).datasets(DatasetName.of(context, dataset), rowType)` 执行相同查询。

- **并发舱壁与状态码：** `wow.query.dataset.max-concurrent`（默认 `8`）为数据集查询提供独立并发舱壁，避免分析负载挤占数仓 Sink 写入；超限时短暂等待后返回 `429 wow.query.busy`。当前不可用的数据集（如包含本节点无法识别的目录保护规则）返回 `409 wow.query.dataset-unavailable`，未知数据集返回 `404 wow.query.dataset-not-found`。冷启动期间在 Sink 建表前，空事件日志返回精确的 `0`；若日志已有提交，则在建表完成前 HTTP 响应携带 `Wow-Freshness: rebuilding`，计数与分页返回 `exact: false`。
- **非有限浮点数与 PostgreSQL `numeric`（`NaN`、`±Infinity`）：** 任何查询只要读到已存储的 `NaN` 或无穷大——无论出现在返回行、过滤比较、排序、`terms`/`histogram` 分组、指标（含表达式、`first`/`last` 排序键及指标过滤）还是游标位置中——都会在 `having` 或 `limit` 截断前在所有后端一致失败，返回 `500 wow.query.failed` 并指明对应字段、分组或指标（按带索引浮点列或 `numeric` 列排序且带 `limit` 时，存储层可能在读完前置有限行后提前终止）。被租户、访问策略或既非浮点列也非 PostgreSQL `numeric` 列的过滤条件排除的行不会被读取，也不会触发失败。在 PostgreSQL 上，非有限守卫会将浮点列与 `numeric` 列的过滤条件包在 `CASE` 中（使该列上的索引无法用于这些条件），将浮点列与 `numeric` 列的聚合指标通过物化 CTE 校验，并在带守卫的普通视图外加 `OFFSET 0` 围栏（阻止索引序与 `LIMIT` 穿透视图下推）。有限输入运算溢出仍遵循[表达式溢出规则](../reference/query-language#search-and-expressions)。如需安全提供此类列，请通过视图将其转为 `NULL`——ClickHouse 使用 `ifNotFinite(ratio, NULL) AS ratio`，PostgreSQL 浮点列使用 `CASE WHEN ratio IN ('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8) THEN NULL ELSE ratio END AS ratio`，PostgreSQL `numeric` 列使用 `CASE WHEN amount - amount = 'NaN'::numeric THEN NULL ELSE amount END AS amount`——并将该列声明为 `"nullable": true`。
- **PostgreSQL 时间值与过滤操作数范围：** 对 PostgreSQL `date`、`timestamp` 与 `timestamptz` 列的过滤条件要求下沉后的比较边界落在 `-4712-01-01T00:00:00Z`（公元前 4713-01-01）至 `+294276-12-31T23:59:59.999999Z` 之间（日期过滤按毫秒粒度比较）；任何下沉后超出该范围的条件——包括相对时间过滤或下沉后越过上界的 `gt`/`lte` 条件——会直接返回 `400 wow.query.invalid`（`storage-unsupported`），而不会静默绑定为 `-infinity` 或在 PostgreSQL 中失败。已存储的 `'infinity'` 与 `'-infinity'` 在记录读取（`list`、`single`、`page`、`cursor`、`stream`）中一致返回 `"infinity"` 与 `"-infinity"`，并正常参与排序和比较（包括 `first`/`last` 排序键）；而在参与日期计算（`date-histogram`、`date-part`、`date-diff`）时，存活行上的无穷时间会在 `having` 或 `limit` 截断前返回 `500 wow.query.failed` 并指明分组、指标或列名（`date-diff` 只要任一操作数为无穷时间即拒绝，即使另一端为 `NULL`；按带索引列排序且带 `limit` 时可能在前置行提前终止）。强类型 Kotlin/Java 行模型（`datasets(name, rowType)`）中的 `Instant` 属性无法反序列化 `"infinity"`/`"-infinity"`——此类开区间列应声明为 `String`，或在视图中转为 `NULL`（`CASE WHEN isfinite(valid_to) THEN valid_to END AS valid_to`）并声明 `"nullable": true`。如需对开区间表做日期计算，请在查询中过滤掉两端的无穷时间（例如 `valid_to gte "0001-01-01T00:00:00Z"` 且 `valid_to lt "9999-12-31T00:00:00Z"`），或使用该视图映射。

## 读取对端托管的数据集 {#read-datasets-a-peer-hosts}

没有数据集后端的服务，可以向托管数据集的服务查询：在该对端的 `wow.peers.<context>.datasets`*（10.0 中为实验性）*下列出数据集。分析目录托管它发布的全部数据集：

<!-- sample: fragment -->

```yaml
wow:
  peers:
    analytics-catalog:
      contract: manifest
      url: http://analytics-catalog:9097
      datasets: ["*"]
```

此后 `QueryApi.of(caller).datasets(…)` 与处理器中的 `context.queries.datasets(…)` 会通过 HTTP 查询该对端，并使用该对端自己的 `mode`。

- **条目：** `*` 表示任意数据集，也可写 `<context>.*` 或 `<context>.<dataset>`；最具体的条目决定托管方。写成其他形式或重复列出时，节点拒绝启动。
- **路由：** 本节点提供的数据集始终在本节点读取，即使它对调用方隐藏、当前不可用（`409`）或网关重建失败。列在本节点自身上下文下的 `datasets` 也留在本节点，不向对端读取。其他数据集先找列出的托管方，再找数据集所属上下文的对端，都没有则拒绝。`trusted()` 查询不会离开本节点。
- **行与敏感值：** 调用方能看到哪些行、哪些服务可以读取（`wow.callers.<service>.reads`），由托管方决定。处理器只读取其提交所属的租户。分析目录不共享任何 `DISPLAY` 值（`wow.query.sensitivity.display-shared: false`），因此对它的 `revealed()` 读取返回 `403`。
- **托管方不可用时：** 查询以 `wow.peer.unavailable` 失败；订阅会等待，待托管方恢复后再处理该提交。

## 订阅分析目录 {#subscribe-to-an-analytics-catalog}

需要关联多个服务数仓表、或由分析师评审发布而无需发版的数据集，应交由**分析目录**管理：分析目录将每个版本发布为 ClickHouse 视图（[数据集与分析目录](../data/datasets)）。具备 `wow-clickhouse` 数据集后端且已连接至目录所在 ClickHouse 数仓（拥有 `wow_datasets` 及已发布视图底层源表的 `SELECT` 权限）的服务，引入 `me.ahoo.wow:wow-analytics-catalog-client`*（10.0 中为实验性）*并开启 `wow.query.dataset.catalog.enabled: true`，即可在本地同步并提供目录发布的数据集（仅配置 PostgreSQL 数据集后端的节点会拒绝 ClickHouse 目录发布）：

<!-- sample: fragment -->

```yaml
wow:
  query:
    dataset:
      precedence: file-first
      catalog:
        enabled: true
        endpoint: http://analytics-catalog:8087
        channel: stable
        app: retail-web
        contexts: [shop]
        tags: [retail]
        poll-interval: 30s
        reconcile-interval: 5m
        request-timeout: 10s
        lkg-path: /var/lib/wow/catalog-lkg.json
        headers:
          Authorization: "Bearer ${CATALOG_FEED_TOKEN}"
```

- **必须有查询面与数据集后端：** 开启订阅的节点在查询面关闭（`wow.query.enabled: false`）时会拒绝启动（需开启 `wow.query.enabled` 或关闭订阅）；查询面开启但没有数据集后端时同样拒绝启动，此时应关闭订阅并改为[向托管对端查询](#read-datasets-a-peer-hosts)。
- **筛选条件（`channel`、`app`、`contexts`、`tags`）：** 作为查询参数传给 `GET /analytics-catalog/publications`。`channel` 默认为 `stable`。`app`、`contexts` 与 `tags` 均按逻辑或（OR）匹配各数据集的 `distribution.targets`（`app` 还会同时选定匹配的 `appOverrides` 固定版本）：三者均未配置时接收全部已发布数据集；一旦配置任一选择器，未命中该目标的数据集会被排除。目录发布流所需鉴权头通过 `headers` 发送（[分析目录控制台](../operate/analytics-catalog-console#who-may-do-what)）。
- **轮询与全量对账（非 SSE）：** 订阅客户端按 `poll-interval`（默认 `30s`）通过 HTTP 以有界游标分页（`limit`、`after` 与 `next`，每页请求 50 个数据集，单页请求受 `request-timeout` 约束，默认 `10s`）携带增量游标 `since` 轮询 `GET /analytics-catalog/publications`——增量轮询已对下线、改投或移出通道的数据集下发 `RETIRED` 撤回墓碑；每 `reconcile-interval`（默认 `5m`；设为 `0` 则每次轮询均全量拉取）不带 `since` 做一次全量对账。单次同步会先收齐所有分页再原子应用，因此中途失败、超时、取消、重复分页令牌或超过 1,000 页都不会应用残缺结果或覆盖 LKG，下次轮询自动从第 1 页重新开始。直接调用方可传入 `limit`（`1..100`，按读取的数据集数计）与 `after`（上一页返回的 `next` 令牌）；两者均省略时，读取不超过 100 条数据集快照（目标筛选前）则整页返回，超出则以 `400` 拒绝。目录的 `Dataset` 快照正在重建或落后时会拒绝全量对账的每一页。已同步节点在同一轮内回退为增量轮询；冷启动时先加载 LKG 快照，从下一次轮询开始增量轮询。两种情况下，全量对账都保持待做，直到目录作答。任意一页响应缺少通道、游标、`incremental` 标记或 `next`（`null` 或非空令牌），通道不符，分页中途切换全量/增量模式，或以增量回答全量请求时，本次轮询失败且不作任何改动。无论全量还是增量，只要任意一页含有未写明数据集名称的发布，节点就只应用能识别名称的部分，不会因缺席而移除任何数据集，并在下一次改为全量拉取。
- **冷启动兜底（`lkg-path`）：** 配置后，每次同步成功的快照会原子落盘到 `<lkg-path>.<digest>`（`<digest>` 为选定订阅 URL 的 SHA-256 前 16 位十六进制，排除 `headers` 与 endpoint 用户信息）。节点冷启动时若目录不可达，会自动加载最近一次有效（LKG）快照继续提供查询。含有未写明数据集名称的发布的响应不会落盘。
- **同名优先级（`wow.query.dataset.precedence`）：** 控制本地文件数据集（`META-INF/wow/dataset/` 或 `config-directory`）与目录发布同名 `<context>.<dataset>` 冲突时的裁决策略：`file-first`（默认，本地文件优先）、`catalog-first`（目录覆盖本地文件；目录撤回后自动恢复本地文件）或 `reject-conflict`（拒绝同名目录发布）。
- **Actuator 健康检查（`wowDatasetCatalog`）：** 开启 `wow.health.enabled` 时与 `wow` 并列暴露：
  - `OUT_OF_SERVICE`（`reason: initial catalog sync pending`）：首次同步尚未完成；
  - `UP`：同步正常、LKG 持久化健康且无数据集监听器提交失败，列出已生效 `datasets` 数量、任何被拒（`refused`）数据集名称，以及历史上曾发生过的累计 `commitFailures`；
  - `DEGRADED`（`commitFailures`、`failedCommits: {<数据集>: <异常类名>}`、`datasets` 及任何 `refused` 数据集名称）：已同步且 LKG 持久化健康，但一个或多个数据集在监听器提交阶段失败——每次轮询都会重试该变更：失败的写入与暂扣还会要求一次全量拉取，移除、暂扣数据集的撤下与 `catalog-first` 本地文件恢复则无需全量拉取；待后续变更提交成功后恢复 `UP`；
  - `DEGRADED`（`degraded: lkg-persist-failed`、`lkgPersistFailure: <异常类名>`、`datasets` 及任何 `refused` 数据集名称）：已同步但最近一次 LKG 快照写入失败——后续每次成功轮询都会重试落盘，写入成功后恢复 `UP`（请确认 `wow.query.dataset.catalog.lkg-path` 指向可写路径）；
  - `DEGRADED`（`degraded: catalog-unreachable`、`servingLkg`、`datasets` 及任何 `refused` 数据集名称，加载 LKG 时附带 `savedAt`；若目录变得不可达之前快照尚未成功写入，同时附带 `lkgPersistFailure`）：轮询失败但节点仍持有已同步或 LKG 快照并继续提供查询；或目录可达、增量轮询成功，但目录因快照正在重建或落后而拒绝到期的全量拉取；
  - `DEGRADED`（`degraded: catalog-feed-incomplete`、`datasets`）：最近一次响应中有未写明数据集名称的发布；在响应写明全部名称之前，每次轮询都是全量；
  - `DOWN`（`degraded: catalog-unreachable`）：目录不可达且节点既无已同步数据集也无 LKG 快照可服务。

## 联邦数据集 BFF {#federated-dataset-bff}

当界面或分析工作台需要同时查询多个 Wow 服务提供的数据集（例如服务本地受治理数据集与分析目录）时，**Wow Insights** 服务端提供由 `wow.bff.datasets.*` 配置的联邦数据集 BFF*（10.0 中为实验性；完整契约见 [Wow Insights › 联邦数据集 BFF](../data/insights#federated-dataset-bff) 与[模块配置参考](../reference/module-configuration#wow-bff-datasets)）*：

<!-- sample: fragment -->

```yaml
wow:
  bff:
    datasets:
      prefix: /api/datasets
      timeout: 30s
      connect-timeout: 5s
      upstreams:
        ordering: http://ordering-service:8080
        catalog: http://analytics-catalog:8087
```

- **目录聚合与路径改写：** `GET /wow/dataset`（支持可选 `?tag=<tag>` 与 `ETag`/`304`）并发请求全部上游，并将每条目录项的 `path` 改写为 `{prefix}/{upstream}/wow/dataset/...`（`prefix` 默认 `/api/datasets`，须以 `/` 开头且不以 `/` 结尾）。发往 `{prefix}/{upstream}/wow/dataset` 及其子路径的请求均透明转发至对应上游；`connect-timeout`（默认 `5s`）约束 TCP 建连，而 `timeout`（默认 `30s`）分别约束每次目录拉取、代理响应头等待以及流式响应体相邻读取之间的空闲间隔。
- **同名上游优先级：** `upstreams` 为有序映射——当多个上游返回同一数据集 `name` 时，在**有应答的上游中按配置顺序排在最前者胜出**。每个上游都须是 Wow 服务本身（不支持级联代理另一个数据集 BFF）。
- **部分故障与调用方拒绝：** 部分上游失败而至少一个上游成功时，`GET /wow/dataset` 返回可用数据集并在 `missing` 数组中列出降级上游名称，同时省略 `ETag`。拒绝调用方的上游（`401`/`403`）不计入 `missing`；若没有任何上游返回目录，所有上游都拒绝了调用方且其中有 `403` 时，BFF 返回 `403`；否则有上游返回 `401` 时返回 `401`；其余情况返回 `503 wow.peer.unavailable`。未配置 `upstreams` 时，`GET /wow/dataset` 返回空数据集列表。
