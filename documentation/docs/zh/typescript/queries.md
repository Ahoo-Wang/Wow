---
title: 读取与查询
description: 通过生成的客户端读取聚合的状态（在命令之后或某个版本上），用类型化的 DSL 查询快照和事件流，流式读取长列表，以及查询数据集。
---

# 读取与查询

无需手写查询接口或无类型的过滤对象：每个生成的聚合客户端都自带强类型状态读取（支持 `minVersion` 写后即查）、带编译期投影收窄的快照与事件流查询、服务端时钟相对时间、可断点续传的 SSE 流式列表，以及经 `@ahoo-wang/wow-client/dsl` 提供的 64 位整数与高精度小数精确读写。本页基于 eShop 生成的 ordering 客户端（[生成客户端](./generate)）。

<!-- typecheck-generated: examples/eshop/web/src/generated -->

## 读取一个聚合 {#read-one-aggregate}

<!-- typecheck-context
import { OrderStateClient } from './generated/ordering/index.js';
declare const orderStates: OrderStateClient;
-->

```ts
const order = await orderStates.get('order-1');
console.log(order.version, order.state.status, order.state.totalAmount);
```

快照包含状态，以及聚合的 `aggregateId`、`tenantId` 和 `version`，它的 `ownerId` 与 `spaceId`、声明的访问属性 `access`、是否 `deleted`，以及首末事件的时间与操作人。不存在的聚合以 404 `wow.aggregate.not-found` reject；`find(id, options?)` 则对它回答 `undefined`，其他 404 仍然 reject。`totalAmount` 在服务端是 `BigDecimal`，所以在这里是 `string`，数字与写入时完全相同。

选项可以选择另一个状态：

| 选项 | 读取 |
| --- | --- |
| `minVersion` | 这个版本或更新的最新状态：写后即可查 |
| `version` | 在这个版本提交的状态 |
| `at` | 截至这个时刻的状态，ISO-8601 文本或 `Date` |

命令之后，用它的结果给出的版本读取。落后的快照会先用日志追上来：

<!-- typecheck-context
import { OrderCommandClient, OrderStateClient } from './generated/ordering/index.js';
declare const orders: OrderCommandClient;
declare const orderStates: OrderStateClient;
-->

```ts
const placed = await orders.submitOrder({
  items: [{ productId: 'p-1', quantity: 1, unitPrice: '19.90' }],
});
const order = await orderStates.get(placed.ref.id, {
  minVersion: placed.version ?? 1,
});
```

聚合没有及时达到的版本，以 409 `wow.query.min-version-not-reached` reject；problem 的 `version` 是当前的版本。

`read` 以状态的实体标签 `etag` 回答；把它作为 `ifNoneMatch` 传回去，没有变化的状态会回答不带内容的 `{ notModified: true }`。`trace(id, { from, to, limit })` 读取其间的提交，每次提交带着它的事件和之后的状态，以及下一页的 `from` 版本 `next`（到达末尾时为 `null`）：默认每页 100 次，最多 1,000 次。

## 查询快照 {#query-snapshots}

`<Aggregate>SnapshotQueryClient` 在 `POST /<context>/<aggregate>/snapshot/query` 上查询聚合的快照。快照记录把状态放在 `state` 下，旁边是系统字段（`aggregateId`、`version`、`ownerId`、`access`、`lastEventTime` 等），所以过滤要指明 `state.status`，而不是 `status`：

<!-- typecheck-context
import { OrderSnapshotQueryClient } from './generated/ordering/index.js';
declare const orderQueries: OrderSnapshotQueryClient;
-->

```ts
import { desc, filter, pagedQuery } from '@ahoo-wang/wow-client/dsl';

const page = await orderQueries.paged(
  pagedQuery({
    filter: filter.and([
      filter.isIn('state.status', ['PAID', 'SHIPPED']),
      filter.afterNow('lastEventTime', '-P7D'),
    ]),
    sort: [desc('lastEventTime')],
    pagination: { index: 1, size: 20 },
  }),
);
console.log(page.total, page.list.map(record => record.state.status));
```

字段名的类型来自生成的 `<Aggregate>StateField`、系统字段，以及聚合声明的每个访问属性的 `access.<name>`（生成的 `<Aggregate>Access`），所以拼错的字段、聚合没有声明的属性都无法编译。客户端的每个方法运行一种查询：

