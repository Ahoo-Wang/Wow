---
title: Read and Query
description: Read an aggregate's state through a generated client, after a command or at a version, query snapshots and event streams with the typed DSL, stream long lists, and query datasets.
---

# Read and Query

Skip hand-building search endpoints and untyped filter objects: every generated aggregate client provides typed state reads (with read-your-own-write `minVersion`), typed snapshot and event-stream queries with compile-time projection narrowing, server-clock relative dates, resumable SSE streaming, and exact 64-bit/decimal precision via `@ahoo-wang/wow-client/dsl`. This page uses the eShop's generated ordering clients ([Generate a Client](./generate)).

<!-- typecheck-generated: examples/eshop/web/src/generated -->

## Read one aggregate

<!-- typecheck-context
import { OrderStateClient } from './generated/ordering/index.js';
declare const orderStates: OrderStateClient;
-->

```ts
const order = await orderStates.get('order-1');
console.log(order.version, order.state.status, order.state.totalAmount);
```

The snapshot holds the state with the aggregate's `aggregateId`, `tenantId` and `version`, its `ownerId` and `spaceId`, its declared `access` attributes, whether it is `deleted`, and its first and last event times and operators. An aggregate that does not exist rejects with 404 `wow.aggregate.not-found`; `find(id, options?)` answers `undefined` for it instead, and still rejects any other 404. `totalAmount` is a `BigDecimal` on the server, so it is a `string` here, with its digits exactly as written.

The options pick another state:

| Option | Reads |
| --- | --- |
| `minVersion` | The latest state at this version or later: read your own write |
| `version` | The state committed at this version |
| `at` | The state as of this instant, an ISO-8601 text or a `Date` |

After a command, read with the version its result names. A snapshot that lags behind is caught up with the log first:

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

A version the aggregate does not reach in time rejects with 409 `wow.query.min-version-not-reached`; the problem's `version` is the current one.

`read` answers with the state's entity tag, `etag`; pass it back as `ifNoneMatch` and an unchanged state answers `{ notModified: true }` without a body. `trace(id, { from, to, limit })` reads the commits in between, each with its events and the state after it, and `next`, the next page's `from` version or `null` at the end: 100 per page by default, at most 1,000.

## Query snapshots

`<Aggregate>SnapshotQueryClient` queries the aggregate's snapshots, at `POST /<context>/<aggregate>/snapshot/query`. A snapshot record holds the state under `state`, beside the system fields (`aggregateId`, `version`, `ownerId`, `access`, `lastEventTime` and the rest), so a filter names `state.status`, not `status`:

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

The field names are typed from the generated `<Aggregate>StateField`, the system fields and the `access.<name>` of each access attribute the aggregate declares (its generated `<Aggregate>Access`), so a misspelt field, or an attribute the aggregate does not declare, does not compile. Each client method runs one kind of query:

