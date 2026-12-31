---
title: 数据集与分析目录
description: 在 ClickHouse 上定义受治理的跨服务宽表：自动继承敏感血缘与访问策略、版本化视图、灰度通道固定与目录停机不中断查询。
---

# 数据集与分析目录

跨服务分析最容易失控：团队手写 ClickHouse SQL 视图关联多张表，稍有疏忽就漏掉 `@Sensitive` 脱敏、绕过聚合的 `AccessPolicy`，甚至把不同租户的数据拼到一起。

**分析目录（Analytics Catalog，`platform/analytics/catalog`）**（10.0 中基于 ClickHouse 处于孵化阶段）用受治理的版本化数据集取代手写 SQL 视图：

- **脱敏与权限血缘自动传递：** 列自动继承 `wow_catalog` 中的 `@Sensitive` 保护级别与聚合 `AccessPolicy`；`LEFT` 关联无权查看的来源时，只遮盖右表列而不丢弃主表行，主表汇总依然准确。
- **架构级防跨租户误关联：** 关联必须配对租户列（经审批的共享维表除外），定义使用受限表达式而非原始 SQL。
- **版本化视图与零 DDL 发布回滚：** 每次发布编译为独立 ClickHouse 视图（`ds_<context>_<name>_<digest>_v<N>`），`stable`/`canary` 灰度固定与回滚只需切换版本号。
- **两种消费方式（本地订阅与远程查询）：** 订阅发布流的服务（引入 `implementation("me.ahoo.wow:wow-analytics-catalog-client")`、开启 `wow.query.dataset.catalog.enabled: true`（默认关闭）并具备本地 ClickHouse 数据集后端）提前在本地缓存已发布定义（可配 `lkg-path` 落盘），查询直接命中本地节点与数仓，目录停机不影响查询。未开启本地数据集后端的服务（例如 `wow.clickhouse.dataset.enabled: false`）可在 `wow.peers.<context>.datasets` 中声明由分析目录托管数据集，经内部端口远程查询（[查询对端托管的数据集](../guide/datasets#read-datasets-a-peer-hosts)）；远程查询在查询时依赖分析目录在线。

仅基于单个服务自有表的数据集，可直接在服务内用 JSON 文件声明（[从服务发布数据集](../guide/datasets)）。面向业务租户开放自助探索与看板，请部署 [Wow Insights](./insights)。

```mermaid
flowchart LR
    CH[("ClickHouse<br>Sink 表与 wow_catalog")] --> Src["受治理来源<br>Wow 表或分析表"]
    Src --> Def["数据集定义<br>关联 · 汇总 · 列与过滤"]
    Def -->|审批并发布| View[("版本化视图<br>ds_…_vN")]
    Def --> Pub["分发通道<br>stable · canary · 指定应用"]
    Pub -->|HTTP 发布流| Nodes["目录节点与<br>订阅服务节点"]
    Nodes -.->|直接查询| View
    Nodes --> Portal["Wow Insights · 工作台<br>DatasetClient"]
```

## 来源 {#sources}

数仓已配置数据库中的每张表和视图都是一个来源，ID 格式为 `<connection>:<database>:<table>`，分为两类：

- **Wow Sink 表：** 由 ClickHouse Sink 自动写入 `wow_catalog` 描述自身——包含所属聚合、租户/所有者/空间列、期望的 ClickHouse 列清单（`columns`）、敏感标记以及是否受 `AccessPolicy` 约束。分析目录仅采纳受信任写入者（`wow.analytics.catalog.trusted-writers.<account>`）且表 UUID 与列类型完全匹配的记录。保护级别只能自动收紧，降低保护级别必须经审批人批准（`ApproveSensitivityChange`，须列名待审 `keys` 并带 `If-Match` 版本）。
- **分析师自有表：** 从数仓表结构起草（`DraftSource`），声明作用域列与聚合引用（`ReviseSource`）——或声明为任意租户均可关联的共享维表（`tenantless`）——复核字符串列敏感度（`ReviewSourceSensitivity`），再由审批人或管理员标记为已审核（`MarkSourceReviewed`，须带 `If-Match`）。

服务自有数据集文件从自身 Manifest 继承同等保护，但不具备审批流：声明只能收紧保护，非本服务状态的表必须显式声明 `"lineage": "none"`（[保护跟随来源](../guide/datasets#protection)）。需要降级保护或跨服务关联的数据集统一在分析目录中定义。

<details>
<summary><code>wow_catalog</code> 来源治理不变量与排障细节</summary>

- **受信任写入者与表形态校验：** 仅当表 UUID 相符且行中所列每一列均以相同类型存在（顺序不限，空清单拒收）时，分析目录才采纳受信任写入者的 `wow_catalog` 行，数据集也只能读取所列列。受信任写入者写出更新但被拒的行仍会收紧敏感标记、记录拒绝原因，并在访问规则分歧时返回 `409` 暂停服务；已被取代的旧版本迟写行不会恢复旧规则，直至运行节点达成一致（旧版本停止后至多约一小时）。目录仅读取 `writer` 列为 `MATERIALIZED currentUser()` 的 `ReplacingMergeTree` 形态 `wow_catalog`（Sink 默认形态），否则同步失败。每个账户对同一内容保留最后一行（若 `wow_catalog` 在排序键加入 `writer` 之前创建，合并可能丢弃其中一行，直至迁往新库；见 [`wow_catalog`](../operate/clickhouse#wow-catalog)）。
- **分析师来源的访问策略兜底：** 只要 `wow_catalog` 中存在声明“表由访问策略决定行”的记录，无论写入者是谁，分析目录都会禁止将该表作为分析师来源起草、审核或批准；已引用该表的数据集转为 `NEEDS_REVISION` 并答复 `409 wow.query.dataset-unavailable`。每个写入者以最后一行为准；未声明访问规则的行（例如关闭了查询引擎 `wow.query.enabled: false` 的 Sink 节点）默认按受策略管控处理，除非该写入者另有明确声明；`wow_catalog` 格式不受本目录支持的行同样按受策略管控处理，且从不被采纳。重建表或清空 `wow_catalog` 不会自动解除拒绝。
- **排查受影响的表：** 可运行 `SELECT database, table, writer, argMax(access, written_at) AS says, argMax(format, written_at) AS format FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default' OR format != 1` 定位相关表。随后要么改由拥有该聚合的服务通过本地数据集文件提供（[受访问策略约束聚合的行](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)），要么让受信任写入者写入匹配的新行以 Wow 来源采纳该表并修订数据集。切勿手工删除 `wow_catalog` 旧行：若为废弃账号留下的过期行，等待受信任写入者的服务定期刷新写出更新行即可覆盖（重启仅会重写定义或表 UUID 变更、或已超过 15 分钟刷新间隔的行）；对于 `Distributed` 表，直接使用其底层本地表作为 Wow 来源（并将本地表所在库列入 `wow.analytics.catalog.databases`：指向未配置库的 `Distributed` 表会按 `UNSUPPORTED` 拒绝；配置库内的 `Distributed` 链路会自动识别；普通视图按 `wow_catalog` 对它所读每张表（包括经由其他视图读取的表）的声明处理：分析师建在 Wow 表上的视图，无论该表的 `wow_catalog` 行写着什么都会被拒绝；除 `MergeTree` 系列、`Memory`、`Log` 系列、`Distributed` 与视图之外的引擎——包括 `Merge`、`Buffer`、`Alias`、`StorageProxy`、`LiveView`、`WindowView` 等转发/代理引擎以及 `Dictionary`、`Join`、`URL`、`PostgreSQL` 等外部或查找引擎——以及读取这类表、表函数、字典或 `Join` 查找函数、配置库之外的表或目录账号看不见的表（须对其 `GRANT SHOW TABLES`）的视图，会按 `UNSUPPORTED` 拒绝，须改读底层表或将外部数据复制到 `MergeTree` 表；而物化视图 `TO` 表、可执行 UDF 或改名副本需人工审核）。关闭监听（`wow.analytics.catalog.watch.enabled: false`）时，已有分析师来源仅在审核或批准时触发拦截。

</details>

## 定义数据集 {#define-a-dataset}

数据集定义包含带别名的 `sources`、可选的 `rollups`（一对多来源先聚合再关联，避免主表合计翻倍）、`joins`、`columns`、`filters` 和 `subject`（决定每一行租户、所有者与空间的主体来源；汇总 `rollup` 不能作为主体）：

<!-- sample: fragment -->

```json
{
  "context": "shop",
  "name": "order_customers",
  "definition": {
    "sources": [
      { "alias": "o", "sourceId": "default:wow:shop__order__state" },
      { "alias": "c", "sourceId": "default:crm:customers" }
    ],
    "subject": "o",
    "joins": [
      {
        "alias": "c",
        "kind": "LEFT",
        "on": [
          { "left": "o.tenant_id", "right": "c.tenant" },
          { "left": "o.owner_id", "right": "c.id" }
        ]
      }
    ],
    "columns": [
      { "name": "order_id", "from": "o.aggregate_id" },
      { "name": "customer", "from": "c.name" },
      { "name": "month", "expression": "toStartOfMonth(o.created_at)" }
    ],
    "filters": ["o.state.status != 'CANCELLED'"],
    "identity": "order_id",
    "eventTime": "month"
  }
}
```

以 `DraftDataset` 提交至 `POST /analytics-catalog/dataset/<context>.<name>/draft-dataset`，后续通过 `ReviseDataset` 修订。分析目录在接收定义时即时校验所有来源、列、关联键与表达式：

- **租户安全关联：** 除非关联表是经审批的共享维表，否则必须配对整列租户键（`<alias>.<column>`）；其他关联键可在任意一侧引用整列（`<alias>.<column>`）、已声明的 JSON 子路径（`<alias>.<column>.<path>`）或已展开的数组字段（遵循 `wow_catalog.declared_paths` 与敏感血缘校验）。当关联键右侧引用该源的展开数组别名时，编译器会先把右表包成子查询，在 `ON` 匹配前用内联 `ARRAY JOIN` 展开祖先链（空数组直接丢弃，不产生空白关联行）。关联键仅在两侧同为整型时使用强类型提取；其余 JSON 文本键（含来自 JSON 文本的汇总分组键）均包以 `nullIf(..., '')`，避免缺失键因 `'' = ''` 误匹配。`kind` 默认为 `INNER`，`LEFT` 缺失侧为 `null`。
- **受限左关联的未匹配行（`allowUnmatched`）：** 关联上的 `allowUnmatched`（默认 `true`）仅对关联到 Wow 来源或其汇总且 `accessMode: RESTRICT` 的 `LEFT` 关联生效：`true` 保留右表无匹配的主表行、仅丢弃右表匹配到但调用方无权读取的行；`false` 同时丢弃未匹配行与无权查看的匹配行。对分析师来源无效（需要丢弃未匹配行时改用 `INNER`）。
- **数组展开（`unnests`）：** 以 `{ "alias", "from": "<alias>.<column>[.<path>]" }` 将 JSON 数组按元素展开为多行；`from` 可引用来源或先前的数组展开，不能引用汇总（`rollup`）。顶层 `unnests` 编译为 `LEFT ARRAY JOIN`（空数组仍保留一行空字段，并对 `LEFT` 关联产生的可空父列包裹 `ifNull(..., '')`）；位于 `rollups` 内或右表预展开子查询中的数组展开编译为内联 `ARRAY JOIN`，直接丢弃空数组。ClickHouse 旧分析器（`enable_analyzer = 0`）拒绝同一 `SELECT` 含两个 `ARRAY JOIN`，因此某层 `SELECT` 本会出现两个时，改由来源的嵌套子查询逐层展开，结果行不变。存在 `wow_catalog.path_types` 时，禁止未展开数组直接穿越其内部字段（引用数组容器本身如 `length(o.state.items)` 仍允许），也禁止会产生笛卡尔积的平行数组展开（除非通过关联键或顶层 `AND` 等值过滤相连）。每个元素自成一行，因此 `identity` 遗漏任何一个顶层展开时绑定即拒绝：请把主体的键与每个展开中永不为空的值组合起来（见下方示例），或不声明 `identity`（汇总内的展开不受此限）。绑定看不到数据：若数组内有重复值，或直接的一对多关联重复了主体行，多行仍会共用一个 `identity`；`cursor` 或 `stream` 读到其中排序值也相同的两行时会失败，而不是漏掉其中一行。
- **预汇总（`rollups`）：** 在关联到主体之前先对一对多来源做预聚合，避免一对多关系让主表合计翻倍：包含 `groupBy`（除非来源是无租户列的共享维表，否则必须包含来源的租户列）、`metrics`（`SUM`、`COUNT`、`MIN` 或 `MAX`，可指定 `from` 或标量 `expression` 如 `if(item.kind = 'CREDIT', -item.amount, item.amount)`；只有 `COUNT` 可两者皆省；`SUM` 拒绝非数值列、无类型 JSON 文本路径与非数值表达式；整数 `SUM` 以 128 位累加，输入更宽时用 256 位，输入无符号则合计也无符号，因此 64 位整数的合计不会回绕）、作用于自身来源（或其内部 `unnests`）的可选 `filters`，以及可选内部 `unnests`。关联汇总时，关联键必须取自其 `groupBy` 分组键。汇总内 `unnests`、`groupBy`、`filters` 与 `metrics`（含条件分支及 `COUNT` 参数）读取的全部敏感引用均沿血缘传播并触发审批。汇总为 `groupBy` 键的每一种组合产出一行：若关联汇总时遗漏了某个 `groupBy` 分组键，主体每一行都会按该遗漏键的每个取值重复成多行——针对主体的求和或计数会被重复计入，`identity` 也不再对应唯一一行（直接关联一对多来源同样会重复主体行）。请按全部 `groupBy` 键关联，或把不需要的键移出 `groupBy`；确实遗漏键时，除非未声明 `identity` 或 `identity` 引用了全部遗漏分组键（`LEFT` 关联时需产出非空值如 `ifNull(toString(pay.region), '')`；受策略管控的汇总需改用 `INNER`，或 `LEFT` 配 `accessMode: RESTRICT` 加非空表达式如 `ifNull(...)`），否则绑定拒绝，允许时发布须经审批并点名遗漏的分组键。
- **预定义 KPI 指标（`metrics`）：** 在数据集上按名称提供的业务指标（`name`、`kind`，以及可选的 `field`、`quantile`、`filter`、`title`、`description`、`semantic`、`group`）。`kind` 支持 `DatasetMetricKind` 的九种聚合：`COUNT`、`SUM`、`AVG`、`MIN`、`MAX`、`DISTINCT_COUNT`、`STDDEV`、`VARIANCE` 与 `PERCENTILE`。`COUNT` 不接受 `field`；其余八种必须指定数据集已声明列 `field`。`PERCENTILE` 必须提供严格介于 `0` 与 `1` 之间的 `quantile`（其他类型禁止提供 `quantile`）。可选的 `filter` 指定列 `field` 及 `value` 或 `values` 二选一。`field` 与 `filter.field` 均不得引用敏感列。

在订单粒度的 `definition` 中组合使用 `allowUnmatched`、`rollups` 与 `metrics` 的示例（其中 `crm__customer__state` 是受 `AccessPolicy` 管控的 Wow 来源）：

<!-- sample: fragment -->

```json
{
  "sources": [
    { "alias": "o", "sourceId": "default:wow:shop__order__state" },
    { "alias": "c", "sourceId": "default:wow:crm__customer__state" }
  ],
  "subject": "o",
  "rollups": [
    {
      "alias": "pay",
      "sourceId": "default:wow:shop__payment__state",
      "groupBy": [
        { "name": "tenant_id", "from": "pay.tenant_id" },
        { "name": "order_id", "from": "pay.state.orderId" }
      ],
      "metrics": [
        { "name": "paid_total", "function": "SUM", "from": "pay.state.amount" },
        { "name": "payment_count", "function": "COUNT" }
      ],
      "filters": ["pay.state.status = 'CAPTURED'"]
    }
  ],
  "joins": [
    {
      "alias": "c",
      "kind": "LEFT",
      "accessMode": "RESTRICT",
      "allowUnmatched": true,
      "on": [
        { "left": "o.tenant_id", "right": "c.tenant_id" },
        { "left": "o.owner_id", "right": "c.aggregate_id" }
      ]
    },
    {
      "alias": "pay",
      "kind": "LEFT",
      "on": [
        { "left": "o.tenant_id", "right": "pay.tenant_id" },
        { "left": "o.aggregate_id", "right": "pay.order_id" }
      ]
    }
  ],
  "columns": [
    { "name": "order_id", "from": "o.aggregate_id" },
    { "name": "paid_total", "from": "pay.paid_total" },
    { "name": "status", "from": "o.state.status" }
  ],
  "identity": "order_id",
  "metrics": [
    { "name": "orders", "kind": "COUNT" },
    {
      "name": "paid_p95",
      "kind": "PERCENTILE",
      "field": "paid_total",
      "quantile": 0.95,
      "filter": { "field": "status", "value": "PAID" }
    }
  ]
}
```

顶层 `unnests` 示例（将订单明细数组展开为每个条目一行，其中 `item.id` 在订单内唯一；`ifNull` 保证空数组保留的那一行 `identity` 也非空）：

<!-- sample: fragment -->

```json
{
  "unnests": [
    { "alias": "item", "from": "o.state.items" }
  ],
  "columns": [
    { "name": "order_item_id", "expression": "concat(o.aggregate_id, ':', ifNull(toString(item.id), ''))" },
    { "name": "order_id", "from": "o.aggregate_id" },
    { "name": "sku", "from": "item.sku" },
    { "name": "item_amount", "from": "item.amount" }
  ],
  "identity": "order_item_id"
}
```

- **血缘追踪的列与表达式：** 列可取自 `<alias>.<column>`、JSON 子路径 `<alias>.<column>.<path>`（Wow 表仅允许读取 `wow_catalog.declared_paths` 声明的路径，`{key}` 匹配类型化 Map 键），或受限的单行 `expression`（算术、比较、逻辑运算、`in`、`between`、`is null` 及白名单内的 ClickHouse 标量函数，禁止跨行、跨表或读取服务端状态）。当 `__state` 源带有 `wow_catalog.path_types` 时，标量 JSON 子路径会按声明类型强类型提取（`int32`/`int64` 为 `Nullable(Int64)`、无界整数为 `Nullable(Int256)`、`decimal` 为 `Nullable(Decimal(76, 38))`、其余数字为 `Nullable(Float64)`、布尔为 `Nullable(Bool)`、字符串为 `Nullable(String)`：路径缺失与 JSON `null` 都读作 `NULL`，不会读作 `''`）。
- **保护级别与键列约束：** 任何由敏感值算出的列自动继承敏感保护，降低保护须审批。主体的 `tenant_id`、`owner_id` 与 `space_id` 同样继承源保护（`tenant_id` 受保护的数据集不支持游标分页与流式续传）。`identity` 与 `eventTime` 不得为受保护列（除非经审批显式降级为无保护）。查询节点以作用域列（`tenant_id`、`owner_id`、`space_id`）和 `identity` 作为键列，它们必须是非空的单值列：发布时若任一键列在视图中为 `Nullable`、`LowCardinality(Nullable)`、`Dynamic`、`Variant` 或 `Array(...)`，目录会在建视图前拒绝发布（若已建出则删除；注意 ClickHouse 中 `if(isNull(x), '', x)` 仍保持 `Nullable`，请改用 `ifNull(...)` 或 `coalesce(...)` 得到非空类型）；绑定时也拒绝 `identity` 或 `eventTime`（直接或经其他关联）读取 `LEFT` 关联且默认 `MASK_COLUMNS` 的受策略管控来源或汇总（请改用 `INNER`、或 `accessMode: RESTRICT`，作为 `identity` 时另配非空表达式如 `ifNull(...)`，或去掉该声明）。
- **关联与汇总中的访问策略：** 聚合配置了 `AccessPolicy` 的 Wow 表始终按策略读取：
  - 作为主体或 `INNER` 关联时，策略直接过滤行；
  - 作为 `LEFT` 关联时，无权查看的行保留主表记录并将右表列置空（确保主表统计不失真），如需隐藏整行可显式指定 `accessMode: RESTRICT`；凡 `LEFT` 关联键读取该来源的后续来源或汇总，其列也会随之置空。读取遮列来源的定义过滤、`INNER` 关联或受策略管控的 `LEFT` `RESTRICT` 关联均被拒绝：请将该遮列关联改为 `accessMode: RESTRICT` 或 `INNER`；
  - 受策略管控来源的 **rollup（汇总）** 仍保持每组一行，仅当调用方有权读取该组内**全部**记录时才显示汇总值（否则 `LEFT` 置空，`INNER`/`RESTRICT` 过滤该行）；
  - 被关联的 Wow 表即使**没有**访问策略（`access: default`），或是对它的汇总，也以同样方式按其 `access_owner` 与 `access_space` 列受自身所有者与空间边界约束：数据集的 `owner_id` 与 `space_id` 只属于主体。这样的表作为主体时按数据集的作用域读取；
  - 请关联聚合的当前状态（`_state` 或 `_state_flat`）：历史表（`_state_events`、`_events`）没有访问属性列，带所有者或空间列的分析师表也没有可约束其行的规则，因此二者只能以 `accessMode: REFERENCE_ONLY` 关联；
  - `REFERENCE_ONLY` 免去右表的访问约束（必须经审批人批准，且禁止输出或引用该来源的任何敏感列）；
  - 声明式策略随 `wow_catalog` 携带，代码策略在查询时向拥有聚合的服务的任一节点实时询问。没有节点答复时，整个查询被拒绝，通常是 `wow.peer.unavailable`，`LEFT` 关联也一样：只有服务拒绝了调用方，或本节点没有调用方身份可送，才把它的列置空。缺少访问属性列或由关闭查询引擎节点（`wow.query.enabled: false`）写入的受控表会被目录拒绝，此时请改由拥有服务通过绑定聚合的本地数据集文件提供（[受访问策略约束聚合的行](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)）。访问规则或代码策略变更后多久在目录与订阅服务的数据集上生效，见[变更后的规则何时生效](../guide/ownership#when-a-changed-rule-applies)。

<details>
<summary>ClickHouse 表达式精度、强类型 JSON 子路径、空值语义、大小写折叠与写入者活跃窗口细节</summary>

- **强类型 JSON 子路径与小数精度：** 绑定时会拒绝将强类型数字 JSON 路径与非数字文本（如 `''`）比较或调用 `nullIf(num, '')`，因为缺失的 JSON 数字本身已读作 `NULL`。`state_numbers` 只为顶层扁平列保存原文（`_state_flat` / `o.total`）：通过 JSON 子路径读取任何 `decimal`（含 `o.state.total` 或嵌套 `item.amount`）都会经过 ClickHouse JSON 解析并损失超过约 15 位有效数字的精度（需精确 >15 位顶层小数时请引用扁平列）。缺少 `path_types` 的无类型 JSON 路径上，`MIN`/`MAX` 按文本字典序比较。
- **高精度小数与大整数表达式：** 超过 38 位的 `BigDecimal` 在表达式计算时会转为最近的双精度浮点数，但直接取列或显式转换（`toDecimal64(o.total, 2)`、`toString(o.total)`、`concat(o.total, ' CNY')`）保留全部精度；不参与算术的分支选择（`ifNull`、`coalesce`、`nullIf`、`if`、`multiIf`、`greatest`、`least`）在全部参数为同精度小数、整数字面量或 `null` 时同样精确（`ifNull(o.discount, 0)` 精确，`ifNull(o.discount, 0.5)` 为双精度；与整型列混用需显式写 `toFloat64(o.points)`）。可能超过 64 位的整数 `+`、`-`、`*` 以 256 位计算，超过 256 位才回绕；与浮点同算时转为 `Float64`，与小数同算时以 `Decimal256` 精确计算，因此 `o.supply * o.price` 无需转换。与 `Dynamic` 同算时按原文计算，可能回绕。ClickHouse 没有 `UInt256` 列与有符号整数的公共类型：在分支选择中请对其中一方写 `toFloat64(...)`。防除零请用 `o.a / nullIf(o.b, 0)`，避免查询因 `NaN`/`Infinity` 失败（[查询数据集](../guide/datasets#query-it)）。
- **空值过滤与 Unicode 忽略大小写：** 定义中的 `filters` 使用 `not`、`!=`、`not in` 时保留值为 `null` 的行（不同于查询的 `expression` 过滤）。`containsIgnoreCase`、`startsWithIgnoreCase`、`endsWithIgnoreCase` 的第二个参数必须为字符串字面量，统一使用 Unicode 简单大小写折叠（如 `λόγος` 包含 `σ`、`Maſſe` 以 `mas` 开头），不受 ClickHouse 本地大小写函数差异影响。
- **多写入者活跃窗口（45 分钟）：** 即使已采纳的 `wow_catalog` 行写着 `default`，只要同一表（或关联表）在已采纳行最新写入的 45 分钟内仍有其他写入者声称受策略约束，数据集就会暂停服务（`409 wow.query.dataset-unavailable`，`governedBy` 指明相关行）。切换 Sink 数据库账号时，先将新账号加入 `wow.analytics.catalog.trusted-writers`，再停止旧账号节点等待其行自然过期（至多约 1 小时）。

</details>

## 发布与版本 {#publish-and-version}

`PublishDataset` 将定义编译为 `wow_datasets` 库下的下一个 ClickHouse 视图 `ds_<context>_<name>_<digest>_v<N>`（`<context>` 与 `<name>` 各截至 64 个字符，`<digest>` 为完整的 `<context>.<name>` 与编译所得 `SELECT` 一并计算的 SHA-256 前 32 位十六进制，因此不同定义的视图不会同名；请始终从发布记录读取视图名而非自行拼接）。若 ClickHouse 拒绝编译所得查询，命令会在申请审批之前带着拒绝原因被拒（`analytics.catalog.view-failed`），不会发布新版本。分析目录节点持续同步发布记录（每 5 秒增量、每 5 分钟全量，加载完成后就绪），订阅服务默认每 30 秒轮询增量（`wow.query.dataset.catalog.poll-interval`）。

| 命令 | 作用 |
| --- | --- |
| `PublishDataset` | 将当前定义编译并发布为下一版本 |
| `ApproveDatasetPublication`、`RefuseDatasetPublication` | 审批或拒绝待审发布（须带 `If-Match`；审批时按当时来源重新编译所申请的定义与标题发布；若定义不再可编、视图创建失败或新增了原请求未列明的审批理由，审批会被拒绝，重新发布或重新回滚即可再次申请） |
| `RollbackDataset` | 若历史版本的定义今天仍能编译出相同结果，直接切回该版本（视图已删则自动重建）；否则作为新版本发布或发起审批 |
| `ConfigureDatasetDistribution`、`PromoteDatasetChannel` | 将指定已发布版本固定到通道（`stable`、`canary`）或单个应用，不重新编译（视图已在下线后被删则自动重建）；要求该版本仍能编译、源列类型未变且保护不弱于今天。首次提升 `stable` 以外的通道时，会同时把 `stable` 固定到当前版本；若没有查询节点能读取该版本，则在创建任何视图之前拒绝 |
| `RetireDataset` | 下线数据集、停止查询并清空待审批的发布请求（下线后可重新发起并审批）；视图在保留期（默认 7 天）后自动删除，此前重新发布可恢复 |

以下情形必须经审批人批准：基于敏感值做计算/过滤/关联/汇总分组、关联汇总时遗漏部分 `groupBy` 分组键（未声明 `identity` 或 `identity` 覆盖全部遗漏键时）、展开元素数受保护的数组、降低保护级别、使用 `REFERENCE_ONLY`，或开启了 `wow.analytics.catalog.require-publication-approval: true`（`require-source-approval: true` 则要求每个来源先经 `ApproveSource` 批准）。两个全局开关默认关闭。审批会按通过时刻的来源重新编译所申请的定义与标题并发布——申请不记录编译摘要，编译结果变动本身不构成拒绝理由；当定义不再可编、视图创建失败或新增了原请求未列明的审批理由时，审批会被拒绝。五项审批决策命令（`MarkSourceReviewed`、`ApproveSource`、`ApproveSensitivityChange`、`ApproveDatasetPublication`、`RefuseDatasetPublication`）均须携带 `If-Match` 指明所审记录的版本（缺失或 `*` 答复 `428 analytics.catalog.version-required`，版本过期答复 `412`），且 `ApproveSensitivityChange` 须提供非空 `keys` 列表。当采纳的 `wow_catalog` 行改变了来源的治理属性（访问策略规则、作用域列、角色、聚合、服务、所有权，或从分析师来源转为 Wow 来源）时，已有的 `ApproveSource` 审批会重置；仅指纹、列清单或事件修订更新则保留审批。

## 源改变时 {#when-a-source-changes}

当来源表结构或保护规则变化时，分析目录会自动重编译所有引用它的已发布数据集。目录服务启动后也会重编译全部已发布数据集，并在 15 分钟后再做一次，因为升级后的版本对来源的约束可能比当初发布数据集的版本更严：

- **兼容变更（输出列名与类型不变，且未新增审批要求）：** 自动发布下一版本（例如脱敏规则收紧）。
- **破坏性或需审批变更：** 将数据集标记为 `NEEDS_REVISION`。只要当前在服版本的视图列完整、读取的每一源列类型未变（含 `Nullable`）、定义未因来源缺失或待审以外的原因被拒（有来源缺失或待审时，其余来源仍照常比对）、未新增原版本未获批的审批理由（例如历史发布的遗漏 `groupBy` 键汇总关联），且保护不弱于当前定义，旧版本继续照常服务；一旦上述条件不再满足，对该版本的查询立即返回 `409 wow.query.dataset-unavailable`，直至重新发布、审批或来源恢复；各版本单独判定，因此当前版本停服时，固定到其他仍满足上述条件的版本的通道或应用继续照常服务。查询节点无法读取的版本，在发布或固定时即被拒绝（`analytics.catalog.definition-invalid`）。
- **数仓短暂不可用（无裁决）：** 若重编译时 ClickHouse 不可达、过载、超时或内存不足，已暴露的数据集立即停服（`NEEDS_REVISION`，`409`），未暴露的保持现状继续服务，并调度 5 分钟后的 `RecompileDataset` 重试（不影响同一来源下的其他数据集）。发布、审批、回滚与固定版本遇到此类短暂故障时答复 `503 wow.storage.unavailable`。只有 ClickHouse 自身对语句给出的错误才算拒绝该视图：其他故障（例如代理返回的错误页）只使命令失败，数据集保持原状，但已暴露的数据集仍会停服。

严格校验源列与 JSON 子路径类型的原因：ClickHouse 会把视图输出静默强转为建视图时的旧类型（例如聚合字段从 `Int` 改为 `Double` 时把 `2.75` 截断成 `2` 而不报错）。分析目录为每个版本记录 `sourceColumns` 与带类型 JSON 子路径（`wow_catalog.path_types`），一旦源列或 JSON 子路径换了类型（包括在无类型文本与强类型数字/布尔之间切换），即以 `409` 停服并指明列名或路径及新旧类型，避免静默产出错误数字；按原定义重新发布即可生成匹配新类型的视图。

<details>
<summary>通道固定自动推进、分析师自建视图与监听开关说明</summary>

- **分析师自建 ClickHouse 视图：** 分析目录只检测定义直接引用的来源列与带类型 JSON 子路径，无法感知分析师自建 SQL 视图底层各表的列变化。因超出声明式定义边界（如 `UNION ALL`）而将自建 SQL 视图登记为 `ANALYST` 源时，视图只能读取没有受信任 `wow_catalog` 行描述的表：读取 Wow 表的视图会被拒绝，因为它会丢掉该表的所有者、空间与脱敏。请把视图建在独立的视图数据库中而非 Sink 库内，以免重建 Sink 库时将其一并删掉；上游表列换类型时需先重建该视图再重新发布数据集（[重建数仓](../operate/clickhouse#rebuild-the-warehouse)）。
- **关闭监听器：** 设置 `wow.analytics.catalog.watch.enabled: false` 后，目录不再定期巡检数仓元数据，也无法察觉列类型变化。
- **通道固定自动推进：** 每次来源变化、发布或回滚时都会复核所有通道与应用固定。若某个固定的旧版本会削弱当前保护、改变行作用域、引用了类型已变的源列，或因“来源缺失/审核中”以外的原因无法编译（有来源缺失或审核中时，其余来源仍照常比对），固定会自动推进至数据集当前在服版本（历史记录为 `DatasetDistributionConfigured`）。结束下线的发布或回滚会重建每个仍被固定的版本的视图（此时可能已被删除）：固定保持不变，仅当 ClickHouse 拒绝该视图时才推进。对视图已被删的版本执行固定或通道提升同样会重建其视图，ClickHouse 拒绝时命令被拒（`analytics.catalog.view-failed`）。如需重新固定旧定义，请先执行 `RollbackDataset` 按当前保护重新发布，再固定新生成的版本号。10.0.0 之前设置的固定在同样时机及下一次 `PublishDataset` 时校验。
- **发布流增量撤回：** 在 `GET /analytics-catalog/publications`（目录的一条服务路由，列在 Manifest 与 OpenAPI 文档里）的 `since` 增量轮询中，已下线、不再匹配目标筛选或所请求通道已无版本的数据集均会返回 `RETIRED` 撤回墓碑（仅携带数据集名称，不含表名、模式或访问策略），订阅节点据此立即撤回而无需等待下一次全量对账。

</details>

## 查询数据集 {#query-a-dataset}

已发布的数据集使用与快照完全相同的[查询语言](../reference/query-language)和能力描述符（`GET` / `POST /wow/dataset/<context>/<name>/query`），支持 HTTP、Kotlin `QueryApi.of(caller).datasets(…)`、TypeScript `DatasetClient`、[视图引擎](../typescript/view-engine/)（`<QuickTable />`、`<QuickAnalysis />`、`createWowViewApp`）以及 [Wow Insights](./insights)。

- **作用域隔离：** 调用方仅能读取自身租户、所有者与空间内的行（并受聚合 `AccessPolicy` 约束）。按所有者划分、无访问策略且未声明所有者列的数据集对所有者级调用方和未声明租户级的无所有者调用方均不可见，只有已声明租户级的调用方才能读取（绑定到 `Ownership.TENANT` 聚合或受主来源 `AccessPolicy` 管辖的数据集按该租户或策略判定）。以共享维表为主体的数据集按 `tenantless` 提供，供默认租户及读取默认租户的跨租户调用方查询。
- **只读与聚合引用：** 数据集本身只读，不提供命令；声明的聚合引用列可将行关联回拥有聚合的服务，供应用视图发起领域命令。
- **独立舱壁：** 数据集查询运行在每节点独立的并发舱壁内（`wow.query.dataset.max-concurrent`，默认 8），满载时返回 `429 wow.query.busy`，避免分析查询拖垮 ClickHouse Sink 写入。未知数据集返回 `404 wow.query.dataset-not-found`。
- **流式读取与预物化：** 可续传的 `stream()` 按每段 500 行（`wow.query.stream.chunk-size`）做游标分页，每段都是一次独立的 ClickHouse 查询，段间不保证同一快照。若对跨库实时宽表视图流式读取数万行，每段都会重复执行整张视图的 `GLOBAL JOIN` 与 `FINAL` 合并，并持续占用与交互查询共享的并发舱壁。对于不受 `AccessPolicy` 管辖的大规模批处理扫描，建议在独立的分析库中通过定时刷新的 Refreshable Materialized View 将结果预物化到按 `(tenant_id, <identity>)` 排序的 `MergeTree` 目标表，并将该目标表登记为 `ANALYST` 来源。低频（按天或按小时）原子换表与 `CatalogWatcher` 兼容（列结构不变时仅更新 `table_uuid` 且重编译无变更），而分钟级高频换表会在每次刷新时追加 `SourceTableChanged` 并触发 `RecompileDataset` 扇出；切勿预物化受 `AccessPolicy` 管辖的来源，以免丢失行级访问控制。

## 角色 {#roles}

| 角色 | 权限 |
| --- | --- |
| `analytics.catalog.admin` | 具备编辑者的全部权限，并可标记来源已审核、管理连接与受信任写入者；不可审批 |
| `analytics.catalog.approver` | 审核来源、批准降级保护、批准来源接入与决定数据集发布 |
| `analytics.catalog.editor` | 起草与修订来源和数据集，执行发布、回滚与下线 |
| `analytics.catalog.viewer` | 只读浏览分析目录 |

以上均为平台角色，仅对平台租户 `(platform)` 的调用方生效（[平台角色](../operate/security#platform-roles)）。查询已发布的数据集无需任何目录角色，仅服从服务节点的查询策略。订阅发布流的服务则须持有其中之一（[谁能做什么](../operate/analytics-catalog-console#who-may-do-what)）。配置项位于 `wow.analytics.catalog.*`（详见 [`platform/analytics/catalog` README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog)），控制台操作见[分析目录控制台](../operate/analytics-catalog-console)，业务租户消费门户见 [Wow Insights](./insights)，9.x 迁移见[平台服务](../migrate/platform)。
