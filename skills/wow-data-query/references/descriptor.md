# Descriptor and read-only queries

`{base}` is the service root (or the gateway path to it). Confirm every route against the service: its Manifest lists its aggregates and their query models (`GET {base}/wow/manifest` when the service sets `wow.http.manifest.enabled: true`, else the `manifest/baseline.json` it commits), and the descriptor is the authority on what each admits.

| Purpose | Request |
| --- | --- |
| A model's descriptor | `GET {base}/{context}/{aggregate}/{snapshot\|events}/query` (`ETag` = version; `If-None-Match` answers 304 while unchanged) |
| A query | `POST` on the same route, a JSON body with `kind` |
| The datasets the caller sees | `GET {base}/wow/dataset` (optional `?tag=<tag>`; `{datasets: [{name, context, dataset, title, description, path, version, tags}]}`; merged behind a BFF, also `missing: [service]` when some gave no listing: name them, their datasets may exist) |
| A dataset's descriptor and queries | `GET` / `POST {base}{entry.path}` (`{base}/wow/dataset/{context}/{dataset}/query` on a single service; behind a federated BFF `entry.path` carries the upstream prefix) |
| One aggregate's state, at a version or time, and its trace | `GET {base}/{context}/{aggregate}/{id}/state`, `?version=`, `?at=`, `…/state/trace` |

Ask for JSON (`Accept: application/json`) and check response headers (`ETag`, `Wow-Freshness`, `Retry-After`) — a `Wow-Freshness` value other than `current` (`rebuilding`, `behind`, or `unknown`) warns that the snapshot or dataset read model is rebuilding, lagging behind, or of unknown freshness. `list` can stream as server-sent events, which an answer rarely needs. Out of bounds: command routes, `POST {base}/{context}/{aggregate}/wow.snapshot.rebuild-snapshot`, `/wow/ops/…`, anything that writes.

## Reading the descriptor

