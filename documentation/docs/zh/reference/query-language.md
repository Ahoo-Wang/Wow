---
title: 查询语言
description: 快照、事件和数据集模型的 JSON 查询语言：字段、过滤、排序和投影，查询种类及其回答，能力描述，以及错误。
outline: deep
---

# 查询语言

服务的每个查询模型，即每个聚合类型的快照和事件，以及每个数据集，都在 `POST …/query` 上接收同样的 JSON 查询。本页是这门语言的参考。示例查询 eShop catalog 的商品，每个示例都在 catalog 服务的测试中运行过。怎样在 Kotlin 中和经 HTTP 使用它，见[查询快照](../guide/queries)。

## 请求 {#a-request}

请求体是一个 JSON 对象：`kind` 指明操作，其他属性是该种类的查询。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/request.json -->

```json
{
  "kind": "paged",
  "filter": {
    "op": "and",
    "operands": [
      { "op": "eq", "field": "state.status", "value": "PUBLISHED" },
      { "op": "between", "field": "state.price", "lowerBound": 5, "upperBound": 50 }
    ]
  },
  "sort": [{ "field": "state.price", "direction": "asc" }],
  "pagination": { "index": 1, "size": 20 }
}
```

该种类没有的属性会返回 400 `wow.query.malformed`，violation 代码为 `unknown-property`；同一对象中给出多次的属性是 `duplicate-property`，不会读作最后一个值；没有 `kind` 或 `kind` 为其他值的请求体，是 `invalid-value` 或 `unknown-value`。

协议自己定义的词一律是小写短横线：`kind`、`op`、`type`、`direction`、`total`、`mode`、`unit` 等枚举类属性，错误码与 violation 代码，以及描述符里的取值（`"not-in"`、`"date-histogram"`、`"unknown-field"`、`"snapshot"`）。只认这一种写法：`"NOT_IN"` 是 `unknown-type`。后端注册的自定义查询模型或值类型遵守同一规则，不符合的会在服务启动时被拒绝，消息里给出小写的写法。有两类取值保留自己的写法，因为它们不是协议定义的：领域的取值（下文的 `"PUBLISHED"` 是商品的状态），以及时区 ID 与 ISO-8601 时长（`Asia/Shanghai`、`PT30M`）。描述符里的时间单位是 JDK `TimeUnit` 名称的小写（`"milliseconds"`）。

## 跨租户 {#across-tenants}

