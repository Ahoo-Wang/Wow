# Reads: state, queries, datasets

Three ways to read, by what the screen needs:

| Need | Client | Route |
| --- | --- | --- |
| One aggregate, now, at a version or a time, or right after a command | `<Aggregate>StateClient` | `GET /{context}/{aggregate}/{id}/state` |
| Many aggregates: filter, sort, page, count, aggregate | `<Aggregate>SnapshotQueryClient` | `POST /{context}/{aggregate}/snapshot/query` |
| An aggregate's history: its commits and their events | `<Aggregate>EventQueryClient` | `POST /{context}/{aggregate}/events/query` |
| A wide or warehouse table the service publishes | `DatasetClient` (`list()`, `listTagged(version?)`, `open(target)`, `dataset(context, name)`; behind a BFF that merges several services, `fromEntry(entry)`, and name the services `list()` answers as `missing`: their datasets may exist) | `GET /wow/dataset`, then its query route |

## State reads

`get(id, { version | at | minVersion }?)` and `find(id, options?)` return `Snapshot<S>` (`find` answers `undefined` for an aggregate that does not exist — 404 `wow.aggregate.not-found` — where `get` and `read` reject; any other 404 still rejects); `read(id, { ifNoneMatch, version | at | minVersion }?)` performs a conditional `ETag` read returning `StateReadResult<S>` (`{ notModified, snapshot, etag }`); `trace(id, options?)` reads the commit trace. For an `idSource: 'owner'` aggregate, generated clients also expose `getOwn`, `findOwn`, `readOwn`, and `traceOwn` (`GET /{context}/{aggregate}/state`). After a command, read with `minVersion: result.version`: the service waits briefly for the aggregate to reach it and answers 409 `wow.query.min-version-not-reached` (with the current version) rather than a stale state. A command sent with `Hop.snapshot()` needs no `minVersion` for the snapshot query either, where those queries read the aggregate's own snapshot store on PostgreSQL or MongoDB. Where they read a copy on another store, wait for `Hop.queryable()` instead; on Elasticsearch a list has the commit after the wait only when the service's store has `refresh: wait-for`. Where they read a replica, no wait covers them: read the state with `minVersion`.

## Queries and the DSL

The body names its operation; the client sets it: `single` (answers `undefined` on 404 `wow.query.not-found` / `wow.aggregate.not-found`), `list`, `paged`, `cursor`, `count`, `aggregate` (`stream` sends `list` as server-sent events). Build bodies with `@ahoo-wang/wow-client/dsl` (the root entry does not export it; `/dsl` alone loads no HTTP code):

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { desc, filter, pagedQuery } from '@ahoo-wang/wow-client/dsl';
import { OrderSnapshotQueryClient } from './generated/index.js';