| 方法 | 返回 |
| --- | --- |
| `single` | 唯一匹配的那条记录；没有匹配时为 `undefined`（服务端的 404 `wow.query.not-found` 或 `wow.aggregate.not-found`）；其他 404 仍会 reject |
| `list` | `{ list, limited }`：至多 `limit` 条记录（没有时取服务的默认上限），以及是否还有更多匹配 |
| `paged` | 一页，`{ total, exact, list }`；`pagedQuery` 的 `total` 决定总数怎么计：`'bounded'`（服务端的默认）、`'exact'` 或 `'none'`。回答中缺失或为 `null` 的 `exact` 读作 `false`，而 `total` 为 `null` 时绝不会是 `exact: true` |
| `cursor` | 一页，以及下一页的 `nextCursor`，最后一页之后为 `null` |
| `count` | `{ count, exact }` |
| `aggregate` | `{ rows }`：聚合的行（分组和指标） |
| `stream` | 以服务端推送事件逐条返回记录 |
| `describe` | 查询模型的描述符：字段、每个字段接受的操作符、排序和聚合，以及上限 |

聚合查询中以精确读取的字段分组的 `terms` 键，以及对这类字段取 `any`、`first` 或 `last` 的指标值，与该字段的读法相同。标记为精确的字段，其行中的值是文本，而它的 `min`、`max` 或 `sum` 在 `number` 装得下时是 `number`，装不下时为其数字文本：超出 ±(2^53 − 1) 的整数，或 double 装不下的小数。数据集整数或小数字段的 `min`、`max` 或 `sum` 读法相同。其他指标（计数、平均值、百分位数、表达式上的指标）是 `number`。`having` 在接受数字的地方也接受这样的数字文本：`aggregation.having.gte('maxId', row.maxId)` 把 `'9007199254740993'` 按它所写的数字发送，服务把它与精确计算的指标比较，于是按读到的值保留分组；其他字符串会被拒绝。

每个操作符、每种请求及其回答的定义，见[查询语言](../reference/query-language)。

### 投影收窄结果 {#projections-narrow-the-result}

`projection.include` 列出字面路径的查询，返回只带这些路径的记录，结果的类型也会这样说明：

<!-- typecheck-context
import { OrderSnapshotQueryClient } from './generated/ordering/index.js';
declare const orderQueries: OrderSnapshotQueryClient;
-->

```ts
import { filter } from '@ahoo-wang/wow-client/dsl';

const statuses = await orderQueries.list({
  filter: filter.eq('state.status', 'PAID'),
  projection: { include: ['aggregateId', 'state.totalAmount'] },
  limit: 50,
});
for (const record of statuses.list) console.log(record.aggregateId, record.state.totalAmount);
```

这里 `record.state.status` 无法编译：它没有被包含。收窄要求查询写在调用中，并且路径是字面量。用 `listQuery` 或 `pagedQuery` 构建的查询，或只有 `exclude` 的查询，在类型上返回完整的记录。

### 相对时间与时区 {#relative-time-and-time-zones}

`filter.beforeNow` 和 `filter.afterNow` 把字段与服务器时钟加上一个偏移量比较，从不使用浏览器的时钟。日历过滤（`today`、`thisWeek`、`lastMonth` 等）在某个时区中读取它们的日期：你传入的 `timeZone`，否则是 UTC。要按用户自己的日期，就传入用户的时区：

```ts
import { filter } from '@ahoo-wang/wow-client/dsl';

const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
const placedToday = filter.today('firstEventTime', { timeZone });
```

### 长列表 {#long-lists}

`stream` 以服务端推送事件读取列表，用于长到无法在一次响应中返回的列表。当服务为了让它续读而结束流、连接被切断，或者以可重试的 problem 失败时，客户端会从它读到的最后一条记录之后续读（`Last-Event-ID`），所以读者对每条记录只看到一次。如果服务端或代理忽略 `Last-Event-ID` 而从头重发，客户端一认出读过的位置，就让流以 `wow.query.failed` 失败：它认得首行、续读起点和最近 10,000 行的位置。

<!-- typecheck-context
import { OrderSnapshotQueryClient } from './generated/ordering/index.js';
declare const orderQueries: OrderSnapshotQueryClient;
-->

```ts
import { filter, listQuery } from '@ahoo-wang/wow-client/dsl';

const stream = await orderQueries.stream(
  listQuery({ filter: filter.eq('state.status', 'SHIPPED'), limit: 10_000 }),
);
const reader = stream.getReader();
for (;;) {
  const { value, done } = await reader.read();
  if (done) break;
  console.log(value.aggregateId);
}
```