- `model`, `version`, `timeZone`.
- `fields[]`: `path` and `aliases`; `types`, `kind`, `nullable`, `enum` (never listed for protected fields), `semantic` (time encoding, decimal scale, money); `sensitivity` (`level`, `comparable`, `aggregationFilterable`); `project`; `filter.operators`; `sort.paged`, `sort.cursor`, `sort.indexed`; `aggregate` (`groups`, `functions`, `distinctCount`, `percentile`, `any`, `firstLast`, `missingKey`, `expressionInput`, `inMetricFilter`); `scope` (the element it lives in: filter it only inside an `element-match` on that element); `deprecated` (use the field its message names).
- `elements[]`: collections an `element-match` (`filter`) or an aggregation's `elements` (`aggregate`) reaches; `search` (`modes`, `fields`) where a `search` inside an `element-match` on it may name those fields.
- `dynamic[]`: fields under the keys of a map, written with `{key}` in place of the key (`state.labels.{key}`), carrying `sensitivity` (`level`, `comparable`, `aggregationFilterable`) when the map or its values are marked `@Sensitive`.
- `record`: `identity`, `paging` (`list`, `paged`, `cursor`), `defaultScope`, `rootOperators` (operators that name no field: `id`, `aggregate-id`, `tenant-id`, `owner-id`, `space-id`, `deletion`, …), `search` (`modes`: those of a `search` that names no field; `fields`: the record's fields a `search` may name; absent where the model offers none), `stream` (`resumable`: whether a streamed `list` resumes).
- `limits`: list, page, page window, filter nodes and values, sort fields, aggregation limits. They win over anything remembered.
- `analysis`: metric kinds, `approximate`, `expressions`, `having`, `sort`, `dense`, `dateUnits`, `dateParts`, `dateDiffUnits`, `windows`, `rounding` (optional list of `{arithmetic, functions, fields}` naming aggregations and computed analyses run in `double` or `decimal128`: backend-rounded plain-field metrics `sum`/`avg`/`min`/`max`, per-field `stddev`/`variance`/`percentile`, and model-level `expression`/`derived` with `fields: []`; their `having` comparisons run in the same arithmetic).
- `metrics[]` (datasets): predefined semantic KPIs (`{name, metric, title?, description?}`) authored with the dataset.
- `access`: `{scoped, maskedColumns?}` — whether row-level access policies or masked dataset columns narrow what this caller sees.
- `constraints[]`: `cursor-unique-sort`, `count-requires-filter` (a count or paged total must not match everything), `aggregate-required` (an `events` query must name the aggregate), `starts-with-requires-prefix`, `nor-refused` (a root, element, or metric filter must not use `nor`), `sort-starts-indexed` (the first written sort key of `single`, `list`, `paged`, `cursor`, or streamed `list` must not have `sort.indexed: false`; an unindexed field may still follow another leading key, so `sort.paged` and `sort.cursor` stay `true`), `parallel-array-sort`, `null-or-empty-as-missing`, `array-equality`, `overlong-keyword-skipped` (fields whose index skips strings past its keyword length limit), `computed-overflow-omitted` (computed expression values past a double's range are omitted as no value).

## Fields by model

- **snapshot:** system fields at the root (`tenantId`, `aggregateId`, `version`, `ownerId`, `spaceId`, `deleted`, `access`, `firstEventTime`, `lastEventTime`, `operator`, `firstOperator`, `schedules`), the state under `state.` (`state.status`); `access.<name>` is one of the access attributes the aggregate declares, typed as its Manifest says.
- **events:** `aggregateId`, `tenantId`, `version`, `commitTime`, `commandId`, `requestId`, `commandType`, `ownerId`, `spaceId`, `access` (the aggregate's current access attributes, `access.owner` and `access.space` among them; `null` for a stream not stamped yet), `operator`, and `events[]` of `{name, revision, body}`; event names are `<context>.<aggregate>.<Name>`.
- **dataset:** columns at the root, no `state.` prefix, no event elements; `record.identity` is empty (`""`) when the dataset has none, and `paging` then has no `cursor`.

## Request shapes

| `kind` | Properties | Response |
| --- | --- | --- |
| `single` | `filter`, `projection`, `sort` | The first record; 404 `wow.query.not-found` when none |
| `list` | `filter`, `projection`, `sort`, `limit` | `{list, limited}` (`limited: true` when more records matched than were returned) |
| `paged` | `filter`, `projection`, `sort`, `pagination` `{index (from 1), size}`, `total` (`bounded` default, `exact` usually refused over HTTP, `none`) | `{total, exact, list}` |
| `cursor` | `filter`, `projection`, `sort`, `size`, `cursor` | `{list, nextCursor}` |
| `count` | `filter`, `limit` | `{count, exact}` |
| `aggregate` | `filter`, `elements`, `groupBy`, `metrics`, `sort`, `limit`, `having` | `{rows}` (one row per group, keyed by the aliases) |

A property a kind does not have is refused (`unknown-property`): send only its own. `filter` is required except in `aggregate`; `{"op": "match-all"}` matches everything. A count stops at its `limit` (or the server's count limit): `exact: false` means "at least".

**Filters** are `{"op", "field", …}`: `value` (`eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `contains`, `starts-with`, …), `values` (`in`, `not-in`, `contains-all`), `lowerBound`/`upperBound` (`between`), presence (`is-null`, `is-not-null`, `exists`, `not-exists`), `element-match` with a `predicate` relative to the element, combinators `and`, `or`, `nor` with `operands`; `search` (`query`, `fields`, `mode` `terms` (default) or `phrase`), a full-text match only where `record.search` (or an element's `search`) offers it: without `fields` it searches what the backend searches the record by (on Elasticsearch the fields `record.search.fields` lists, on MongoDB its text index), and a field it does not list is `unsupported-capability`. Relative time: `period` (`unit`: `day`/`week`/`month`/`year`, `offset`: integer in `-1000..1000`, default `0`), `recent-days` (`days`), `earlier-days`, `before-today` (`time`), `before-now`/`after-now` (`offset`, ISO-8601), each with an optional `timeZone` (UTC when absent); the server writes the bounds as the field keeps time, so a filter names neither the field's epoch unit nor its date pattern.

**Aggregation:** `groupBy` `terms`, `histogram`, `date-histogram` (`unit`, `timeZone`, `dense`), `date-part`; `metrics` `count`, `numeric` (`function`, `expression`), `distinct-count`, `percentile`, `any`, `first`, `last`, `derived`; each metric but `derived` takes its own `filter`. `sort` names aliases; `having` is its own tree (`condition`, `between`, `in`, `is-null`, `and`, `or`). `limit` is the most groups, 100 when left out: name it with a `sort` for a top-N, any other query with more groups is refused. A `date-histogram` key is the bucket's start in epoch milliseconds in its `timeZone`.

```json
{"kind": "aggregate",
 "filter": {"op": "and", "operands": [
   {"op": "eq", "field": "state.status", "value": "PAID"},
   {"op": "recent-days", "field": "state.paidAt", "days": 7, "timeZone": "Asia/Shanghai"}]},
 "groupBy": [{"type": "date-histogram", "field": "state.paidAt", "alias": "day", "unit": "day", "timeZone": "Asia/Shanghai"}],
 "metrics": [{"type": "count", "alias": "orders"},
             {"type": "numeric", "function": "sum", "expression": {"type": "field", "field": "state.amount"}, "alias": "revenue"}],
 "sort": [{"field": "day", "direction": "asc"}],
 "limit": 31}
```

**Windows** (only the functions `analysis.windows` lists) are nodes of a `derived` metric's `expression` over an earlier metric's alias: `total` (`within`: a share), `running` (`order`, `frame`, `function`: a running total or moving average), `previous` (`along` a `date-histogram` alias, `shift` or `period`: the previous period; it moves the range of that date back in the root `filter` and in the metric's own, so a range on it in an element's `filter` or an `element-match`, or inside an `or`, is refused), `rank` (`within`, `direction`; top N per group is `having` on it). The server computes them over every group before `having` and `limit`, which a hand computation over cut rows cannot.

**Events payload conditions** keep the name and the payload in one element predicate:

```json
{"kind": "count",
 "filter": {"op": "and", "operands": [
   {"op": "aggregate-id", "value": "order-42"},
   {"op": "element-match", "field": "events", "predicate": {"op": "and", "operands": [
     {"op": "eq", "field": "name", "value": "sales.order.OrderPaid"},
     {"op": "gt", "field": "body.amount", "value": 1000}]}}]}}
```

A `count` of the events model counts commits; counting events needs an aggregation that expands `"elements": [{"path": "events"}]`, where the descriptor's `analysis` and the field's `aggregate` allow it. Only payload fields declared by events still at revision 1 keep filter/group capabilities; a body path declared by an event past revision 1 has its capabilities stripped, so conditions on it are refused with `400 wow.query.invalid` (`unsupported-capability`). Without the aggregate named, an `events` query may be refused (`aggregate-required`, or `storage-unsupported` on `aggregateId`).

## Problems

A refusal is `application/problem+json` with `code`, `status`, `detail` and `violations[{code, path, message}]`:

| `code` | Status | Means | Do |
| --- | --- | --- | --- |
| `wow.query.malformed` | 400 | The body does not read as a query (`unknown-property`, `invalid-value`, `unknown-type`, `invalid-json`, …) | Fix the shape |
| `wow.query.invalid` | 400 | The model refuses it (`unknown-field`, `unsupported-capability`, `value-mismatch`, `element-scope-required`, `protected-comparison`, `protected-aggregation`, `size-out-of-range`, `filter-too-large`, `expensive-operator-disabled`, `count-requires-filter`, `invalid-cursor`, `storage-unsupported`, `model-search-unsupported` (a `search` without `fields` where the model offers none), …) | Fix within the descriptor; never work around protection |
| `wow.query.not-found` | 404 | A `single` matched nothing | Answer "none" |
| `wow.query.dataset-not-found` | 404 | No such dataset for this caller | Re-read `GET /wow/dataset` |
| `wow.query.dataset-unavailable` | 409 | The dataset is being revised | Try later, or answer from another source and say so; escalate persistent 409s to `wow-operate` |
| `wow.query.busy` | 429 | The store's query bulkhead is full | Wait `Retry-After`, then retry once; escalate sustained 429s to `wow-operate` |
| `wow.query.timeout` | 504 | Too heavy for the budget | Narrow the filter or the period |
| `wow.query.too-many-groups` | 400 | An aggregation that does not name both a `sort` and a `limit` has more groups than its limit, 100 when it names none | Name both for a top-N, or raise `limit` |
| `wow.query.out-of-range` | 400 | A computed value went beyond a double's range on this backend (PostgreSQL); the others answer it as no value | Narrow the operands, or compute from stored fields |
| `wow.storage.unavailable` | 503 | The store could not be reached | Wait `Retry-After`, then retry |
| `wow.auth.unauthenticated` / `wow.auth.forbidden` | 401 / 403 | Credentials missing, or the caller may not read this (another tenant, a `Wow-Scope` it may not use) | Stop and tell the user |
| `wow.query.failed` | 500 | The backend failed | A diagnosis for `wow-develop`; do not change the query, unless the message asks for fewer records: then a smaller `size` |
