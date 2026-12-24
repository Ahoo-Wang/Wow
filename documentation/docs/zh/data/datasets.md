---
title: 数据集与分析目录
description: 在分析目录中基于数仓的表定义数据集，审核它的源及其保护级别，把它发布为一个版本，并在源改变时让它继续提供服务。
---

# 数据集与分析目录

数据集是一张分析用的表，像快照模型一样查询。服务在一个文件中声明基于它自己的表的数据集（[从服务发布数据集](../guide/datasets)）。关联多张表的数据集，无论是多个服务的表还是分析人员自己的表，则在分析目录中定义：分析目录是一个独立的服务，分析人员在其中起草定义，审批人审核它们，每个发布的版本都会成为一个视图。分析目录在 10.0 中处于孵化阶段，基于 ClickHouse。

已发布的数据集由分析目录服务自己的节点提供，也由订阅它的发布的每个服务提供（`wow.query.dataset.catalog.enabled: true`，默认关闭）。这样的节点事先读取已发布的版本，自己回答查询，所以对订阅了的服务的查询从不调用分析目录。

## 源 {#sources}

数仓所配置的数据库中的每张表和每个视图都是一个源，它的 ID 为 `<connection>:<database>:<table>`。源有两种：

- **由 ClickHouse Sink 维护的表**在它的 `wow_catalog` 行中描述自己：它保存的聚合、它的租户、所有者和空间列、它期望的列及 ClickHouse 类型（`columns`），以及每个值的保护级别。分析目录只采纳来自该上下文受信任写入者（`wow.analytics.catalog.trusted-writers.<account>`）的这一行，并且要求表的 uuid 相符、该行所列的每一列都在表中以相同类型存在（顺序不限；未列出任何列的行会被拒绝）。数据集只能读取被采纳行所列的列；受信任写入者写出的更新但被拒绝的行仍会收紧敏感标记、在源上记录拒绝原因，并在访问规则不同时停止数据集服务（409）；已被取代的旧版本行迟写时不能恢复不同的访问规则，直到运行中的节点达成一致（旧版本停止后至多约一小时）。它只从 `writer` 列为 `MATERIALIZED currentUser()`、引擎为 `ReplacingMergeTree` 的 `wow_catalog` 读取这些行，与 Sink 建表时一样，这样一行才说明是哪个账户插入的；若某个库的 `wow_catalog` 是别的形态，同步该库的源会失败，并指出这张表。同一内容的行，每个账户的最后一行都会读取，所以一个账户的行不会遮住另一个账户的行；在排序键尚不含写入者时创建的 `wow_catalog` 中，合并仍会永久丢弃其中一行，直到这些服务改用新的数据库（[wow_catalog](../operate/clickhouse#wow-catalog)）。
- **分析人员的表**从它的列起草（`DraftSource`）并接受审核：声明它的租户、所有者和空间列，以及它对已知聚合的引用（`ReviseSource`），或者把它声明为共享维度（`tenantless`），即没有租户列、任何租户的数据集都可以关联的表，例如地区；记录每个字符串列的保护级别（`ReviewSourceSensitivity`）；最后由审批人把它标记为已审核（`MarkSourceReviewed`）。

对分析人员的源来说，一行若说明表中的行由访问策略决定，则无论由谁写入都会被遵守，因为它只要求更多的保护。分析人员不能起草这样的表；分析人员的源若其表后来有了这样的一行，就既不能标记为已审核，也不能批准，任何数据集都不读取它：原本读取它的数据集转为需要修订，其查询以 409 `wow.query.dataset-unavailable` 回答。每个写入者以最后一行为准；没有说明是否由策略决定的行按有策略处理，除非同一写入者另有说明了的行。因此，其 Sink 为分析目录供数的节点要运行查询引擎：没有查询引擎的 Sink 无法说明，只由这类节点写入的表，任何数据集都不读取（[wow_catalog](../operate/clickhouse#wow-catalog)）。重新创建的表，或没有任何行的 `wow_catalog`，都不会终止拒绝。

用 `SELECT database, table, writer, argMax(access, written_at) AS says FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default'` 按每个写入者的最后一行找出涉及的表。然后，或者由拥有该聚合的服务提供这个数据集（[从服务发布数据集](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)），或者让分析目录依据受信任写入者的、与表相符的行把这张表采纳为 Wow 源，再修订数据集。过时的行不要删除：没有人手工改 Wow 的表。如果它来自不再使用的账户，就让分析目录依据受信任写入者的更新的行采纳这张表，运行中或重启后的服务会写入这样一行：早于已采纳那一行写入的行不再算数。如果这一行属于持有相同数据的另一张表，例如 `Distributed` 表背后的那张，就把那张表用作 Wow 源。如果这张表已不再是 Wow 表，就把它的数据复制到另一个名字的表里，起草那张表，并由审核者查看原来的策略是为了什么。源在分析目录的监视器下一次查看时被拒绝；设置 `wow.analytics.catalog.watch.enabled: false` 时，已有的源只在审核或批准时被拒绝。一行既按名字、也按表的 uuid 属于它的表，因此后来改名的表也能找到，条件是仍在同一个数据库中，并且还没有使用旧名字的新表写入一行来取代它。在分析目录读取的数据库中，由 `Distributed` 定义相互关联的表持有相同的行：只要其中一张表由受信任的行描述，或有任何一行说明它的行由策略决定，分析人员就不能起草其他几张。其他能给出这些行的表没有任何说明，例如视图，`Merge`、`Buffer` 或 `Dictionary` 表，物化视图的 `TO` 表，或者改名后留存的表，需要审核者自己留意。

Wow 表的保护级别在分析目录中只能收紧。当 Sink 的那一行降低了它时，要由审批人接受这个改变（`ApproveSensitivityChange`），数据集才会看到它。

服务自己的数据集继承同样的保护，取自服务自己的 Manifest 而不是 `wow_catalog`，但它们没有审批人：声明只能收紧保护；不是本服务状态的表，需要作者声明 `"lineage": "none"`（[保护跟随来源](../guide/datasets#protection)）。需要降低保护、或读取别的服务的表的数据集，在这里定义。

## 定义数据集 {#define-a-dataset}

定义以别名指明各个源、引入它们的关联、列、过滤和主体，主体是每一行从中取得租户、所有者和空间的那个源。主体必须是定义的 `sources` 之一；汇总（rollup）关联到主体上，以汇总为主体会被拒绝。带客户姓名的订单：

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
      { "name": "order_id", "from": "o.id" },
      { "name": "customer", "from": "c.name" },
      { "name": "month", "expression": "toStartOfMonth(o.created_at)" }
    ],
    "filters": ["o.state.status != 'CANCELLED'"],
    "identity": "order_id",
    "eventTime": "month"
  }
}
```

以 `DraftDataset` 发往 `POST /analytics-catalog/dataset/draft-dataset`；数据集的 ID 为 `<context>.<name>`。

- **关联**以租户为键，所以没有哪一行会关联到另一个租户的行，除非被关联的源是审批人审核过的共享维度：各租户共享的正是这种关联。租户关联键始终配对整列（`<alias>.<column>`）；其余关联键可在任意一侧引用整列（`<alias>.<column>`）、JSON 列内的嵌套子路径（`<alias>.<column>.<path>`）或已展开的数组字段，并遵循与列相同的 `wow_catalog.declared_paths` 和敏感血缘校验规则。当关联键右侧引用该源的展开数组别名时，编译器会先把右侧源包成子查询并在 `ON` 匹配前用内联 `ARRAY JOIN` 展开整个祖先链（空数组不会产生空白右表行）。关联键仅在两侧同为整型时使用强类型提取；其余 JSON 文本关联键（含来自 JSON 文本的汇总分组键）均包以 `nullIf(..., '')`，避免缺失键因 `'' = ''` 误匹配。`kind` 默认为 `INNER`；`LEFT` 关联缺失的一侧为 `null`。
- **数组展开（`unnests`）** 将 JSON 数组按元素展开成多行。顶层 `unnests` 编译为 `LEFT ARRAY JOIN`，空数组仍保留一行空字段（对 `LEFT` 关联产生的可空父列自动包裹 `ifNull(..., '')`）；位于 `rollups` 内部或右表预展开子查询中的数组展开编译为内联 `ARRAY JOIN`，空数组直接丢弃，不产生空分组或空白关联行。存在 `wow_catalog.path_types` 时，未展开数组而直接穿越其内部字段会被拒绝（引用数组本身，如 `length(o.state.items)`，仍允许）；会产生笛卡尔积的平行数组展开也会被拒绝，除非通过关联键或顶层 `AND` 等值过滤相连。
- **预汇总（`rollups`）** 在关联到主体之前先对一对多源按分组预聚合（`groupBy`、`metrics`、可选 `filters` 与可选内部 `unnests`），避免一对多关系把主表指标翻倍。每个指标支持 `SUM`、`COUNT`、`MIN` 或 `MAX`，可指定 `from` 或标量 `expression`（如 `if(item.kind = 'CREDIT', -item.amount, item.amount)`）；`COUNT` 可两者皆省。`SUM` 拒绝非数值列、无类型 JSON 文本路径和非数值表达式。汇总中 `unnests`、`groupBy`、`filters` 与 `metrics`（含条件分支及 `COUNT` 参数）读取的全部敏感引用都会沿血缘传播并触发审批。
- **列**取一个源的值 `<alias>.<column>`，或 JSON 列中的值 `<alias>.<column>.<path>`，或一个 `expression`。对于 Wow 表，文档列内的子路径只有在该聚合的 schema 通过 `wow_catalog.declared_paths` 声明时才能绑定（`{key}` 匹配类型化映射的键）：任何未声明的路径——例如运行时子类的属性、开放对象下的嵌套键，或尚未进入已采纳 schema 的新节点字段——都会被拒绝，因为 schema 未描述的值无法确认是安全的。当 `__state` 源带有 `wow_catalog.path_types` 时，标量 JSON 子路径会按声明类型强类型提取（`int32`/`int64` 为 `Nullable(Int64)`、无界整数为 `Nullable(Int256)`、`decimal` 为 `Nullable(Decimal(76, 38))`、其余数字为 `Nullable(Float64)`、布尔为 `Nullable(Bool)`），字符串仍保持 `JSONExtractString(...)`。在绑定时会拒绝拿强类型数字 JSON 路径与非数字文本（如 `''`）比较或调用 `nullIf(num, '')`，因为缺失的 JSON 数字本身已读作 `NULL`。需注意 `state_numbers` 只为顶层扁平列保存原文（`_state_flat` / `o.total`）：通过 JSON 子路径读取的任何 `decimal`（包括顶层 `o.state.total` 与嵌套 `item.amount`）均经 ClickHouse JSON 解析，超过约 15 位有效数字会损失精度（需超过 15 位精确顶层小数时请引用扁平列）；缺少 `path_types` 的无类型 JSON 路径上，`MIN`/`MAX` 按字典序比较。表达式是一门小语言：引用、字面量、算术和比较、`and`、`or`、`not`、`in`、`between`、`is null`，以及对一组固定的 ClickHouse 函数的调用，即对同一行的值做的转换、日期、文本、条件和算术。超过 38 位的小数，例如 Wow 表中 `BigDecimal` 的列，表达式用离它最近的双精度值计算；直接取它的列保留每一位，转换函数（`toDecimal64(o.total, 2)`、`toString(o.total)`、`concat(o.total, ' CNY')`）读的也是每一位。只从参数里取一个、什么也不计算的调用（`ifNull`、`coalesce`、`nullIf`、`if`、`multiIf`、`greatest`、`least`）也一样，只要可取的每个参数都是同一小数位数的这种小数、直接写出的整数或 `null`：`ifNull(o.discount, 0)` 是精确的，求和也精确；`ifNull(o.discount, 0.5)` 则是双精度值。参数里有整数列（例如 `Int` 或 `Long` 的列）时，ClickHouse 拒绝这个调用：请写 `ifNull(o.discount, toFloat64(o.points))`，它也是双精度值。`BigInteger` 和 `ULong` 的列是 `Int256`，ClickHouse 不能把它与双精度值相加或相乘：请写 `toFloat64(o.supply) * o.price`。任何读取其他行、其他表或服务器的东西都不能调用。整数或浮点数除以零得到 `NaN` 或无穷大，而返回这种值的查询会[失败](../guide/datasets#query-it)：请写 `o.a / nullIf(o.b, 0)`，它在除数为零时为 null，这一列也随之可为 null。`filters` 也是表达式，按查询过滤的方式解读。`not`、`!=` 和 `not in` 保留值为 null 的行，计算出的值也一样：这一点上定义与查询不同，查询的 [`expression` 过滤](../reference/query-language#search-and-expressions)不匹配表达式没有值的记录，`ne` 也不例外。
- **保护级别**跟随血缘：由敏感值计算出的列，与那个值受到同样的保护；列可以声明自己的保护级别（`sensitivity`），低于其血缘要求的声明需要审批人才能发布。主体的租户、所有者和空间列在数据集中是 `tenant_id`、`owner_id` 和 `space_id`，它们也跟随源：源标记为敏感的列，与其他列一样在结果中脱敏、在比较中受限，而调用方的作用域仍然比较存储的值。`tenant_id` 受保护的数据集按页或以列表读取，不能用游标读取，它的流也不能续传：位置中含有租户。
- `identity` 指明标识一行的列，`eventTime` 指明相对时间过滤默认读取的列。两者都不能是受保护的列，即血缘所保护的列（除非它的 `sensitivity` 把保护降为无，这需要审批人）或自己声明了保护（带级别的 `sensitivity`）的列：指向这样一列的定义在起草或修订时会被拒绝，与服务的数据集文件相同（[从服务发布数据集](../guide/datasets#protection)）。

分析目录在定义起草或修订（`ReviseDataset`）时对照目录检查它，并拒绝指明未知源或列、跨租户关联，或调用了函数集之外的函数的定义。忽略大小写的文本判断 `containsIgnoreCase`、`startsWithIgnoreCase` 和 `endsWithIgnoreCase` 拿一个值与引号里写出的文本比较，如 `containsIgnoreCase(o.note, 'σ')`，第二个操作数是别的东西即被拒绝：它按 Unicode 的简单大小写折叠比较两者，与查询里忽略大小写的过滤在每个存储上一样，所以 `λόγος` 包含 `σ`、`Maſſe` 以 `mas` 开头，不论 ClickHouse 自己的大小写函数怎么说。

**有访问策略的聚合的 Wow 表，按该策略读取。** 作为主体或 `INNER` 关联的源时，策略决定行；作为 `LEFT` 关联的源时，该源的列在调用方不能读取处为空，设为 `accessMode: RESTRICT` 时同样决定行。这样的源的汇总与其他汇总一样，每组一行，组的汇总值只给能读取组中每一行的调用方：对其他调用方，`LEFT` 关联把汇总的列置空，`INNER` 关联或 `accessMode: RESTRICT` 去掉该行，而不是给出他能读取的那些行的合计。`REFERENCE_ONLY` 读取被关联的源而不带它的策略，需要审批人。写成声明式规则的策略随表的 `wow_catalog` 行携带；其他策略要询问拥有该聚合的服务，得不到它的答复时，该源的内容一概不读取。这一行由拥有该聚合的服务的 Sink 写入（[ClickHouse](../operate/clickhouse#wow-catalog)），其中 `_state` 和 `_state_flat` 表的行带有聚合的访问属性。受策略约束的表若没有这些属性或它们的列，读取它的定义在起草、修订或发布时都会被分析目录拒绝；已发布的数据集若变成读取这样的表，就转为需要修订。这样的数据集改由拥有该聚合的服务提供：在一个绑定到该聚合的数据集文件中声明（[从服务发布数据集](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)）。Sink 所在节点没有查询引擎（`wow.query.enabled: false`）时，这一行不说明是否由策略决定行，它的表同样被拒绝。

分析目录听取的不只是它采纳的那一行。当采纳的行写着 `default`，而这张表或持有相同行的表另有一行说明由策略决定时，任何数据集都不读取这张表：无论由谁写入，即使分析目录并不采纳它。每个写入者以最后一行为准，只要仍在已采纳行最新写入的活跃窗口（45 分钟）内就算；当不再有受信任的行描述这张表时，没有说明的行也算在内。服务的 Sink 换用了分析目录尚未信任的账户时，就是这种情形。读取这张表的数据集转为需要修订，其查询以 409 `wow.query.dataset-unavailable` 回答；问题说明和源的状态（`governedBy`）会指出是哪些行。要恢复服务，把新账户加入 `wow.analytics.catalog.trusted-writers`：分析目录随后采纳它的行，并在该行写着 `default` 时恢复这些数据集。如果那一行已经过时，来自不再使用的账户，就让分析目录所信任账户的服务继续刷新（或重启它）：一旦其最新写入超出该过时行的活跃窗口，过时行即不再算数。运行中的 Sink 在启动时及此后都会定期刷新它的行，因此两个账户的节点同时运行时，表会持续被拒绝，直到旧节点停掉且其行超出活跃窗口（至多约一小时）：请信任新账户，并停掉原来的节点。

## 发布与版本 {#publish-and-version}

`PublishDataset` 把定义编译成下一个版本，即数据集数据库（`wow_datasets`）中名为 `ds_<context>_<name>_<digest>_v<N>` 的 ClickHouse 视图，这是分析目录运行的唯一 DDL。context 和 name 转成小写，字母、数字和 `_` 以外的字符都写成 `_`；digest 是精确 id `<context>.<name>` 的 SHA-256 的前 10 个十六进制数字，让只在大小写、`-`、`_` 或 context 结束位置上不同的 id 各有自己的视图。某个版本的视图名应从它的发布记录读取，不要自己拼出来。分析目录的每个节点都读取发布记录，每 5 秒读取变化的部分，每 5 分钟读取全部，之后就从那个版本回答 `POST /wow/dataset/<context>/<name>/query`，每个值按它的源所说的方式遮蔽；它只有在读取了发布记录之后才就绪。订阅了的服务每 30 秒向分析目录询问变化的部分（`wow.query.dataset.catalog.poll-interval`）。

| 命令 | 作用 |
| --- | --- |
| `PublishDataset` | 把定义发布为下一个版本 |
| `ApproveDatasetPublication`、`RefuseDatasetPublication` | 决定需要审批人的发布。如果提出请求之后，这次发布又有了请求中没有写明的审批理由，批准会被拒绝；再次发布（若请求由切回产生，则再次切回）会带着新的理由重新请求 |
| `RollbackDataset` | 较早版本的定义今天编译出的结果与发布时相同时，重新提供该版本，如果它的视图已被删除就重新创建；否则把这个定义作为下一个版本发布，或像发布一样请审批者批准。不再能编译的定义会被拒绝 |
| `ConfigureDatasetDistribution`、`PromoteDatasetChannel` | 把一个已发布的版本固定到某个通道（`stable`、`canary`）或某个应用。固定当前版本以外的版本时，要求它的定义今天能够编译、读取源的方式与当时相同，所读的列仍是当时的类型，并且不会比该版本更严格地保护任何值 |
| `RetireDataset` | 停止查询；视图在保留期（默认 7 天）之后删除，在此之前再次发布会让数据集恢复 |

当发布由敏感值计算、在过滤条件或关联键中读取敏感值、以敏感值为汇总分组、展开元素数量受保护的数组（数组或包含它的值被标记，或其元素的每个值都是 `CONFIDENTIAL`），或降低了保护级别时，需要审批人；设置 `wow.analytics.catalog.require-publication-approval` 后，每次发布都需要审批人；`require-source-approval` 让每个源都要等到 `ApproveSource` 之后，数据集才能读取它。两个开关默认都关闭。以 `REFERENCE_ONLY` 关联也总是需要审批人，它的源不能向列、过滤条件或它自己的关联键提供敏感值，以此关联的汇总也不能读取敏感值：这样的定义会被拒绝。

## 源改变时 {#when-a-source-changes}

对源的改变会重新编译每个读取它的已发布数据集。编译出相同列（相同的名字和类型）的数据集，会自动发布为它的下一个版本：例如更严格的遮蔽、另一种呈现。其他任何情况都会把它标记为 `NEEDS_REVISION`：某个列会改变、它读取的某个源列换了类型、定义不再能编译，或者发布现在需要审批人。

需要修订的数据集，只要它已发布版本的视图仍给出发布时的那些列、它读取的源列仍是发布时的类型，并且保护不低于同一个定义今天会给出的保护，就继续提供那个版本。一旦其中一条不再成立，它的查询就以 409 `wow.query.dataset-unavailable` 回答，直到数据集重新发布或源恢复；问题记录在数据集的状态中。因此，发布之后某个值被标为敏感或级别提高、某个源的行改由访问策略决定，或者行改由另一列划定范围，都会在源的这次改变重新编译时停止提供。源列换了类型也一样，变为 `Nullable` 也算（例如 Wow 聚合的 `Int` 变成了 `Double`，或 `Double` 变成了 `BigDecimal`）：ClickHouse 把视图给出的值强制转换成建视图时的类型，2.75 变成 2，多半不报错，而分析目录不去猜哪些视图仍读得对。问题写明是哪一列、原来的类型和现在的类型；原样重新发布这个数据集即可。在分析目录重新读到源之前（一个 `refresh-interval` 之内），原来的视图仍会给出答案（[重建数仓](../operate/clickhouse#rebuild-the-warehouse)）。正在审核的源，对保护的改变在审核之后才计入，列的类型则立即计入。源不存在或正在审核，以及源不再有某个值，不会停止提供；当其中之一使定义无法编译时，其他源的改变只有自身就构成问题（例如标识列现在是敏感的），或者它有一列换了类型时才计入。

分析目录比较的是定义所写的源的列和带类型 JSON 子路径，不是分析人员视图底层又读取了什么。当 `wow_catalog.path_types` 中某个 JSON 子路径换了类型（包括在无类型文本与强类型数字/布尔之间切换）时，读取该路径的数据集同样停止提供，重新发布一次即可恢复。如果因超出声明式定义边界（例如 `UNION ALL`）而将自建 SQL 视图登记为 `ANALYST` 源，请把视图放在独立的视图数据库中，不要建在 Sink 库内，以免重建 Sink 库时把自建视图一并删掉；上游表列换类型时需先重建该视图，再发布读取它的数据集（[重建数仓](../operate/clickhouse#rebuild-the-warehouse)）。设了 `wow.analytics.catalog.watch.enabled: false` 时，分析目录不再重新读取任何表，完全注意不到类型的改变。

通道和应用所固定的版本同样随源而定：它们中任何一个读取的源改变时，以及每次发布时，都会重新检查。如果同一个定义现在会更严格地保护某个值、会以别的方式读取或划定行，或者除了源或值不存在之外还因其他原因被拒绝，又或者这个版本读取的某个源列现在换了类型，固定就移到数据集正在提供的版本；数据集的历史中记为 `DatasetDistributionConfigured`。除此之外，定义暂时不能编译（例如源正在审核）期间，以及数据集不提供任何版本期间，固定保持不变。要再次固定较早的定义，先把数据集切回它（`RollbackDataset`），分析目录会按现在的保护发布它，再固定由此得到的版本。10.0.0 之前设置的固定在同样的时刻检查，下一次 `PublishDataset` 时也会检查。分析目录升级后，如果视图读取源的方式有所不同，对较早版本的固定会在它读取的源下一次改变时以同样的方式移动，即使你没有改动任何东西。

## 查询数据集 {#query-a-dataset}

数据集像快照模型一样查询，使用同样的[查询语言](../reference/query-language)和同样的能力描述符，可以通过 HTTP、Kotlin 中的 `QueryApi.of(caller).datasets(…)` 或 TypeScript 的 `DatasetClient`。每个调用方只读到自己租户、所有者和空间的行，以主体的列为准。以共享维度为主体的数据集没有租户列：它以 tenantless 方式提供，由默认租户的调用方以及读取该租户的跨租户调用方读取，其他租户的调用方读不到（[数据集](../guide/datasets)）。引用聚合的列，即 Wow 表的 `aggregate_id` 或源声明的引用，把每一行链接到拥有该聚合的服务。数据集只读：它没有自己的命令，视图通过其应用声明的命令对一行执行操作。

数据集查询在自己的舱壁下运行，每个节点 `wow.query.dataset.max-concurrent`（8），所以分析永远不会从正在写入数仓的 Sink 那里抢走数仓。超出的查询会短暂等待，然后以 429 `wow.query.busy` 回答。未知的数据集以 404 `wow.query.dataset-not-found` 回答。

## 角色 {#roles}

| 角色 | 可以 |
| --- | --- |
| `analytics.catalog.admin` | 编辑者能做的一切、把源标记为已审核、管理连接和受信任的写入者；不能审批 |
| `analytics.catalog.approver` | 审核源、接受保护级别的改变、决定发布 |
| `analytics.catalog.editor` | 起草和修订源与数据集，发布、回滚和下线 |
| `analytics.catalog.viewer` | 读取分析目录 |

它们是平台角色：只对平台租户 `(platform)` 的调用方有效，别的租户的调用方持有其中一个时会被拒绝（[平台角色](../operate/security#platform-roles)）。查询数据集不需要其中任何角色，只需要节点的查询策略。分析目录的配置在 `wow.analytics.catalog.*` 之下；它的 [README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog) 列出了每个键。把 9.x 的数据集注册中心迁移到分析目录，是[平台服务](../migrate/platform)的一部分。