| Method | Answers |
| --- | --- |
| `single` | The one record that matches, or `undefined` when none does (the service's 404 `wow.query.not-found` or `wow.aggregate.not-found`); any other 404 rejects |
| `list` | `{ list, limited }`: at most `limit` records (the service's default limit when absent), and whether more records matched |
| `paged` | One page, `{ total, exact, list }`; `pagedQuery`'s `total` says how the total is counted: `'bounded'` (the server's default), `'exact'` or `'none'`. A missing or `null` `exact` in the answer reads as `false`, and a `total` of `null` is never `exact: true` |
| `cursor` | One page and the `nextCursor` of the next, or `null` after the last |
| `count` | `{ count, exact }` |
| `aggregate` | `{ rows }`: the rows of an aggregation, groups and metrics |
| `stream` | The records as server-sent events, one at a time |
| `describe` | The query model's descriptor: the fields, the operators, sorts and aggregations each admits, and the limits |

An aggregation's `terms` key over a field read exactly, and an `any`, `first` or `last` metric over one, are read as the field is. A row's value of a field marked exact is text, while its `min`, `max` or `sum` is a `number` where one holds it and its digits where none does: an integer past ±(2^53 − 1), a decimal a double does not hold. A `min`, `max` or `sum` of a dataset's integer or decimal field is read the same way. Any other metric (a count, an average, a percentile, a metric of an expression) is a `number`. A `having` takes such digits where it takes a number: `aggregation.having.gte('maxId', row.maxId)` sends `'9007199254740993'` as the number it spells, which the service compares with a metric it computes exactly, so a group is kept by the value you read; any other string is refused.

The [Query Language](../reference/query-language) defines each operator, the request of each kind and its answer.

### Projections narrow the result

A query whose `projection.include` lists literal paths answers records with only those paths, and the result's type says so:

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

`record.state.status` does not compile here: it was not included. The narrowing needs the query written in the call, with its paths literal. A query built with `listQuery` or `pagedQuery`, or one with only `exclude`, answers whole records in its type.

### Relative time and time zones

`filter.beforeNow` and `filter.afterNow` compare a field with the server's clock plus an offset, never the browser's. Calendar filters (`today`, `thisWeek`, `lastMonth` and the others) read their days in a time zone: the `timeZone` you pass, else UTC. For the user's own days, pass their zone:

```ts
import { filter } from '@ahoo-wang/wow-client/dsl';

const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
const placedToday = filter.today('firstEventTime', { timeZone });
```

### Long lists

`stream` reads a list as server-sent events, for a list too long to answer in one response. When the service ends the stream to be resumed, when the connection is cut off, or when it fails with a retryable problem, the client resumes after the last record it read (`Last-Event-ID`), so the reader sees each record once. If a server or proxy ignores `Last-Event-ID` and starts over, the client fails the stream with `wow.query.failed` once it recognises a position it has read: the first, the one it resumed after, or one of the last 10,000.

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

An event the client does not know, which a newer service may send, is skipped, whatever its data. A failure the client cannot resume errors the stream with its `WowProblemError`: a stream cut off, or whose connection is lost, past its resumes with `wow.peer.unavailable` (`retry` `new-request`), the network's error its `cause`, as the Kotlin client answers it. A 2xx answer whose `Content-Type` is not `text/event-stream` (such as a gateway returning JSON or HTML, or an intermediary relabelling the stream) is never retried and never read as an empty list: its body is discarded and it fails at once with a non-retryable `wow.query.failed` (502) `WowProblemError`, as the Kotlin client answers it — the stream's `text/event-stream` content type has to reach the client. A stream the service ends without letting it resume (an `end` that is not resumable, or a resumable one after records without positions, which cannot be asked for again) errors with a `TypeError` naming why, as the Kotlin client's `IllegalStateException`. So does a resume answered with a `Retry-After` longer than the longest wait between retries (`resume.maxRetryAfterMs`, 5 seconds by default), as the Kotlin client's resume does: it is not waited out. A stream with a `limit` is complete at the record that reaches it, whatever follows, a cut-off or a lost connection included, as the Kotlin client's is; one cut off before its limit resumes, or fails past its resumes, as any other. Cancelling the reader (`reader.cancel()`, or leaving a `for await` early) or aborting the `signal` stops the stream wherever it is: a wait to resume ends, a request asking again is aborted, and nothing more is sent.

## Query event streams

`<Aggregate>EventQueryClient` runs the same queries over the aggregate's event streams, one record per commit, its events in `events`, typed by the generated `<Aggregate>Event` union. Its `access` holds the aggregate's current access attributes with its `owner` and `space`, so a filter names `access.owner` and `access.space` beside the declared ones; it is `null` for a stream not stamped yet:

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

An older event is answered at its current revision, upgraded the way the service upgrades it ([Event Queries](../guide/event-queries)).

## Query datasets

A dataset is a table a service publishes for analysis ([Publish Datasets](../guide/datasets)). Datasets are registered at run time, so they are not in the Manifest and have no generated client: `DatasetClient` lists those the caller sees and queries one by name:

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

`list()` answers `{ datasets, missing? }`. A [dataset BFF](../data/insights#federated-dataset-bff) merges the listings of several services, and `missing` names those that gave it none: their datasets may exist, so show what is missing rather than presenting the list as whole. Such a listing has no version for `listTagged`. Query an entry of a BFF by `fromEntry(entry)` or `open(entry)`, on the path it lists.

Because datasets are registered at run time and have no Manifest types, `DatasetClient` reads the dataset's live capability descriptor (`GET` on the same path) before its first query to preserve wide integers and high-precision decimals:

- **Integers:** Values within `Number.isSafeInteger` (±(2^53 − 1)) stay `number`; wider values arrive as exact digit `string`s (e.g. `'9007199254740993'`). Type such columns as `number | string` or convert with `BigInt(value)`. Passing a digit string back in a filter serializes it as a JSON number.
- **Decimals:** Values a double represents cleanly stay `number`; wider decimals arrive as exact plain-digit strings preserving scale (e.g. `'1234567890123456.7890'`), and serialize back as numbers in filters. View Engine tables and CSV exports preserve the exact digits.
- **Custom marks & fallback:** Pass explicit `TextNumbers` as the third argument to `datasets.dataset(context, name, marks)` (`{}` disables exact reading; `{ quantity: true }` always reads `quantity` as text). Check `readsNumberExactly(path)` to inspect a field's mode.

<details>
<summary>Descriptor fallback, mixed string/number columns & <code>wideNumbersAsText</code></summary>

A field whose declared types hold both a number and a string is read as `JSON.parse` reads it (values past 2^53 are rounded because a digit string could be either). The client reads the descriptor (`GET` on the same path) before its first query and again whenever you call `describe()`. A query whose descriptor cannot be read fails with that answer instead of silently returning rounded numbers; only when the descriptor route is completely unserved (a 404 or 405 with no error code, such as a gateway forwarding only `POST`) does it fall back to plain JSON parsing—permit `GET` on the dataset path to guarantee exact numbers.

Any read also accepts `wideNumbersAsText` (used by `@ahoo-wang/wow-ai-tools` and untyped readers): every number in the response outside JS `number` precision is returned as its exact digits regardless of schema or descriptor.

</details>

## Observing read freshness

Pass `onFreshness` in `QueryOptions` (or `StreamOptions`) on any `QueryModelClient` method (`list`, `paged`, `cursor`, `single` including 404 no-match, `count`, `aggregate`, `describe` including `304`, `stream`, `streamRows`) to observe the parsed `Wow-Freshness` header (`'current' | 'rebuilding' | 'behind' | 'unknown'`; missing or unrecognized values fail closed to `'unknown'`). Failed queries never call `onFreshness`, and `readAllPages` invokes it once per fetched page in page order. `stream` and `streamRows` call it for the opening response, and again when the stream resumes from a response that is worse than the worst reported so far (`current` < `unknown` < `rebuilding` < `behind`), before that response's rows; one that is no worse is not reported. In `@ahoo-wang/wow-react`, `requestOptions` intentionally omits `onFreshness` so per-render closures do not destabilize hook run identity. For header definitions and browser CORS exposure (`Access-Control-Expose-Headers: Wow-Freshness`), see [HTTP Reference](../reference/http).

## When a query fails

A rejected query rejects with a `WowProblemError`. 400 `wow.query.invalid` lists a violation per rule it broke: its `code` one of `QueryErrorCodes` (from `/dsl`), its `path`, and a `message`. That list only grows, so fall back to the problem's `detail` for a code you do not handle. 429 `wow.query.busy` means the store runs as many queries as it allows: `error.retryAfterMs` says when to try again. Every method takes the request options last, with the `signal` that cancels the query.

## Choose the right layer

| Goal | Use |
| --- | --- |
| Imperative reads (`minVersion`), SSR, Node.js scripts, route loaders or command handlers | `@ahoo-wang/wow-client` (this page) |
| Custom React 19 components where you own the markup and need query state, cursor feeds, SSE streams or dataset discovery | `@ahoo-wang/wow-react` ([React Hooks](./react)) |
| Ready-made configurable tables, charts, kanban boards, workbenches or dashboards | `@ahoo-wang/wow-view-engine` ([View Engine](./view-engine/)) |
| Language-agnostic HTTP/JSON query recipes, analytical aggregations or CLI/IDE AI agent workflows | [Querying Data](../data/querying) & [Ask with an Agent](../data/agents) |