客户端不认识的事件（较新的服务可能发送）被跳过，不论它的数据是什么。客户端无法续读的失败，会以它的 `WowProblemError` 让流出错：被截断或连接丢失、续读次数用尽的流，以 `wow.peer.unavailable`（`retry` 为 `new-request`）出错，网络的错误是它的 `cause`，与 Kotlin 客户端的应答一样。`Content-Type` 不是 `text/event-stream` 的 2xx 回答（例如网关返回了 JSON 或 HTML，或中间层改写了内容类型）不会重试也不会被读成空列表：客户端丢弃其正文并立即以不可重试的 `wow.query.failed`（502）`WowProblemError` 失败，与 Kotlin 客户端一致——流的 `text/event-stream` 内容类型必须到达客户端。服务结束而不允许续读的流（不可续读的 `end`，或出现在没有位置的记录之后、因而无法再请求的可续读 `end`）以说明原因的 `TypeError` 出错，与 Kotlin 客户端的 `IllegalStateException` 一样。续读得到的 `Retry-After` 长于两次重试之间最长的等待（`resume.maxRetryAfterMs`，默认 5 秒）时也是如此，与 Kotlin 客户端的续读一样：不会等它过去。带 `limit` 的流在读到达到它的那条记录时即告完成，不论其后是什么，截断或连接丢失也一样，与 Kotlin 客户端的流一样；在达到 `limit` 之前被截断的流照常续读，续读次数用尽时照常出错。取消读取方（`reader.cancel()`，或提前离开 `for await`）或中止 `signal`，都会让流在任何阶段停下：等待续读的退避结束，正在续读的请求被中止，不再发出任何请求。

## 查询事件流 {#query-event-streams}

`<Aggregate>EventQueryClient` 对聚合的事件流运行同样的查询，每次提交一条记录，它的事件在 `events` 中，类型是生成的 `<Aggregate>Event` 联合类型。它的 `access` 含聚合当前的访问属性以及 `owner` 与 `space`，所以过滤条件除了声明的属性，还可以写 `access.owner` 与 `access.space`；尚未盖章的流为 `null`：

<!-- typecheck-context
import { OrderEventQueryClient } from './generated/ordering/index.js';
declare const orderEvents: OrderEventQueryClient;
-->

```ts
import { asc, filter, listQuery } from '@ahoo-wang/wow-client/dsl';

const commits = await orderEvents.list(
  listQuery({
    filter: filter.eq('aggregateId', 'order-1'),
    sort: [asc('version')],
  }),
);
for (const commit of commits.list)
  for (const event of commit.events) console.log(commit.version, event.name);
```

较旧的事件按它当前的修订号回答，以服务升级它的方式升级（[查询事件流](../guide/event-queries)）。

## 查询数据集 {#query-datasets}

数据集是服务为分析而发布的表（[从服务发布数据集](../guide/datasets)）。数据集在运行时注册，所以不在 Manifest 中，也没有生成的客户端：`DatasetClient` 列出调用方能看到的数据集，并按名字查询其中一个：

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { DatasetClient } from '@ahoo-wang/wow-client';
import { filter } from '@ahoo-wang/wow-client/dsl';