const orders = new OrderSnapshotQueryClient({ fetcher: new Fetcher({ baseURL: 'https://api.example.com' }) });
const page = await orders.paged(
  pagedQuery({
    filter: filter.and([
      filter.eq('state.status', 'PAID'),
      filter.recentDays('state.paidAt', 7, { timeZone: 'Asia/Shanghai' }),
    ]),
    sort: [desc('state.paidAt')],
    pagination: { index: 1, size: 20 },
  }),
);
```

- **Fields:** a snapshot's state is under `state.` (`state.status`); system fields are at the root (`aggregateId`, `tenantId`, `version`, `ownerId`, `spaceId`, `deleted`, `access`, `firstEventTime`, `lastEventTime`, `operator`, `firstOperator`, `schedules`); `access.<name>` is one of the aggregate's access attributes, typed by the generated `<Aggregate>Access`. A generated client types them (`<Aggregate>StateField`), so a renamed field, or an attribute the aggregate does not declare, is a type error.
- **Events model:** one record per commit (`aggregateId`, `tenantId`, `version`, `commitTime`, `commandId`, `requestId`, `commandType`, `ownerId`, `spaceId`, `access`, `operator`, `events[]` of `{name, revision, body}`); `access` holds the aggregate's current access attributes with its `owner` and `space` (`access.owner`), `null` for a stream not stamped yet. A condition on an event's payload is one `filter.elementMatch('events', …)` holding the event's `name` and the payload condition, so both hold for the same event.
- **Relative time** is resolved by the server, never the browser's clock (`filter.beforeNow`, `afterNow`, `today`, `yesterday`, `thisWeek`, `lastMonth`, `recentDays`, `earlierDays`, `beforeToday`, …: use the one that names the period, `yesterday` for yesterday). Without `timeZone` the server reads calendar days in UTC: pass `timeZone` for the user's day.
- **Projection:** a query written with a literal `projection: { include: ['state.status', 'aggregateId'] }` answers records typed to those paths (`Projected`); built by a factory or with `exclude` only, it answers whole records.
- **Totals:** `paged` counts its total `'bounded'` by default (exact up to the server's limit); the query's `total` (`'exact' | 'bounded' | 'none'`; `pagedQuery({ …, total })`) chooses, and the page's `exact` says whether its `total` is exact: `false` where the answer leaves it out or `null`, or the `total` is `null`. An exact total over HTTP is refused unless the service allows it.
- **Cursor:** `cursor(cursorQuery({ … }))` answers `nextCursor`; pass it back unchanged with the same sort. Prefer it to deep `paged` pages.
- **Aggregation:** `aggregate(aggregation.query({ groupBy: [aggregation.terms('state.status', 'status')], metrics: [aggregation.count('orders')] }))`; `aggregation.query()` admits the whole query against the server's rules where it is built. One that does not name both a `sort` and a `limit` is refused, not cut, when it has more groups than its limit, 100 when it names none (`wow.query.too-many-groups`). The events model has no aggregation over HTTP unless its descriptor says so.
- **Streams:** `stream(query)` reads a list as server-sent events and resumes where the server cut it (`Last-Event-ID`); `streamRows(query)` yields `Positioned<R>` (`{ row, position? }`) for explicit checkpointing; `options.resume` tunes resumption, `false` turns it off. Its `limit` counts every record read. A stream that starts over fails with `wow.query.failed` at a position it recognises: the first, the one it resumed after, or one of the last 10,000.
- **Freshness:** query methods accept `onFreshness?: (freshness: ReadFreshness) => void` in `QueryOptions` (`'current' | 'rebuilding' | 'behind' | 'unknown'`, parsed from `Wow-Freshness` via `parseReadFreshness`; missing or unrecognized values become `'unknown'`). It fires once per successful answer, including `single()` 404 no-match and `describe()` 304. A stream (`stream`, `streamRows`) that resumes fires it again only when the resumed response is worse than the worst so far (`current` < `unknown` < `rebuilding` < `behind`), before that response's rows.

## What the backend admits: the descriptor

`describe(version?)` reads the model's capability descriptor (`GET` on the query route, its `ETag` the version; pass the version held and a 304 answers `{ notModified: true }`): every field with the operators, sorts and aggregation it admits, the limits, and the constraints (`count-requires-filter`, `aggregate-required`, …). Read it before offering a filter the backend refuses: the same query can be fine on MongoDB and refused on PostgreSQL or Elasticsearch.

## Exact numbers in reads

Generated query and state clients read the state's and events' `int64`, `bigint` and `decimal` fields as exact strings (`textNumbers`). Compare and sort them on the server, not after `Number(...)` in the browser. In an aggregation, a `terms` key and an `any`, `first` or `last` metric over such a field are read as the field is; its `min`, `max` or `sum` is a `number` up to ±(2^53 − 1) and its digits past it (type it `number | string`); any other metric is a `number`.

A dataset's client (`DatasetClient.dataset(context, dataset)`, no marks given) reads the dataset's descriptor before its first query and keeps an integer field's value a `number` while `Number.isSafeInteger` holds, its digits as a `string` past ±(2^53 − 1), and a decimal field's value a `number` where a double holds it (every float, a decimal of up to 15 significant digits), its exact text in plain digits with its scale where it does not (`1.50` reads `1.5`), and any field declaring `exactNumber: true` always as exact text: type such a field `number | string`. A `min`, `max` or `sum` of such a field is read the same way (for `exactNumber: true`, a `number` where one holds it). A digit string goes back in a filter as the number it spells. A query whose descriptor cannot be read fails with that answer (`wow.query.failed` for one it cannot use), except where nothing serves the descriptor (a 404 or 405 that names no error code): then integers past 2^53 read as on earlier versions, so a gateway should pass on and permit the `GET` of the query path; pass `{}` as the third argument to read every number as `JSON.parse` does.

## Refusals

A refused query is a `WowProblemError` with `code` `wow.query.invalid`, `wow.query.malformed` or `wow.query.too-many-groups` and `violations`, each with a `code` from `QueryErrorCodes` (`@ahoo-wang/wow-client/dsl`: `UNSUPPORTED_CAPABILITY`, `UNKNOWN_FIELD`, …), a `path` and a `message`; the list only grows, so fall back to `detail`. `wow.query.busy` (429) means back off by `Retry-After`; `wow.query.timeout` (504) a query too heavy for the budget; `wow.query.dataset-unavailable` (409) a dataset being revised, or a model whose stored table the server cannot answer from.