查询读取调用方的租户。带 `crossScope` 的调用方可以在查询路由上通过 `Wow-Scope` 指明其他租户来读取它们：`tenant=*` 表示每个租户，或者一个内部列表 `tenant=("t1" "t2")`。只写它们时，以调用方自己的所有者与空间读取；读取每个所有者的运维人员要写明没有，`tenant=*, owner=?0, space=?0`（[Wow-Scope](./http#wow-scope)）。在 `wow.query.allow-cross-tenant` 打开之前这项功能是关闭的，关闭时这样的查询返回 403 `wow.auth.forbidden`。

- 租户固定的聚合类型仍然只在那个租户中读取。不包含它的列表返回 400 `wow.query.malformed`。
- 无论是否有查询观察者做审计，每个跨租户查询都会在 `me.ahoo.wow.query.CrossTenantAudit` 上以 INFO 级别记录。
- 命令和状态读取从不跨租户：在那里，`tenant` 为 `*` 或列表会返回 400。
- 在进程内，受信代码通过 `NodeQueryApi.trusted()` 读取每个租户，这是它所在节点的读取 API：作业、投影的重建、服务自己的路由。调用方的读取通过 `QueryApi.of(caller)`（在调用方自己的租户与作用域内）或 `QueryApi.of(caller, target)`（指名另一个作用域，在进程内由读取侧的作用域规则准入，通过 HTTP 时在用户模式下以 `Wow-Scope` 发送、在服务模式下写在 `Wow-Call` 的根中）；客户端的 `QueryApi`，即 `WowClient` 为另一个服务给出的那个，只有 `of`，因为对端总是代调用方读取，从不受信。受信的快照查询按 ref 读取状态（`state(ref)`），因为没有租户限定它们；调用方的查询还可以按聚合 ID 读取。

## 字段路径 {#field-paths}

字段由它的逻辑路径指明，这是一个由 `.` 连接各段的 JSON 字符串：`state.address.city`。每段以字母或 `_` 开头（字母或 `_` 之前还可以带 `@` 前缀，用于多态类型 ID，如 `state.value.@type`，不会为其生成查询常量），包含字母、数字、`_` 和 `-`；第一段之后的段也可以是数组下标（`state.lines.0`，同样没有生成的常量）。

快照模型的记录包含系统字段，以及位于 `state` 下的状态：

| 字段 | 类型 | 包含 |
| --- | --- | --- |
| `tenantId` | string | 聚合的租户 |
| `aggregateId` | string | 聚合的 ID，在它的租户内唯一；记录的身份 |
| `version` | integer | 它的事件数 |
| `ownerId`、`spaceId` | string 或 `null` | 它的所有者和空间 |
| `deleted` | boolean | 它是否已删除 |
| `access` | object | 它声明的访问属性；`access.<name>` 指明其中一个，类型按 Manifest 的声明 |
| `firstEventTime`、`lastEventTime` | integer | 它第一个和最后一个事件的时间，纪元毫秒 |
| `operator`、`firstOperator` | object 或 `null` | 谁发送了最后一条和第一条命令：`{id, tenantId, actedElsewhere}`；匿名调用方为 `null`。按 `operator.id` 过滤 |
| `schedules` | object | 它保有的调度，按键存放每条规则：`type`（`at`、`after` 或 `cron`），以及 `epochMillis`、`millis`，或 `expression`、`timeZone` 和 `misfire`；`schedules.<key>` 指明其中一条，`schedules.<key>.millis` 指明它的一个部分 |
| `state.*` | 由状态 schema 决定 | 状态，按补全后的 Manifest 片段中的状态 schema 描述 |

模型不认识的路径返回 400 `wow.query.invalid`，`unknown-field`。集合元素的字段只能在对该集合的 `element-match` 中、相对于元素来指明（否则为 `element-scope-required`）。[能力描述](#the-capability-descriptor)列出每条路径，以及它接受的操作符、排序和聚合。字段的 `aliases`（能力描述列出它们）是查询可以用来指明它的其他路径，例如它改名之前的名字；它们只用于输入：响应总是把每个字段放在它的规范 `path` 下。

调度按其规则的某个部分过滤和排序，例如 `schedules.pay.epochMillis`；每种快照存储都支持，从第一条保有这个键的记录起即可查询，没有这个键的记录在此处没有值。路径按点号切分，所以键里含有点号的调度能读回，却没有路径能指明它。Elasticsearch 不对 `schedules` 做聚合，也不在其上计算表达式：以它分组、作指标或写进表达式都会被拒绝（`unsupported-capability`），`first` 或 `last` 的 `orderBy` 指明它时同样被拒绝（`storage-unsupported`）。

`events` 模型每条已提交的流一条记录：`aggregateId`、`tenantId`、`version`、`commitTime`、`commandId`、`requestId`、`commandType`、`ownerId`、`spaceId`、`access`（聚合当前的访问属性，`owner` 与 `space` 也在其中，`access.<name>` 指明其中一个；未盖章的流为 `null`）、`operator`，以及 `events`，每个事件为 `{name, revision, body}`。对事件的过滤是在 `events` 上的 `element-match`，对事件的聚合要先展开 `events`；两者见[查询事件流](../guide/event-queries)。部署可以要求每个事件查询都指明它的聚合（`wow.query.events.unpinned`）。

## 过滤 {#filters}

过滤是一棵由节点组成的树。每个节点是一个 JSON 对象，`op` 指明它的操作符，旁边是该操作符的属性。没有 `op` 的对象（9.x 的 `Condition`）会被拒绝。

### 值 {#values}

值是一个 JSON 标量：字符串、数字、布尔值，或者在操作符允许的地方为 `null`。数字保持它的精度：`1.50` 仍是小数，超过 2^53 的整数是精确的。一个数字小数点后至多 16,383 位、小数点前至多 131,072 位，即 PostgreSQL `numeric` 的上限，也是各存储里最宽的精确小数：`1e-500000000` 在问任何存储之前就被拒绝（`storage-unsupported`），与 `NaN` 和无穷大一样。这是查询 API 对精确小数位数的上限（进程内直接生效，经由 HTTP 时可通过指数形式如 `1e1000` 表达）；在 HTTP 请求体中，Jackson 默认的 `StreamReadConstraints` 还会将单个数字字面量限制在至多 1,000 位（同时限制嵌套深度至多 500 层、属性名长度至多 50,000 个字符），超出时会在查询校验之前直接返回 `400 wow.query.malformed`（违规码 `invalid-json`）。与 `Float64` 的数据集列比较时，数字按它的双精度值比较，与 `Float32` 的列比较时按离它最近的 32 位浮点数比较；列的浮点类型装不下的（超出范围，或舍入为零，或舍入为次正规的双精度数）同样被拒绝。与它比较的是列里存的浮点数，不一定是写入时文本所指的那个：ClickHouse 从文本（JSON、CSV、TSV、`VALUES`）读入时，会把某些数字存成相邻的浮点数，所以 `eq` 和 `lte` `1.14` 都找不到从文本 `1.14` 载入 `Float64` 列的行，`gt` 却会找到它。这时请用两边留有余量的范围，或用 `Decimal` 列。值必须与状态 schema 中字段的类型相符（否则为 `value-mismatch`）：字符串字段与字符串比较，数字字段与数字比较，整数字段与整数比较：小数的形式 `7.0` 和 `1e2` 不能用于整数字段。时间字段（`Instant`、`LocalDate`，或带 `@QueryTemporal` 的整数或字符串）与它自己的编码比较：`Instant` 用 RFC 3339 日期时间字符串（如 `"2026-10-13T08:00:00Z"`，见[JSON 值](./json-values)），`LocalDate` 用 `"2026-10-13"`，整数纪元字段用纪元毫秒。`@QueryTemporal` 模式没有从年开始按固定宽度写出各字段的字符串（`dd/MM/yyyy`），以及 `Duration`、`Period` 或 `OffsetTime` 字段，只能做等值比较：它们的文本顺序不是值的顺序（`PT10M` 排在 `PT5M` 之前），所以对它们做范围比较、排序或[相对时间过滤](#relative-time)都是 `unsupported-capability`。对于快照，日期字符串（`Instant` 或其他日期时间字符串）仅在 Elasticsearch 上（以及 ClickHouse 数据集的日期时间列上）支持比较、排序和分组；PostgreSQL、MongoDB 以及内存测试查询引擎都会拒绝在快照日期字符串上做比较（`unsupported-capability`），仅允许存在性检查（`exists`、`not-exists`）——若需要在这些存储上对快照做范围查询或排序，请改为存储整数纪元字段。在支持比较日期字符串的后端上，日期字符串按它所指的时刻比较，精确到毫秒：`eq` `"2026-10-13"` 匹配那一天的第一个时刻（`2026-10-13T00:00:00Z`），而不是一整天；`"2026-10-13T08:00:00Z"` 也不包含那一秒余下的部分。其操作数是带偏移的日期时间（RFC 3339，`"2026-10-13T08:00:00Z"`、`"2026-10-13T16:00:00+08:00"`）或只有日期（那一天在 UTC 的第一个时刻）；其他任何文本（没有偏移的时间、纪元毫秒的文本、`"2026-10"`）都是 `value-mismatch`。没有偏移的时间（`"2026-11-02T05:00:00"`，即 HTML `datetime-local` 输入给出的值）在有人假定一个时区之前不指明任何时刻，而服务端不作这种假定：请写出它的偏移。在支持比较日期字符串的后端上，精确到毫秒成立：同一毫秒内的操作数与存储的时刻相等（`"2026-10-13T08:00:00.0005Z"` 等于 `"2026-10-13T08:00:00Z"`），范围把操作数所在的整个毫秒包含在内，查询的 `filter` 与指标自己的过滤条件都是如此。要匹配一天，请用范围（`gte` 当天、`lt` 次日；日期列表用 `between`，它的两端由同一个日期满足），或在当天所在时区里用[日历过滤器](#relative-time)。含有未配对代理项的字符串（单独的 `"\ud800"`，JSON 可以写出）在每个操作符、每个后端上都是 `value-mismatch`：没有存储能保存它，存储的驱动会把它当作 `?` 发送。

### 比较 {#comparisons}

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `eq` | `field`，`value`：标量或 `null`，即使为 `null` 也要给出 | 字段等于 `value`；`null` 表示询问字段是否为 null。省略 `value` 的过滤会被拒绝（`invalid-request`），不会读作 `null` |
| `ne` | `field`、`value`，给出方式与 `eq` 相同 | 字段不等于 `value` |
| `gt`、`gte`、`lt`、`lte` | `field`，`value`：标量，不能为 `null` | 字段大于、大于等于、小于、小于等于 |
| `between` | `field`，`lowerBound`、`upperBound`：标量，不能为 `null` | `lowerBound <= field <= upperBound`，两端都包含；字段是数组时，由[同一个元素](#presence)满足两端 |
| `in` | `field`，`values`：非空的标量数组，不含 `null` | 字段等于 `values` 中的某一个 |
| `not-in` | `field`、`values` | 字段不等于 `values` 中的任何一个 |

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/in.json -->

```json
{
  "kind": "list",
  "filter": { "op": "in", "field": "state.status", "values": ["PUBLISHED", "DELISTED"] },
  "limit": 50
}
```

`in` 接收 `values`，而不是 `value`；`between` 接收 `lowerBound` 和 `upperBound`，而不是一个数组。

### 字符串 {#strings}

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `contains` | `field`，`value`：字符串，`stringComparison` | 字段包含 `value` |
| `starts-with` | `field`、`value`、`stringComparison` | 字段以 `value` 开头 |
| `ends-with` | `field`、`value`、`stringComparison` | 字段以 `value` 结尾 |
| `is-empty-string` | `field` | 字段是 `""` |
| `is-not-empty-string` | `field` | 字段是 `""` 以外的字符串 |

`stringComparison` 是 `case-sensitive`（默认）或 `case-insensitive`。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/strings.json -->

```json
{
  "kind": "list",
  "filter": { "op": "contains", "field": "state.name", "value": "mug", "stringComparison": "case-insensitive" }
}
```

忽略大小写时，字段文本与 `value` 都先按 Unicode 的简单大小写折叠（simple case folding）逐个字符折叠，再作比较。不用任何语言自己的规则；无论数据库的 locale、排序规则或版本如何，每个后端的回答都相同：
- `Ärger` 以 `äR` 开头，就像 `Wow` 以 `w` 开头。
- `ſ` 与 `s` 相同，`µ` 与 `μ` 相同，`ǅ` 与 `Ǆ`、`ǆ` 相同。
- `Σ`、`σ` 与 `ς` 无论在词中什么位置都相同，所以 `ΟΔΟΣ` 以 `ος` 结尾，`Σίσυφος` 以 `ς` 开头。

只有一个字母不与任何其他字母折叠：`İ`（U+0130）。`İstanbul` 以 `İS` 开头，但不以 `is` 开头；无点的 `ı` 也不与 `i` 相同。

存储匹配的是由 `value` 生成的正则表达式，它为每个字母列出其所有大小写形式（`äR` 即 `[Ää][Rr]`），所以除内存后端外，每个后端上忽略大小写的 `value` 都有长度上限，更长的 `value` 在发出任何请求之前就被回答 `storage-unsupported`：
- **Elasticsearch：** 约 250 个字母（[Elasticsearch](../operate/elasticsearch#snapshot-queries)）。
- **MongoDB：** 约 8,000 个字母，即它的正则表达式上限 32,764 字节；区分大小写的 `value` 也受这个上限约束。
- **PostgreSQL：** 约 8,000 个字母，即正则表达式 32,764 字节，远低于 PostgreSQL 认为过于复杂的表达式。区分大小写的 `value` 是 `LIKE`，没有这个上限。
- **ClickHouse：** 约 16,000 个字母。每个文本都是查询参数，按它在 HTTP 表单字段里的形式至多 131,072 字节：ASCII 字母、数字或 `-._~` 计一个，其余每个 UTF-8 字节计三个。所以区分大小写的 `value` 也有上限：131,072 个 ASCII 字母，或 21,845 个双字节字母。

### 集合 {#collections}

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `contains-all` | `field`，`values`：非空的标量数组 | 数组字段包含 `values` 中的每一个 |
| `is-empty` | `field` | 数组字段为空（在声明 `null-or-empty-as-missing` 的存储上也匹配 `null` 或缺失，见[存在性](#presence)） |
| `element-match` | `field`，`predicate`：一个过滤 | 数组字段中有一个元素匹配 `predicate`，其中的字段相对于元素 |

<!-- sample: fragment -->

```json
{
  "op": "element-match",
  "field": "state.lines",
  "predicate": {
    "op": "and",
    "operands": [
      { "op": "eq", "field": "sku", "value": "B" },
      { "op": "gte", "field": "quantity", "value": 2 }
    ]
  }
}
```

谓词匹配一个元素：两个条件在同一行上成立。它不能包含系统字段过滤、对整个模型的 `search`，也不能包含 `expression`（`400 wow.query.malformed`，`invalid-request`）。

### 存在性 {#presence}

缺失的字段和显式的 `null` 都是 null；只有缺失的字段才是不存在。与某个值的比较、字符串操作符或范围，从不匹配 null 字段，而 `ne` 和 `not-in` 会匹配。在数组字段上，标量操作数匹配任意元素，带数组操作数的 `eq`（仅在进程内）匹配整个数组。`between` 要求由同一个元素满足两端，每个后端都是如此：`[2, 9]` 里没有 3 到 6 之间的元素。[相对日期](#relative-time)的窗口也是如此：只含昨天和明天的列表不匹配 `today`。用 `and` 连起来的两个比较是两个条件，可以各由一个元素满足：`gte` 3 加 `lte` 6 匹配 `[2, 9]`。存在性问的是字段的值，而不是它的元素：含 `null` 元素的数组（`[null, "x"]`）是存在且非 null 的，所以在每个后端上 `is-null` 都不匹配它，`is-not-null` 都匹配它。当存储的模型描述符将某个字段列在 `null-or-empty-as-missing` 约束下时（Elasticsearch、ClickHouse 数据集和 PostgreSQL 数据集），显式的 `null` 或空数组（`[]`）与缺失字段不可区分：`is-null`、`not-exists` 和 `is-empty` 都会匹配这三种情况，而 `is-not-null` 和 `exists` 要求字段非 `null` 且非空。

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `is-null` | `field` | 字段为 `null` 或缺失 |
| `is-not-null` | `field` | 字段有值 |
| `exists` | `field` | 字段存在，包括 `null` |
| `not-exists` | `field` | 字段缺失 |

没有品牌的商品：

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/presence.json -->

```json
{
  "kind": "list",
  "filter": { "op": "is-null", "field": "state.brandId" }
}
```

### 相对时间 {#relative-time}

每个操作符都接收 `field`，以及可选的 `timeZone`（IANA 时区，例如 `Asia/Shanghai`，或者偏移量，例如 `+08:00`；默认 UTC，从不使用服务器自己的时区）。过滤器不带编码：服务器按字段记时间的方式写出窗口的边界，即模型声明的方式（`@QueryTemporal`），纪元数字用它的单位，文本用它的模式。文本只有在它的模式从年开始按固定宽度写出各字段（`yyyy-MM-dd`）时才能取窗口，与范围比较一样。在数组字段上，由[同一个元素](#presence)落在窗口里。

| `op` | 其他属性 | 匹配 |
| --- | --- | --- |
| `today`、`yesterday`、`tomorrow` | | 那一天 |
| `this-week`、`last-week`、`next-week` | | 那一周 |
| `this-month`、`last-month`、`next-month` | | 那个月 |
| `this-year`、`last-year`、`next-year` | | 那一年 |
| `before-today` | `time`：`"18:00"` 或 `"18:00:30"` | 今天那个时间之前 |
| `recent-days` | `days`：整数 | 最近 `days` 天之内，包括今天 |
| `earlier-days` | `days` | 最近 `days` 天之前 |
| `before-now`、`after-now` | `offset`：ISO-8601 时长，默认 `PT0S` | 服务器当前时间加上 `offset` 之前或之后（`-PT30M` 表示往回看半小时） |

窗口的边界若是字段无法容纳的值，会被拒绝（`value-mismatch`）：偏移超出时间点的范围，时刻超出该字段纪元单位的 64 位计数，或在以文本保存时间的字段上，时刻落在 1 至 9999 年之外，其模式无法以四位数字写出年份。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/relative-time.json -->

```json
{
  "kind": "list",
  "filter": { "op": "recent-days", "field": "lastEventTime", "days": 7, "timeZone": "Asia/Shanghai" }
}
```

时刻以时刻的形式传递：纪元数字，或带偏移量的 ISO-8601 字符串（`2026-10-21T08:00:00Z`）；PostgreSQL 数据集列中存储的 `'infinity'` 与 `'-infinity'` 在记录读取时返回 `"infinity"` 与 `"-infinity"`，在日期计算（`date-histogram`、`date-part`、`date-diff`）中返回 `500 wow.query.failed`。在一天的边界有意义的地方，请求要指明它的时区；调用方给出时区时，TypeScript DSL 总会发送 `timeZone`。

### 系统字段 {#system-fields}

这些操作符不指明 `field`：每个都过滤模型定义的一个系统字段。

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `id` | `value`：字符串 | 记录的身份：在快照模型上是 `aggregateId` |
| `ids` | `values`：非空的字符串数组 | 这些身份之一 |
| `aggregate-id`、`aggregate-ids` | `value` / `values` | 聚合 ID |
| `tenant-id`、`owner-id`、`space-id` | `value` | 租户、所有者、空间 |
| `deletion` | `state`：`active`、`deleted` 或 `all` | 处于该删除状态的聚合 |
| `match-all`、`match-none` | | 每条记录、没有记录 |

系统字段与其他字段一样按原值比较：调用方对模型所保护的系统字段的过滤会被拒绝（`protected-comparison`），与直接指明该字段的过滤相同。快照模型和事件模型的系统字段都不受保护，数据集的身份列也从不受保护，因为对它的保护会被拒绝（[从服务发布数据集](../guide/datasets#protection)），但它的租户、所有者或空间列可以受保护。节点自己追加的条件，即调用方的作用域和各策略的限制，不会被拒绝；`QueryFilter` 写进查询的条件则与调用方自己的一样会被拒绝。

快照查询只看到没有删除的聚合，除非它的过滤自己指明了 `deletion`。员工 `erin` 最后修改过的商品，无论是否已删除：

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/system-fields.json -->

```json
{
  "kind": "list",
  "filter": {
    "op": "and",
    "operands": [
      { "op": "deletion", "state": "all" },
      { "op": "eq", "field": "operator.id", "value": "erin" }
    ]
  }
}
```

调用方的租户、所有者和空间总会被加上；过滤不能放宽它们。

### 检索与表达式 {#search-and-expressions}

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `search` | `query`：非空字符串，`fields`：路径（不写表示后端检索整条记录时读的字段：Elasticsearch 上为标了 `@QueryText` 的字段，MongoDB 上为它的文本索引中的字段），`mode`：`terms`（默认）或 `phrase` | 全文匹配，需要后端支持：不指定字段而后端不提供时为 `model-search-unsupported`，字段不能按词检索时为 `unsupported-capability`。MongoDB 每个查询只执行一个检索，且不能在 `or` 或 `nor` 之下：`storage-unsupported` |
| `expression` | `expression`，`comparison`：`eq`、`ne`、`gt`、`gte`、`lt`、`lte`，`value`：有限的数字 | 每条记录计算出的 `expression` 满足这个比较；没有值的记录不匹配 |

`expression` 是 `{"type":"field","field":…}`、`{"type":"constant","value":…}`、`{"type":"binary","operator":"add|subtract|multiply|divide","left":…,"right":…}` 和 `{"type":"date-diff","from":…,"to":…,"unit":"second|minute|hour|day"}` 之一：

<!-- sample: fragment -->

```json
{
  "op": "expression",
  "expression": { "type": "date-diff", "from": "state.paidAt", "to": "state.shippedAt", "unit": "hour" },
  "comparison": "gt",
  "value": 24
}
```

计算值在每个后端上都是双精度，正如 `AggregationExpression` 所声明的：`expression` 过滤、基于表达式的指标或分组，以及派生指标。所以 `amount * 3 > 0.3` 会匹配 `amount` 为 0.1 的记录，因为 0.1 × 3 是 0.30000000000000004；`amount / 0.1 < 3` 会匹配 0.3。需要精确的地方（如金额），比较存储的字段，而不是计算值：在每个存储十进制数的后端上，字段与值的比较都是精确的。超出双精度范围的计算值（`expression` 过滤、表达式分组、表达式指标，或不读窗口的派生指标）是无值（在允许表达式时由描述符约束 `computed-overflow-omitted` 声明），下溢的计算值是 0；只有 PostgreSQL 例外，它会拒绝该查询（`wow.query.out-of-range`），下溢也是如此；基于窗口的算术溢出在每个后端上都会把非有限值转为 `null`（纯 `total` 或 `running` `sum` 本身超出双精度范围时查询失败）。作为常量或比较值的次正规双精度数（小于 2.2250738585072014E-308 的非零值），除 ClickHouse 外的每个后端都会计算；ClickHouse 读不了这种值，会拒绝该查询（`storage-unsupported`）。

普通字段的聚合按存储的十进制数计算，只有后端按有限精度计算的地方例外；各后端在描述符的 `analysis.rounding` 中列出受影响的字段、函数与精度（`double` 或 `decimal128`），同时也列出每个后端都按双精度计算的聚合（凡提供的字段或动态模式均列出 `stddev`、`variance`、`percentile`，凡提供算式或派生指标均列出 `fields` 为空列表的模型级 `expression` 与 `derived`）：

| 计算 | 按存储的十进制数 | 按双精度 |
| --- | --- | --- |
| 普通字段的 `sum`、`avg`、`min` 和 `max` | 内存、PostgreSQL（十进制数与整数）、MongoDB（有界整数及 `min`、`max`；十进制数与无界整数的 `sum` 与 `avg` 舍入到 34 位 `decimal128`）、Elasticsearch（32 位整数的 `min` 与 `max`）、ClickHouse（`Decimal` 列与整数的 `sum`、`min`、`max`） | Elasticsearch（十进制数与非 32 位整数；32 位整数的 `sum` 与 `avg`）、PostgreSQL（浮点列的 `sum` 与 `avg`）、ClickHouse（`Decimal` 列与整数的 `avg`；浮点列的 `sum` 与 `avg`） |
| 指标的 `having` 比较：2^53 + 1 的和大于 2^53，并等于操作数 `9007199254740993` | 内存、PostgreSQL（十进制数与整数）、MongoDB、ClickHouse（计数，或整数列、`Decimal` 列的 `sum`、`min`、`max`），以及每个后端上的计数，各自与操作数文本所写的数比较 | Elasticsearch 的 `sum`、`avg`、`min`、`max`，以及每个按双精度计算的指标（PostgreSQL：浮点列的指标；ClickHouse：`avg`、浮点列的指标），各自与操作数的双精度值比较 |
| 普通字段上 `histogram` 的键：10.50 在 `interval` 为 0.07 时是 10.50 | 内存、PostgreSQL（十进制数与整数）、MongoDB、ClickHouse（`Decimal` 或整数列） | Elasticsearch、PostgreSQL（浮点列）、ClickHouse（浮点列） |

各后端声明的 `analysis.rounding`：

| 后端 | 精度 | 函数 | 字段 |
| --- | --- | --- | --- |
| 内存 | — | — | 无 |
| PostgreSQL | `double` | `sum`、`avg` | 浮点数据集列 |
| MongoDB | `decimal128` | `sum`、`avg` | 十进制数与无界整数 |
| Elasticsearch | `double` | `sum`、`avg`、`min`、`max` | 十进制数与非 32 位整数 |
| Elasticsearch | `double` | `sum`、`avg` | 32 位整数 |
| ClickHouse | `double` | `sum`、`avg` | 浮点数据集列 |
| ClickHouse | `double` | `avg` | `Decimal` 列与整数 |

除上表列出的后端特定普通字段舍入项外，每个后端还会在 `analysis.rounding` 中以 `double` 声明凡提供的每字段或动态模式的 `stddev`、`variance`、`percentile`，以及在允许算式（`analysis.expressions` 为 `true`）或派生指标（`analysis.metrics` 包含 `"derived"`）时声明 `fields: []` 的 `expression` 与 `derived`。

小数位多于 PostgreSQL 的 `numeric` 所保留的 `having` 操作数，或双精度值无法与 0 区分的操作数（`1e-400`），在每个后端上都按它的双精度值比较；在 MongoDB 自己筛选分组时，有效数字多于 34 位的操作数也是如此。派生指标和窗口把它引用的每个指标都按双精度读取，与每个计算值一样。在 ClickHouse 上，桶需要超过 76 位数字的 `histogram` 会被拒绝（`storage-unsupported`），基于 `Int256` 或 `UInt256` 列的就是如此（状态里 `BigInteger` 的列是 `Int256`）。在 MongoDB 上，存为 double 的字段按它的 15 位有效数字进入 `histogram`；十进制数或无界整数的 `sum` 与 `avg` 保留 34 位有效数字（在 `analysis.rounding` 中声明为 `decimal128`），需要更多位的结果会舍入到 34 位。

### 组合 {#combinators}

| `op` | 属性 | 匹配 |
| --- | --- | --- |
| `and` | `operands`：非空的过滤数组 | 每个操作数 |
| `or` | `operands` | 至少一个操作数 |
| `nor` | `operands` | 没有任何操作数 |

没有 `not`：只有一个操作数的 `nor` 就是对它取反。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/nor.json -->

```json
{
  "kind": "list",
  "filter": { "op": "nor", "operands": [{ "op": "eq", "field": "state.status", "value": "DELISTED" }] }
}
```

### 上限与开销 {#limits-and-cost}

经 HTTP 时，一个过滤至多 `wow.query.budgets.http.max-filter-nodes` 个节点（128，调用方的范围也计入），每个节点至多列出 `max-filter-values` 个值（1000），例如 `in` 的值（`filter-too-large`）。有些操作符无法使用索引：`nor`、`ne`、`not-in`、`contains`、`ends-with`、不区分大小写或为空的 `starts-with`、`is-empty`、`is-not-empty-string`、`is-null`（以及值为 `null` 的 `eq`，二者问的是同一件事）、`is-not-null`、`not-exists` 和 `expression`。设置 `wow.query.budgets.http.allow-expensive-operators: false` 时，它们会被拒绝（`expensive-operator-disabled`）：描述符会移除被拒绝的字段操作符（`starts-with` 仍保留并由 `starts-with-requires-prefix` 说明前缀要求，`eq` 拒绝 `null`），并在 `constraints` 中列出 `nor-refused`（覆盖根过滤、元素过滤和指标过滤中的 `nor`）。若同时设置 `wow.query.budgets.http.unindexed-sort-expensive: true` 且存储将至少一个可排序字段或动态模式标记为 `sort.indexed: false`，`constraints` 会列出 `sort-starts-indexed`：`single`、`list`、`paged`、`cursor` 或流式 `list` 中调用方所写的首个排序键不能是 `sort.indexed: false`（无索引字段仍可排在有索引或省略 `sort.indexed` 的首个排序键之后，因此 `sort.paged` 与 `sort.cursor` 保持 `true`；默认顺序、追加的决胜键与聚合排序不受此约束判定）。

预算允许更多值（`max-filter-values: 0` 表示不设上限）或没有预算的调用方，会碰到存储自己的上限，在发出任何请求之前被拒绝（`storage-unsupported`）：在 Elasticsearch 上，`in`、`not-in` 或 `ids` 的值超过 65,536 个，即 terms 查询所能容纳的上限；在 ClickHouse 上，语句超过 262,144 字节（长的 `in` 就会如此），或值合计超过约 1 MiB（它们随请求的 URI 发送）；在 PostgreSQL 上，绑定的值超过 65,535 个，集合上同样多值的 `in` 或 `contains-all` 就会如此。在 PostgreSQL 上，含 NUL 的 `terms` 分组 `missingKey` 同样被拒绝，因为它的文本无法容纳 NUL；过滤操作数中的 NUL 则与其他后端的回答一致。

## 排序与投影 {#sort-and-projection}

`sort` 是一个由 `{"field": …, "direction": "asc" | "desc"}` 组成的数组，至多 32 项，每个字段只出现一次。只有能力描述说明可以排序的字段（`sort.paged`、`sort.cursor`）才能排序。缺失值与 `null` 升序排在最前、降序排在最后；数组升序按其最小元素排序（`null` 元素最小），降序按其最大元素排序。无法这样排序元素可能为 `null` 的数组的存储（Elasticsearch）不提供该字段的排序。声明了多种类型（例如字符串或数字）的字段按类型排序其值：先数字，再字符串，再布尔值，同类型内按值排序。内存后端与 MongoDB 提供这种排序；PostgreSQL 和 Elasticsearch 不为这样的字段提供排序，ClickHouse 拒绝声明这种字段的数据集。没有后端会按声明了两类类型（例如字符串与数字）的字段排序游标（其 `sort.cursor` 为 `false`）：游标靠比较值来续读，而存储只在同一类值之内比较；请改用偏移分页。

文本在每个后端（内存后端在内）都按码点排序与比较（`gt`、`between` 等），与各存储的顺序一致：`Ａ`（U+FF21）排在 `😀`（U+1F600）之前，而按 UTF-16 码元会是相反的顺序。

在所有排序字段上都相同的记录，按记录的唯一键（快照模型上是 `tenantId`、`aggregateId`；数据集是它的租户列（如果有），然后是它的标识）排序，方向与最后一个排序字段相同；没有排序时为升序。所以按 `lastEventTime` 降序排序的列表、分页和游标，会把并列的记录按键降序给出，各页之间的顺序也一致。

`projection` 是 `{"include": [paths], "exclude": [paths]}`；两者都没有时，返回完整的记录。被包含的路径会保留它的子孙。同一条路径给了两次（原样或以同一字段的另一个名字）只算一次。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/projection.json -->

```json
{
  "kind": "list",
  "filter": { "op": "match-all" },
  "projection": { "include": ["aggregateId", "state.name", "state.price"] },
  "limit": 50
}
```

## 查询种类 {#query-kinds}

| `kind` | 请求属性 | 响应 |
| --- | --- | --- |
| `single` | `filter`、`projection`、`sort` | 按 `sort` 排序的第一条记录；没有匹配时返回 404 `wow.query.not-found` |
| `list` | `filter`、`projection`、`sort`、`limit` | `{"list": [records], "limited": …}`；带 `Accept: text/event-stream` 时为服务端推送事件 |
| `paged` | `filter`、`projection`、`sort`、`pagination`、`total` | `{"total": …, "exact": …, "list": [records]}` |
| `cursor` | `filter`、`projection`、`sort`、`size`、`cursor` | `{"list": [records], "nextCursor": …}` |
| `count` | `filter`、`limit` | `{"count": …, "exact": …}` |
| `aggregate` | `filter`、`elements`、`groupBy`、`metrics`、`sort`、`limit`、`having` | `{"rows": [rows]}` |

每个种类的 `filter` 都默认为 `match-all`，匹配每条记录；`filter` 为 `null` 会被拒绝。

### `list` {#list}

`limit` 是返回记录的最大数量，至少为 1。不写时取 `wow.query.budgets.http.default-list-size`（100），至多允许 `max-list-size`（1000）（`size-out-of-range`）。JSON 响应为 `{"list": [records], "limited": <bool>}`，匹配记录多于返回条数时 `limited` 为 `true`。`limit` 小于 1、`pagination` 的页码或页大小小于 1，或者 `sort` 超过 32 个字段，会在读取请求体时被拒绝（`400 wow.query.malformed`，`invalid-request`）。带 `Accept: text/event-stream` 时，记录以服务端推送事件的形式流出，每条一个 `row` 事件，流总是以一个 `end` 事件结束，`{"reason": …, "resumable": …}`：

- **可续读。** 存储按 keyset 分页（描述符的 `record.stream.resumable`）且排序能构成游标时，服务端按每块 `wow.query.stream.chunk-size` 条（500）分块读取匹配的记录：请求写了 `limit` 时至多读取这么多条，不写时读取全部匹配；不受预算（`default-list-size`、`max-list-size`）限制，每个 `row` 以它的位置作为 `id`。带 `Last-Event-ID` 的请求从那条记录之后严格地继续，在任何节点上都一样。流运行 `wow.query.stream.max-hold`（30 秒）后以 `hold-expired` 结束，存储在下一块之前没有空闲许可时以 `permit-reclaimed` 结束，节点停止时以 `node-stopping` 结束；这几种都可以续读，客户端从最后一个 `id` 再请求即可。所有匹配都发送完时以 `complete` 结束。
- **不可续读。** 其他列表按普通列表的方式流出，受它的上限约束，行不带 `id`，每个 `end` 都是 `"resumable": false`。这样的列表必须写明 `limit`：不写会被拒绝，`wow.query.invalid`，代码 `stream-not-resumable`，而不是悄悄停在默认条数。

在第一条记录之后发生的失败，会以一个带 problem 的 `error` 事件结束流。在 Kotlin 里，`stream(query, after)` 遵守同样的规则，每行带它的位置，对不写 `limit` 的不可续读列表同样拒绝。

### `paged` {#paged}

`pagination` 默认为 `{"index": 1, "size": 10}`：`index` 从 1 开始计数，`size` 至多 `max-page-size`（100），`index × size` 至多 `max-page-window`（10000）。`total` 说明怎样计算总数：

- `bounded`（默认）：至多数到 `wow.query.budgets.http.count-limit`（10000）。超出时 `exact` 为 false，`total` 是这个上限，读作“至少”（`10000+`）。
- `exact`：计算每一个匹配项；除非打开 `wow.query.budgets.http.allow-exact-count`，经 HTTP 时会被拒绝。
- `none`：不计数；`total` 为 `null`，`exact` 为 false。

<!-- sample: fragment -->

```json
{ "total": 10000, "exact": false, "list": [{ "aggregateId": "p-1", "...": "..." }] }
```

### `cursor` {#cursor}

游标分页返回 `cursor`（上一页的 `nextCursor`）之后的 `size` 条记录；第一页没有游标。不写 `size` 的一页取 `default-list-size`（100），至多 `max-page-size`（100），与不写 `limit` 的列表一样；没有默认列表大小时取 `max-page-size`。服务端会把记录的唯一键追加到 `sort` 中（在快照模型上是 `tenantId`、`aggregateId`），方向与最后一个排序字段相同，所以顺序是全序的，分页永远不会重复或跳过记录。最后一页的 `nextCursor` 为 `null`。游标是不透明的，属于它的模型和排序：用同样的排序和过滤发送它（换一种排序是 `invalid-cursor`）。无限滚动使用游标；它从不计数。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/cursor.json -->

```json
{
  "kind": "cursor",
  "filter": { "op": "eq", "field": "state.status", "value": "PUBLISHED" },
  "sort": [{ "field": "lastEventTime", "direction": "desc" }],
  "size": 20
}
```

<!-- sample: fragment -->

```json
{ "list": [{ "aggregateId": "o-9", "...": "..." }], "nextCursor": "eyJ…" }
```

### `count` {#count}

`limit` 至少为 1，它限制计数；不写时取 `count-limit`。计数在这个上限处停止时，`exact` 为 false。
<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/count.json -->

```json
{
  "kind": "count",
  "filter": { "op": "eq", "field": "state.status", "value": "PUBLISHED" },
  "limit": 1000
}
```

计数用于一个经过过滤的、有上限的数字；固定的统计，例如每个状态的订单数，属于投影的计数器或数据集。

### `aggregate` {#aggregate}

聚合把匹配项分组，并为每组计算指标。`limit` 是分组的最大数量，不写时为 100（`max-list-size` 更低时以它为限）。同时写明 `sort` 与 `limit` 的查询要的是前 N 名，返回按该顺序排在前面的 `limit` 个分组。其他查询，包括写了 `sort` 而没写 `limit` 的，分组多于上限就会被拒绝，400 `wow.query.too-many-groups`（violation `too-many-groups`，位于 `limit`），而不是不声不响地截断：需要前 N 名就两者都写明，需要全部分组就调大 `limit`。

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/aggregate.json -->

```json
{
  "kind": "aggregate",
  "filter": { "op": "ne", "field": "state.status", "value": "DRAFT" },
  "groupBy": [{ "type": "terms", "field": "state.status", "alias": "status" }],
  "metrics": [
    { "type": "count", "alias": "count" },
    { "type": "numeric", "function": "avg", "expression": { "type": "field", "field": "state.price" }, "alias": "averagePrice" }
  ],
  "sort": [{ "field": "count", "direction": "desc" }]
}
```

<!-- sample: fragment -->

```json
{ "rows": [{ "status": "PUBLISHED", "count": 3, "averagePrice": 7.5 }, { "status": "DELISTED", "count": 1, "averagePrice": 4.0 }] }
```

每一行包含分组别名和指标别名。别名是一个不以 `__wow` 开头的路径段。在 MongoDB 上，指标不能以 `_id` 为别名，那是分组键所在的字段：这样的查询是 `storage-unsupported`；以 `_id` 为别名的分组照常接受。

- **`elements`**：`[{"path": "state.lines", "filter": …}]` 展开一个集合，让分组和指标在它的元素上运行，只取其中的对象：数组里的 `null` 或标量不是元素（至多 5 层）；此后字段相对于最内层的元素，带 `"scope": "root"` 的分组则读取记录的绝对路径。
- **`groupBy`**：`terms`（`field` 或 `expression`，可选的 `missingKey`）、`histogram`（`field` 或 `expression`，`interval`）、`date-histogram`（`field`，`unit`：`year`、`quarter`、`month`、`week`、`day`、`hour`、`minute`、`second`，`timeZone`，`dense`）和 `date-part`（`field`，`part`：`day-of-week`、`day-of-month`、`hour-of-day`、`month-of-year`，`timeZone`，`dense`）；每个都有一个 `alias`。没有分组取值（字段的或表达式的，如除以零）的记录归入 `terms` 或 `histogram` 的 `null` 分组，在每个后端、每条路径上都如此，按指标取前 N 也不例外；`date-histogram` 与 `date-part` 不把它放进任何桶。`dense` 填充空的桶，并要求这个分组是唯一的分组。`date-histogram` 的键是记录所在的本地 `unit` 周期在 `timeZone` 中开始的时刻（毫秒时间戳），按该周期自己的偏移：夏令时回拨重复的那个小时是两个桶，春季跳过的那个小时没有桶；沿它的 `previous` 一步走到前一个桶（带 `period` 时走到上一个周期里同一本地时间所在的桶）。有一个限制：在时区偏移的变化量不是单位整数倍的那一天（历史上以分、秒计的变化，如 Africa/Monrovia 在 1972 年的变化），或变化发生的本地时刻不在单位边界上的那一天（如 Pacific/Chatham 的夏令时在标准时间 02:45 切换），各存储按自己的截断放置那天的 HOUR 与 MINUTE 的桶，可能与这条规则不同。在 ClickHouse 上，1970 年以前的每个这样的日子也是如此，多是时区从地方平太阳时的切换（如 Asia/Shanghai 在 1901-01-01 的切换）。同样在 ClickHouse 上，对整数时间戳列执行 `date-histogram` 或 `date-part` 时，若匹配行落在 UTC 或分组 `timeZone` 的 `1900-01-01` 至 `2299-12-31` 之外，查询会显式失败；在过滤条件中限定该字段范围即可排除越界哨兵值。在 Elasticsearch 上，单值浮点字段与计算表达式会在分组和去重计数前将 `-0.0` 与 `+0.0` 合并为同一个 `0.0` 桶，而多值浮点数组直接读取原生 doc values（保留超过 100 个元素的数组而不触发 Elasticsearch 运行时字段发射上限，数组内的 `-0.0` 与 `+0.0` 不作合并）。
- **`metrics`**：`count`、`numeric`（`function`：`sum`、`avg`、`min`、`max`、`stddev`、`variance`，`expression`）、`distinct-count`（`expression`）、`percentile`（`expression`、`percentile`）、`any`（`field`）、`first` 和 `last`（`field`，`orderBy`：默认为模型的事件时间，快照上为 `lastEventTime`，事件上为 `commitTime`；在 `elements` 内必须写明，否则为 `first-last-requires-order-by`），以及 `derived`（基于其他指标的 `expression`：`metric-ref`、`constant`、`binary`、`total`、`running`、`previous`、`rank`）。对整数字段做普通字段的 `sum`、`min` 或 `max` 时，每个后端都返回整数（64 位内为 `Long`，超出为 `BigInteger`；分组无值时为 `null`；整数形态本身不代表精确计算，例如 Elasticsearch 超过 2^53 仍按双精度舍入）。`previous` 读取前一周期时，把日期字段的范围前移，包括查询自身的 `filter` 和它所读指标的 `filter`（因此指标自身带有范围时，得到的是该指标在前一周期的统计值，而不是前一行显示的值），因此在别处对该日期设条件的查询会被拒绝（`previous-unshiftable`）：这两种过滤条件最外层 `and` 之外、元素的 `filter` 中，或 `element-match` 内；在事件上，指标的 `filter` 中对事件体日期的 `ne` 或 `not-in` 也是如此。在前一周期里没有对应内容的条件，也以同一个错误拒绝，原因有三种。第一，对按天、小时或分钟计数的日期字段，前移后落在两个计数之间的边界，例如按天计数的边界跨过分组 `timeZone` 的夏令时切换：请改用该时区的相对时间过滤，或按没有偏移变化的时区（如 `UTC`）分组。第二，对任何日期字段，两端前移后重合或交叉的范围，例如 3 月 29 日正午到 30 日正午前移一个月；或前移后什么也不再排除的 `or`，例如按天分组时只排除 3 月 28 日的 `or`：请放宽范围。第三，范围或排除条件（只针对该日期的 `ne`、`not-in`、`or` 或 `nor`，在其他情况下与范围一样前移）保留了某个分组，而前移后的过滤完全读不到它在前一周期所比较的内容。按小时分组、止于 3 月 30 日 `06:00`（`< 2026-03-30T06:00:00Z`）、前移一个月时，3 月 29 日 `10:00` 要与 2 月 28 日 `10:00` 比较，后者已超出前移后的终点：请让范围止于某天的起点。按天分组、用 `ne` 排除 3 月 28 日、前移一个月时，29、30、31 日都要与 2 月 28 日比较，而它已被排除：请把与它比较的每一天都排除，或放宽范围、去掉这个排除条件。这里查询的 `filter` 与指标的 `filter` 也会合在一起判断（`elements` 内除外）：两者可能各自都能前移，合起来却什么也不剩。带 `period` 时，止于前一个月所没有的那一天起点的范围，读到那个月的月末，所以 29、30、31 日都与它完整的最后一天比较。带 `period` 时，其他边界移到同一本地时间，没有对应的日子时落在那个月的最后一天；若这样的边界落在一天之内，与前一个月最后一天比较的整天分组也只与该天的这一部分比较，因当天午夜被跳过而写成 `01:00` 的边界也移到 `01:00`，而相对时间过滤移到那一天的起点。不带 `period` 时，边界保持它与所在分组起点的距离；按 `month`、`quarter` 或 `year` 分组时，若前面的分组较短，边界最多移到它的终点，绝不切入下一个分组：前移一个月时，3 月 1 日起、止于 3 月 31 日的范围读取整个 2 月，不读 3 月的任何内容。超出该终点并使某个分组读不到其前一周期对应内容的范围边界，例如 `>=` 3 月 29 日，或 4 月 29 日的 `recent-days`（30 天），以 `previous-unshiftable` 拒绝；用于相等比较或排除、却没有对应日子的值，例如 `ne` 3 月 31 日，也同样拒绝。有两处既不前移也不拒绝：没有任何 `previous` 读取的指标的 `filter`，以及服务附加到查询上的条件。除 `derived` 之外，每个指标都接收一个可选的 `filter`，只统计匹配的部分。`any` 是持有该值的记录中按记录键排第一的那条记录的值，即按键的 `first`，身份在前（快照为聚合 ID、租户；事件流为聚合 ID、租户、版本；数据集为它的身份列，然后是它的租户列（如果有））。`first` 或 `last` 在 `orderBy` 上相等时按同一个键决定，`first` 升序，`last` 降序。键也相等的成员没有约定的顺序，存储可能取其中任何一个：同一条记录的元素、身份在同一租户内重复的数据集的记录，以及没有身份的数据集的每条记录，此时 `any` 由存储自行选取。在 Elasticsearch 上，`elements` 内的 `any` 是多数元素持有的值，相等时保持分片中的顺序：嵌套文档只持有元素自己的字段。
- **`sort`** 指明分组别名和指标别名；没有指明的分组排在它们之后，按升序。对声明了多种类型的字段取 `any`、`first` 或 `last`，其分组按类型排序，与该字段[在列表中的排序](#sort-and-projection)一致。对文本取 `any`、`first` 或 `last`，其分组按代码点排序，与列表排序文本一致，在每个后端、每条路径上都是如此，存储自己取前 N 与核心在稠密填充后取前 N 相同。字段中与其声明类型不同种类的值（如文本字段中的数字），按各后端在列表中读取它的方式读取：PostgreSQL 视之为缺失，因此其 `any`、`first` 和 `last` 跳过它，取最近一条持有该字段类型值的记录，或回答 `null`；内存后端和 MongoDB 回答该值本身，按种类排序；Elasticsearch 回答它的文本。
- **`having`** 保留指标匹配的分组：`condition`（`metric`、`operator`、`value`）、`between`（`metric`、`lower`、`upper`）、`in`（`metric`、`values`）、`is-null`（`metric`、`negated`）、`and` 和 `or`（`operands`）。

能力描述的 `analysis` 说明后端运行其中的哪些。

## 能力描述 {#the-capability-descriptor}

`GET /<context>/<aggregate>/<model>/query` 针对调用方的入口，返回模型接受什么：

<!-- sample: fragment -->

```json
{
  "model": "snapshot",
  "version": "sha256:b3c7…",
  "timeZone": "Z",
  "record": { "identity": "aggregateId", "paging": ["list", "paged", "cursor"], "defaultScope": "active",
              "rootOperators": ["id", "ids", "aggregate-id", "aggregate-ids", "tenant-id", "owner-id", "space-id", "deletion", "expression"],
              "stream": { "resumable": true } },
  "limits": { "maxListSize": 1000, "defaultListSize": 100, "maxPageSize": 100, "maxPageWindow": 10000, "maxFilterNodes": 128, "...": "..." },
  "analysis": { "metrics": ["count", "numeric", "..."], "...": "..." },
  "fields": [
    { "path": "aggregateId", "types": ["string"], "kind": "scalar", "nullable": false, "project": true,
      "filter": { "operators": ["eq", "ne", "gt", "..."] }, "sort": { "paged": true, "cursor": true },
      "aggregate": { "groups": ["terms"], "...": "..." }, "aliases": [] }
  ],
  "elements": [{ "path": "state.lines", "filter": true, "aggregate": true }],
  "dynamic": [
    { "pattern": "state.deliveryDates.{key}", "types": ["string"], "kind": "scalar", "nullable": true, "semantic": { "type": "temporal-date" },
      "filter": { "operators": ["eq", "gt", "..."] }, "sort": { "paged": true, "cursor": false }, "aggregate": { "groups": ["terms", "date-histogram"], "...": "..." } }
  ],
  "constraints": [{ "type": "cursor-unique-sort", "appended": "aggregateId", "fields": ["tenantId", "aggregateId"] }]
}
```

- `fields` 列出每条路径，以及它的值类型、能否为 `null`、它的 `semantic` 语义类型（若有：日期、纪元时间、金额、时长、引用）、它的 `filter` 接受的操作符、它能否在分页和游标中排序，以及它怎样分组和聚合。模型声明了的话，字段还带有它的 `title` 与 `description`：状态属性上的 `@Summary` 与 `@Description`，属性没有声明时取属性类型上的。`elements` 是 `element-match` 或 `elements` 项能到达的集合。
- `dynamic` 列出 map 键的模式，例如状态里的 `Map<String, LocalDate>`。每一项都说明字段项对任意一个键会说明的内容：`nullable`、`semantic`、`filter`、`sort` 和 `aggregate`，所以客户端可以像对待声明过的字段一样展示和查询 `state.deliveryDates.berlin`。只要查询能读取某个模式的值，它就会列出，即使存储对这些值不能过滤、排序和聚合，例如 Elasticsearch 上的 `Map<String, Long>`：它的 `filter.operators` 为空，而 `types` 告诉客户端哪些数字要精确读取。map 属性上的语义注解描述的是它的值：`Map<String, Long>` 上的 `@QueryTemporal` 让每个值都是纪元时间。另外单独声明过的键列在 `fields` 里，并按模式中每个 `{key}` 槽位顺序以排序后的列表写在 `excludedKeys` 中（所有槽位均无排除键时省略）。
- 数组字段上的 `terms` 分组，把一条记录分到它的每个不同元素下，所以 `["a", "b", "a"]` 在 `a` 与 `b` 里各算一次；没有元素的记录（数组为空或不存在）进入 `null` 组。每个能按数组分组的后端都这样做；不能的后端会在该字段的 `aggregate.groups` 里不列出 `terms`，请求它的查询以 `unsupported-capability` 被拒绝。
- `record.rootOperators` 是不指明字段的操作符；组合操作符 `and`、`or` 和 `nor` 在任何地方都适用。
- `version` 是能力描述的摘要。响应把它作为 `ETag` 携带；描述不变时，带 `If-None-Match: "<version>"` 的 `GET` 返回 304，所以客户端可以缓存它，并低成本地再次询问。

## 错误 {#errors}

| 错误码 | 状态 | 何时 |
| --- | --- | --- |
| `wow.query.malformed` | 400 | 请求体无法读成查询：`empty-body`、`body-not-object`、`invalid-json`、`unknown-property`、`duplicate-property`、`unknown-type`（未知的 `op` 或 `type`）、`unknown-value`、`invalid-value`、`invalid-request`（违反了查询类型的规则，例如 `operands` 为空） |
| `wow.query.invalid` | 400 | 模型拒绝了它；每个 violation 指明它违反的规则，例如 `unknown-field`、`unsupported-capability`、`value-mismatch`、`element-scope-required`、`size-out-of-range`、`filter-too-large`、`expensive-operator-disabled`、`invalid-cursor`、`stream-not-resumable`、`storage-unsupported` |
| `wow.query.failed` | 500 | 后端失败 |
| `wow.query.too-many-groups` | 400 | 没有同时写明 `sort` 与 `limit` 的 `aggregate`，得到的分组多于上限（不写 `limit` 时为 100） |
| `wow.query.busy` | 429 | 存储运行的查询已达其上限；查询未运行（`Retry-After`） |
| `wow.storage.unavailable` | 503 | 存储无法连接或未及时应答 |
| `wow.query.timeout` | 504 | 查询运行的时间超过了 `wow.query.budgets.http.timeout`（在 Elasticsearch 上，单次请求也会在存储的 `operation-timeout` 时结束；需要更长查询请同时调高该键与客户端的响应超时）；不会重试 |

problem 的 `violations` 中每个 violation 都有一个 `path`（请求体中的 JSON 路径，例如 `filter.operands`）、一个 `code` 和一个 `message`。