const datasets = new DatasetClient({
  fetcher: new Fetcher({ baseURL: 'https://ordering.example.com' }),
});
const sales = datasets.dataset<{ status: string; totalAmount: number }>(
  'eshop-ordering',
  'sales',
);
const rows = await sales.list({ filter: filter.matchAll(), limit: 100 });
console.log(rows.list.length, rows.limited);
```

`list()` 返回 `{ datasets, missing? }`。[联邦数据集 BFF](../data/insights#federated-dataset-bff) 将多个服务的目录合并为一份，`missing` 列出未能应答的服务，以便界面提示目录不完整而非误以为数据集不存在。此类目录不含可用于 `listTagged` 的版本。查询 BFF 返回的条目时，请调用 `fromEntry(entry)` 或 `open(entry)` 沿其返回的路径请求。

数据集在运行时注册、不在 Manifest 中，因此 `DatasetClient` 会在首次查询前读取同一路径的实时能力描述符（`GET`），自动保护大整数与高精度小数：

- **整数：** `Number.isSafeInteger` 范围内（±(2^53 − 1)）保持为 `number`；超出部分读成精确数字字符串（如 `'9007199254740993'`）。这类列可按 `number | string` 读取，或用 `BigInt(value)` 处理；把数字字符串放回过滤条件时会自动按 JSON 数字发送。
- **小数：** 双精度能准确表示的保持 `number`；超精度小数读成保留标度的普通数字字符串（如 `'1234567890123456.7890'`），放回过滤条件时同样按数字发送，视图引擎的表格与 CSV 导出会完整保留每一位。
- **自定义标记：** 可向 `datasets.dataset(context, name, marks)` 传入第三个参数覆盖默认策略（`{}` 按 `JSON.parse` 解析，`{ quantity: true }` 始终将 `quantity` 读为文本），或调用 `readsNumberExactly(path)` 检查字段读取模式。

<details>
<summary>描述符降级规则、数字/字符串联合列与 <code>wideNumbersAsText</code></summary>

若字段声明的类型同时包含数字和字符串，客户端按普通 `JSON.parse` 读取（超过 2^53 的整数会被舍入，因为数字字符串无法区分两种类型）。客户端在首次查询前及每次调用 `describe()` 时读取同一路径的 `GET` 描述符；读取失败时直接报错而非静默返回舍入数字，仅当描述符路由完全未暴露（不带错误码的 404/405，例如网关只转发了 `POST`）时退回普通解析——放行同一路径的 `GET` 即可启用精确读取。

任何读取操作还支持传入 `wideNumbersAsText`（供 `@ahoo-wang/wow-ai-tools` 等无类型调用方使用）：无论 Schema 或描述符是否声明，响应中所有超出 JS `number` 精度的数值都会原样返回为精确数字文本。

</details>

## 观测读取新鲜度 {#observing-read-freshness}

在 `QueryModelClient` 任意查询方法（`list`、`paged`、`cursor`、含 404 无匹配的 `single`、`count`、`aggregate`、含 `304` 的 `describe`、`stream`、`streamRows`）的 `QueryOptions`（或 `StreamOptions`）中传入 `onFreshness`，即可观测解析后的 `Wow-Freshness` 响应头（`'current' | 'rebuilding' | 'behind' | 'unknown'`；缺失或未知值一律按安全默认回落为 `'unknown'`）。查询失败不会触发 `onFreshness`；`readAllPages` 会按页序每页回调一次。`stream` 与 `streamRows` 对首个响应回调一次；流续读时，只有续读响应比此前报告过的最差状态更差（`current` < `unknown` < `rebuilding` < `behind`），才会在该响应的行之前再次回调，没有变差则不报告。`@ahoo-wang/wow-react` 的 `requestOptions` 刻意排除了 `onFreshness`，避免每次渲染的新回调破坏 Hook 的请求身份稳定性。关于响应头定义及浏览器跨域暴露（`Access-Control-Expose-Headers: Wow-Freshness`），见 [HTTP 参考](../reference/http)。

## 查询失败时 {#when-a-query-fails}

被拒绝的查询以 `WowProblemError` reject。400 `wow.query.invalid` 为它违反的每条规则列出一个 violation：它的 `code` 是 `QueryErrorCodes`（来自 `/dsl`）之一，以及它的 `path` 和一个 `message`。这份列表只会增加，所以对你不处理的错误码，退回到 problem 的 `detail`。429 `wow.query.busy` 表示存储正在运行它所允许的最多查询：`error.retryAfterMs` 说明何时再试。每个方法的最后一个参数都是请求选项，其中的 `signal` 用于取消查询。

## 选择合适的读取与查询层 {#choose-the-right-layer}

| 场景 | 选用 |
| --- | --- |
| 命令式状态读取（`minVersion` 写后即查）、SSR、Node.js 脚本、路由加载器或事件回调 | `@ahoo-wang/wow-client`（本页） |
| 自行编写界面的 React 19 组件，管理查询生命周期、游标翻页、SSE 流或数据集目录发现 | `@ahoo-wang/wow-react`（[React Hooks](./react)） |
| 开箱即用的可配置表格、图表、看板、数据工作台或仪表盘 | `@ahoo-wang/wow-view-engine`（[视图引擎](./view-engine/)） |
| 跨语言通用 HTTP/JSON 查询范式、多维聚合分析或 CLI/IDE AI Agent 问答 | [查询数据](../data/querying)与[让 Agent 回答](../data/agents) |
