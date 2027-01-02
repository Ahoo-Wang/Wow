---
title: Query Language
description: The JSON query language of the snapshot, events and dataset models, its fields, filters, sort and projection, the query kinds and their answers, the capability descriptor and the errors.
outline: deep
---

# Query Language

Every query model of a service, the snapshots and the events of each aggregate type and each dataset, takes the same JSON query at `POST …/query`. This page is the language's reference. The examples query the eShop catalog's products, and each one runs against the catalog service in its tests. [Query Snapshots](../guide/queries) shows how to use it from Kotlin and over HTTP.

## A request

A body is one JSON object: `kind` names the operation, the other properties are the query of that kind.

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

A property the kind does not have is 400 `wow.query.malformed` with the violation code `unknown-property`, and a property given more than once in one object is `duplicate-property`, never read as its last value; a body without `kind` or with another value is `invalid-value` or `unknown-value`.

Every word the protocol defines is lowercase kebab-case: `kind`, `op`, `type`, `direction`, `total`, `mode`, `unit` and the other enumerated properties, the error and violation codes, and the descriptor's values (`"not-in"`, `"date-histogram"`, `"unknown-field"`, `"snapshot"`). Only that spelling is read: `"NOT_IN"` is `unknown-type`. A custom query model or value type a backend registers follows the same rule, and one that does not is refused when the service starts, with the lowercase spelling in the message. Two kinds of value keep their own spelling, because the protocol does not define them: your domain's values (`"PUBLISHED"` below is the product's status), and zone ids and ISO-8601 durations (`Asia/Shanghai`, `PT30M`). A time unit in the descriptor is a JDK `TimeUnit` name in lowercase (`"milliseconds"`).

## Across tenants

A query reads the caller's tenant. A caller with `crossScope` may read other tenants on a query route by naming them in `Wow-Scope`: `tenant=*` for every tenant, or an inner list, `tenant=("t1" "t2")`. Named alone, they read in the caller's own owner and space; an operator that reads every owner names none, `tenant=*, owner=?0, space=?0` ([Wow-Scope](./http#wow-scope)). This is off until `wow.query.allow-cross-tenant` is on, and while it is off such a query is 403 `wow.auth.forbidden`.

- An aggregate type whose tenant is fixed is still read in that tenant alone. A list that leaves it out is 400 `wow.query.malformed`.
- Every cross-tenant query is logged at INFO on `me.ahoo.wow.query.CrossTenantAudit`, whether or not a query observer audits.
- Commands and state reads never cross tenants: a `tenant` of `*` or a list is 400 there.
- In process, trusted code reads every tenant through `NodeQueryApi.trusted()`, the read API of the node it runs on: a job, a projection's rebuild, a route of the service's own. A caller's reads go through `QueryApi.of(caller)` (its own tenant and scope) or `QueryApi.of(caller, target)` (naming another scope, admitted by the read side's scope rules in process and sent as `Wow-Scope` in user mode or in `Wow-Call`'s root in service mode over HTTP); a client's `QueryApi`, the one a `WowClient` gives for another service, has only `of`, because a peer reads for a caller and is never trusted. Trusted snapshot queries read a state by its ref (`state(ref)`), since no tenant pins them; a caller's queries also read it by its aggregate id.

## Field paths

A field is named by its logical path, a JSON string of segments joined by `.`: `state.address.city`. A segment starts with a letter or `_` (optionally preceded by `@` for a polymorphic type id, such as `state.value.@type`, which no generated query constant is made for) and holds letters, digits, `_` and `-`; a segment after the first may also be an array index (`state.lines.0`, likewise with no generated constant).

The snapshot model's records hold the system fields and the state under `state`:

| Field | Type | Holds |
| --- | --- | --- |
| `tenantId` | string | The aggregate's tenant |
| `aggregateId` | string | The aggregate's id, unique within its tenant; the record's identity |
| `version` | integer | The number of its events |
| `ownerId`, `spaceId` | string or `null` | Its owner and space |
| `deleted` | boolean | Whether it is deleted |
| `access` | object | Its declared access attributes; `access.<name>` names one, typed as the Manifest declares it |
| `firstEventTime`, `lastEventTime` | integer | Its first and last event time, epoch milliseconds |
| `operator`, `firstOperator` | object or `null` | Who sent the last command and the first: `{id, tenantId, actedElsewhere}`; `null` for an anonymous caller. Filter on `operator.id` |
| `schedules` | object | The schedules it keeps, each rule by its key: `type` (`at`, `after` or `cron`) with `epochMillis`, `millis`, or `expression`, `timeZone` and `misfire`; `schedules.<key>` names one, `schedules.<key>.millis` a part of it |
| `state.*` | as the state schema says | The state, as the completed Manifest fragment's state schema describes it |

A path the model does not know is 400 `wow.query.invalid`, `unknown-field`. The fields of a collection's elements are named only inside an `element-match` of that collection, relative to an element (`element-scope-required` otherwise). The [capability descriptor](#the-capability-descriptor) lists every path with the operators, sorts and aggregations it takes. A field's `aliases`, which the descriptor lists, are other paths a query may name it by, such as its name before a rename; they are input only: a response holds every field under its canonical `path`.

A schedule is filtered and sorted by a part of its rule, such as `schedules.pay.epochMillis`, on every snapshot store, from the first record that keeps the key on; a record without the key has no value there. A path splits at its dots, so a schedule whose key holds one is read back but no path names it. Elasticsearch runs no aggregation and no expression over `schedules`: a group, a metric or an expression over one is refused (`unsupported-capability`), and so is a `first` or a `last` whose `orderBy` names one (`storage-unsupported`).

The `events` model holds one record per committed stream: `aggregateId`, `tenantId`, `version`, `commitTime`, `commandId`, `requestId`, `commandType`, `ownerId`, `spaceId`, `access` (the aggregate's current access attributes, `owner` and `space` among them, `access.<name>` naming one; `null` for a stream not stamped), `operator`, and `events`, each `{name, revision, body}`. A filter on the events is an `element-match` on `events`, and an aggregation over them expands `events` first; [Query Event Streams](../guide/event-queries) shows both. A deployment may require every events query to name its aggregates (`wow.query.events.unpinned`).

## Filters

A filter is a tree of nodes. Each node is a JSON object whose `op` names its operator, with that operator's properties beside it. An object without `op` (the 9.x `Condition`) is refused.

### Values

A value is a JSON scalar: a string, a number, a boolean, or `null` where the operator says so. Numbers keep their precision: `1.50` stays a decimal, and integers beyond 2^53 are exact. A number has at most 16,383 digits after the point and 131,072 before it, PostgreSQL `numeric`'s, the widest exact decimal of the stores: `1e-500000000` is refused (`storage-unsupported`) before any store is asked, as `NaN` and the infinities are. That bound is the query API's limit on exact decimal magnitude (in process, or over HTTP when written in exponent form such as `1e1000`); in an HTTP request body, Jackson's default `StreamReadConstraints` additionally caps a numeric literal at 1,000 digits (as well as nesting depth at 500 and property names at 50,000 characters), refusing longer literals with `400 wow.query.malformed` (`invalid-json`) before query validation runs. Against a `Float64` dataset column a number is compared as its double, against a `Float32` one as the 32-bit float nearest it, and one the column's float does not hold, past its range or rounding to zero, or to a subnormal double, is refused alike. It meets the float the column holds, which may not be the one its text named: ClickHouse stores some numbers it reads from text (JSON, CSV, TSV, `VALUES`) as the float beside, so `eq` and `lte` with `1.14` miss a `Float64` row loaded from the text `1.14`, and `gt` finds it. Use a range with a margin around the number there, or a `Decimal` column. A value must match the field's type in the state schema (`value-mismatch` otherwise): a string field compares with a string, a number field with a number, and an integer field with an integer: `7.0` and `1e2`, a decimal's forms, are refused for one. A time field (an `Instant`, a `LocalDate`, or an integer or string with `@QueryTemporal`) compares with its own encoding: an RFC 3339 date-time string (such as `"2026-10-13T08:00:00Z"`, [JSON Values](./json-values)) for an `Instant`, `"2026-10-13"` for a `LocalDate`, or epoch milliseconds for an integer epoch field. A string whose `@QueryTemporal` pattern does not write its fields from the year down at fixed widths (`dd/MM/yyyy`), and a `Duration`, `Period` or `OffsetTime` field, compare by equality only: their text does not order as their values (`PT10M` sorts before `PT5M`), so a range, a sort or a [relative-time filter](#relative-time) over one is `unsupported-capability`. For snapshots, a date string (`Instant` or other date-time string) supports comparison, sorting and grouping only on Elasticsearch (and on ClickHouse dataset date-time columns); PostgreSQL, MongoDB and the in-memory test query engine refuse comparisons on snapshot date strings (`unsupported-capability`), granting only presence checks (`exists`, `not-exists`) — store an integer epoch field where snapshot comparisons or sorts are needed across those stores. Where a backend compares date strings, it compares by the instant it names, to the millisecond: `eq` with `"2026-10-13"` matches that day's first instant (`2026-10-13T00:00:00Z`), not the whole day, and `"2026-10-13T08:00:00Z"` does not hold the rest of its second. Its operand is a date-time with its offset (RFC 3339, `"2026-10-13T08:00:00Z"`, `"2026-10-13T16:00:00+08:00"`) or a date alone, its day's first instant at UTC; any other text, a time with no offset, epoch milliseconds as text, `"2026-10"`, is `value-mismatch`. A time with no offset (`"2026-11-02T05:00:00"`, what an HTML `datetime-local` input gives) names no instant until someone assumes a zone, and the server assumes none: write its offset. On backends that compare date strings, millisecond precision holds: an operand and a stored instant within one millisecond are equal (`"2026-10-13T08:00:00.0005Z"` equals `"2026-10-13T08:00:00Z"`), and a range bounds the operand's millisecond whole, in a query's `filter` and in a metric's own alike. To match a day, use a range (`gte` the day, `lt` the next; on a list of dates a `between`, whose bounds one date meets) or a [calendar filter](#relative-time) in the day's zone. A string holding an unpaired surrogate (`"\ud800"` alone, which JSON can write) is `value-mismatch` on every operator and backend: no store holds one, and a store's driver would send it as `?`.

### Comparisons

| `op` | Properties | Matches |
| --- | --- | --- |
| `eq` | `field`, `value`: a scalar or `null`, given even when it is `null` | The field equals `value`; `null` asks whether the field is null. A filter that leaves `value` out is refused (`invalid-request`), never read as `null` |
| `ne` | `field`, `value`, given as for `eq` | The field differs from `value` |
| `gt`, `gte`, `lt`, `lte` | `field`, `value`: a scalar, not `null` | The field is greater, greater or equal, less, less or equal |
| `between` | `field`, `lowerBound`, `upperBound`: scalars, not `null` | `lowerBound <= field <= upperBound`, both bounds included; of an array, [one element](#presence) within both |
| `in` | `field`, `values`: a non-empty array of scalars, no `null` | The field equals one of `values` |
| `not-in` | `field`, `values` | The field equals none of `values` |

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/in.json -->

```json
{
  "kind": "list",
  "filter": { "op": "in", "field": "state.status", "values": ["PUBLISHED", "DELISTED"] },
  "limit": 50
}
```

`in` takes `values`, not `value`; `between` takes `lowerBound` and `upperBound`, not an array.

### Strings

| `op` | Properties | Matches |
| --- | --- | --- |
| `contains` | `field`, `value`: a string, `stringComparison` | The field contains `value` |
| `starts-with` | `field`, `value`, `stringComparison` | The field starts with `value` |
| `ends-with` | `field`, `value`, `stringComparison` | The field ends with `value` |
| `is-empty-string` | `field` | The field is `""` |
| `is-not-empty-string` | `field` | The field is a string other than `""` |

`stringComparison` is `case-sensitive` (the default) or `case-insensitive`.

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/strings.json -->

```json
{
  "kind": "list",
  "filter": { "op": "contains", "field": "state.name", "value": "mug", "stringComparison": "case-insensitive" }
}
```

Ignoring case compares the field's text with `value` after Unicode's simple case folding, character by character. No language's own rules apply, and the answer is the same on every backend, whatever the database's locale, collation or version:
- `Ärger` starts with `äR`, as `Wow` starts with `w`.
- `ſ` meets `s`, `µ` meets `μ`, and `ǅ` meets `Ǆ` and `ǆ`.
- `Σ`, `σ` and `ς` meet wherever they stand, so `ΟΔΟΣ` ends with `ος` and `Σίσυφος` starts with `ς`.

One letter folds with no other: `İ` (U+0130). `İstanbul` starts with `İS`, but not with `is`, and the dotless `ı` does not meet `i` either.

A store matches a regular expression of `value` that lists each letter's case forms (`äR` is `[Ää][Rr]`), so an ignore-case `value` is bounded in length on every backend but memory, and a longer one is answered `storage-unsupported` before any request:
- **Elasticsearch:** about 250 letters ([Elasticsearch](../operate/elasticsearch#snapshot-queries)).
- **MongoDB:** about 8,000 letters, its 32,764 bytes of a regular expression, which bound a case-sensitive `value` too.
- **PostgreSQL:** about 8,000 letters, 32,764 bytes of a regular expression, well below the expressions PostgreSQL finds too complex. A case-sensitive `value` is a `LIKE`, with no such bound.
- **ClickHouse:** about 16,000 letters. Every text is a query parameter, of at most 131,072 bytes as its HTTP form field holds it: an ASCII letter, a digit or `-._~` one, every other byte of its UTF-8 three. So a case-sensitive `value` is bounded too: 131,072 ASCII letters, 21,845 two-byte letters.

### Collections

| `op` | Properties | Matches |
| --- | --- | --- |
| `contains-all` | `field`, `values`: a non-empty array of scalars | The array field holds every one of `values` |
| `is-empty` | `field` | The array field is empty (also `null` or absent on `null-or-empty-as-missing` storages; see [Presence](#presence)) |
| `element-match` | `field`, `predicate`: a filter | An element of the array field matches `predicate`, whose fields are relative to the element |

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

The predicate matches one element: both conditions hold on the same line. It cannot hold a system-field filter, a `search` of the whole model or an `expression` (`400 wow.query.malformed`, `invalid-request`).

### Presence

A missing field and an explicit `null` are both null; only a missing field does not exist. A comparison with a value, a string operator or a range never matches a null field, while `ne` and `not-in` do. On an array field, a scalar operand matches any element, and an `eq` with an array operand (in process only) matches the whole array. A `between` asks one element for both its bounds, on every backend: `[2, 9]` holds nothing between 3 and 6. So does the window of a [relative date](#relative-time): a list of yesterday and tomorrow does not match today (`period` with `unit: "day"`, `offset: 0`). Two comparisons joined by `and` are two conditions, and an element of its own may meet each: `gte` 3 and `lte` 6 match `[2, 9]`. Presence asks about the field's value, not its elements: an array that holds a `null` element (`[null, "x"]`) is present and not null, so `is-null` never matches it and `is-not-null` does, on every backend. On a storage whose model descriptor lists a field under the `null-or-empty-as-missing` constraint (Elasticsearch, ClickHouse datasets, and PostgreSQL datasets), an explicit `null` or an empty array (`[]`) is indistinguishable from a missing field: `is-null`, `not-exists`, and `is-empty` match all three, while `is-not-null` and `exists` require a non-null, non-empty value.

| `op` | Properties | Matches |
| --- | --- | --- |
| `is-null` | `field` | The field is `null` or absent |
| `is-not-null` | `field` | The field has a value |
| `exists` | `field` | The field is present, `null` included |
| `not-exists` | `field` | The field is absent |

The products without a brand:

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/presence.json -->

```json
{
  "kind": "list",
  "filter": { "op": "is-null", "field": "state.brandId" }
}
```

### Relative time

Each takes `field`, and optionally `timeZone` (an IANA zone such as `Asia/Shanghai`, or an offset such as `+08:00`; UTC by default, never the server's own zone). The filter carries no encoding: the server writes the window's bounds as the field keeps time, which its model declares (`@QueryTemporal`), an epoch in its unit or text in its pattern. Text takes a window only where its pattern writes its fields from the year down at fixed widths (`yyyy-MM-dd`), as a range does. On an array field, [one element](#presence) lies in the window.

| `op` | Further properties | Matches |
| --- | --- | --- |
| `period` | `unit`: `day`, `week`, `month`, or `year`; `offset`: integer from `-1000` to `1000` (`0` by default) | That calendar period shifted by `offset` from today (`0` current, `-1` previous, `1` next; weeks start on Monday) |
| `before-today` | `time`: `"18:00"` or `"18:00:30"` | Before that time of today |
| `recent-days` | `days`: an integer | Within the last `days` days, today included |
| `earlier-days` | `days` | Before the last `days` days |
| `before-now`, `after-now` | `offset`: an ISO-8601 duration, `PT0S` by default | Before or after the server's now plus `offset` (`-PT30M` looks back half an hour) |

A window whose bound the field cannot hold is refused (`value-mismatch`): an offset past the range of instants, a moment past a 64-bit count of the field's epoch unit, or, on a field kept as text, a moment outside the years 1 to 9999, whose year its pattern cannot write with four digits.

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/relative-time.json -->

```json
{
  "kind": "list",
  "filter": { "op": "recent-days", "field": "lastEventTime", "days": 7, "timeZone": "Asia/Shanghai" }
}
```

Instants travel as instants: an epoch number, or an ISO-8601 string with its offset (`2026-10-21T08:00:00Z`); PostgreSQL dataset columns storing `'infinity'` or `'-infinity'` return `"infinity"` or `"-infinity"` on record reads and fail with `500 wow.query.failed` in date computations (`date-histogram`, `date-part`, `date-diff`). Where a day's boundaries matter, the request names its zone; the TypeScript DSL sends `timeZone` whenever the caller gives one.

### System fields

These name no `field`: each filters a system field the model defines.

| `op` | Properties | Matches |
| --- | --- | --- |
| `id` | `value`: a string | The record's identity: `aggregateId` on the snapshot model |
| `ids` | `values`: a non-empty array of strings | One of these identities |
| `aggregate-id`, `aggregate-ids` | `value` / `values` | The aggregate id |
| `tenant-id`, `owner-id`, `space-id` | `value` | The tenant, the owner, the space |
| `deletion` | `state`: `active`, `deleted` or `all` | The aggregates in that deletion state |
| `match-all`, `match-none` | | Every record, no record |

A system field is compared as any field is: a caller's filter on one its model protects is refused `protected-comparison`, as a filter that names the field is. No system field of the snapshot and events models is protected, and a dataset's identity never is, since its protection is refused ([Publish Datasets from a Service](../guide/datasets#protection)), but its tenant, owner or space column may be. What the node appends itself, the caller's scope and the policies' restrictions, is not refused; a condition a `QueryFilter` writes into the query is, as the caller's own.

A snapshot query sees only aggregates that are not deleted, unless its filter names a `deletion` itself. The products, deleted or not, that the employee `erin` changed last:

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

 The caller's tenant, owner and space are always added; a filter cannot widen them.

### Search and expressions

| `op` | Properties | Matches |
| --- | --- | --- |
| `search` | `query`: a non-blank string, `fields`: paths (none for the fields the backend searches the whole record by: on Elasticsearch those marked `@QueryText`, on MongoDB its text index's), `mode`: `terms` (default) or `phrase` | A full-text match, where the backend supports it: `model-search-unsupported` for a search that names no field where it offers none, `unsupported-capability` for a field it does not search by words. MongoDB runs one search a query, and none under an `or` or a `nor`: `storage-unsupported` |
| `expression` | `expression`, `comparison`: `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `value`: a finite number | The computed `expression` of each record compares so; a record where it has no value does not match |

An `expression` is one of `{"type":"field","field":…}`, `{"type":"constant","value":…}`, `{"type":"binary","operator":"add|subtract|multiply|divide","left":…,"right":…}` and `{"type":"date-diff","from":…,"to":…,"unit":"second|minute|hour|day"}`:

<!-- sample: fragment -->

```json
{
  "op": "expression",
  "expression": { "type": "date-diff", "from": "state.paidAt", "to": "state.shippedAt", "unit": "hour" },
  "comparison": "gt",
  "value": 24
}
```

A computed value is a double on every backend, as `AggregationExpression` declares it: an `expression` filter, a metric or a group over an expression, and a derived metric. So `amount * 3 > 0.3` matches an `amount` of 0.1, as 0.1 × 3 is 0.30000000000000004, and `amount / 0.1 < 3` matches one of 0.3. Where exactness matters, as for money, compare a stored field, not a computed value: a comparison of a field with a value is exact on every backend that stores decimals. A computed value (`expression` filter, expression group, expression metric, or a derived metric without a window) beyond a double's range is no value (declared by the `computed-overflow-omitted` descriptor constraint when expressions are enabled), and one that underflows is 0, but on PostgreSQL, where it refuses the query (`wow.query.out-of-range`), an underflow included; arithmetic over a window overflowing turns non-finite values into `null` on every backend (a bare `total` or `running` `sum` leaving double range fails the query). A constant or a compared value that is a subnormal double, a non-zero one below 2.2250738585072014E-308, is computed on every backend but ClickHouse, which reads none and refuses the query (`storage-unsupported`).

A plain field's aggregation is computed in the stored decimals, except where a backend computes it in finite precision; every backend states those fields, functions, and arithmetic (`double` or `decimal128`) in the descriptor's `analysis.rounding`, together with the aggregations computed in doubles on every backend (`stddev`, `variance`, and `percentile` per offered field or dynamic pattern, plus model-level `expression` and `derived` with an empty `fields` list whenever offered):

| Computed | In the stored decimals | In doubles |
| --- | --- | --- |
| A plain field's `sum`, `avg`, `min` and `max` | memory, PostgreSQL (decimals and integers), MongoDB (bounded integers, plus `min` and `max`; `sum` and `avg` on decimals and unbounded integers round to 34-digit `decimal128`), Elasticsearch (32-bit integers' `min` and `max`), ClickHouse (`sum`, `min` and `max` on `Decimal` and integers) | Elasticsearch (decimals and non-32-bit integers; 32-bit integers' `sum` and `avg`), PostgreSQL (float columns' `sum` and `avg`), ClickHouse (`avg` on `Decimal` and integers; float columns' `sum` and `avg`) |
| A `having` comparison of a metric: a sum of 2^53 + 1 is past 2^53 and equals the operand `9007199254740993` | memory, PostgreSQL (decimals and integers), MongoDB, ClickHouse (a count, or an integer or `Decimal` column's `sum`, `min` or `max`), and a count on every backend, each against the number the operand's text spells | Elasticsearch's `sum`, `avg`, `min` and `max`, and every metric computed in doubles (PostgreSQL: a float column's metric; ClickHouse: an `avg`, a float column's metric), each against the operand's double |
| A `histogram` key over a plain field: 10.50 at an `interval` of 0.07 is 10.50 | memory, PostgreSQL (decimals and integers), MongoDB, ClickHouse (a `Decimal` or integer column) | Elasticsearch, PostgreSQL (a float column), ClickHouse (a float column) |

Declared `analysis.rounding` entries by backend:

| Backend | Arithmetic | Functions | Fields |
| --- | --- | --- | --- |
| memory | — | — | None |
| PostgreSQL | `double` | `sum`, `avg` | Float dataset columns |
| MongoDB | `decimal128` | `sum`, `avg` | Decimals and unbounded integers |
| Elasticsearch | `double` | `sum`, `avg`, `min`, `max` | Decimals and non-32-bit integers |
| Elasticsearch | `double` | `sum`, `avg` | 32-bit integers |
| ClickHouse | `double` | `sum`, `avg` | Float dataset columns |
| ClickHouse | `double` | `avg` | `Decimal` and integers |

In addition to the backend-specific plain-field entries above, every backend publishes `"double"` entries in `analysis.rounding` for every offered `stddev`, `variance`, and `percentile` (per field or dynamic pattern) and for `expression` (when `analysis.expressions` is `true`) and `derived` (when `"derived"` is in `analysis.metrics`) with `fields: []`.

A `having` operand with more fractional digits than PostgreSQL's `numeric` keeps, or one a double cannot tell from 0 (`1e-400`), is compared as its double on every backend, and so is one of more than 34 significant digits where MongoDB filters the groups itself. A derived metric and a window read each metric they name as a double, as every computed value is. On ClickHouse a `histogram` whose bucket needs more than 76 digits, as one over an `Int256` or a `UInt256` column does (the column of a state's `BigInteger` is an `Int256`), is refused (`storage-unsupported`). On MongoDB a field stored as a double enters a `histogram` at its 15 significant digits, and a `sum` or `avg` over decimals or unbounded integers keeps 34 significant digits (`decimal128` in `analysis.rounding`): one that needs more is rounded to them.

### Combinators

| `op` | Properties | Matches |
| --- | --- | --- |
| `and` | `operands`: a non-empty array of filters | Every operand |
| `or` | `operands` | At least one operand |
| `nor` | `operands` | No operand |

There is no `not`: a `nor` of one operand negates it.

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/nor.json -->

```json
{
  "kind": "list",
  "filter": { "op": "nor", "operands": [{ "op": "eq", "field": "state.status", "value": "DELISTED" }] }
}
```

### Limits and cost

Over HTTP, a filter holds at most `wow.query.budgets.http.max-filter-nodes` nodes (128), the caller's scope included, and any one node lists at most `max-filter-values` values (1000), such as an `in`'s (`filter-too-large`). Some operators cannot use an index: `nor`, `ne`, `not-in`, `contains`, `ends-with`, a case-insensitive or empty `starts-with`, `is-empty`, `is-not-empty-string`, `is-null` (and an `eq` with `null`, which asks the same), `is-not-null`, `not-exists` and `expression`. With `wow.query.budgets.http.allow-expensive-operators: false` they are refused (`expensive-operator-disabled`): the descriptor drops the refused field operators (while `starts-with` stays listed with `starts-with-requires-prefix` and `eq` rejects `null`) and lists `nor-refused` in `constraints` (covering `nor` in root, element, and metric filters). When `wow.query.budgets.http.unindexed-sort-expensive: true` is also set and the storage marks at least one sortable field or dynamic pattern with `sort.indexed: false`, `constraints` lists `sort-starts-indexed`: the first sort key the caller writes on `single`, `list`, `paged`, `cursor`, or streamed `list` must not have `sort.indexed: false` (an unindexed field may still follow an indexed leading key or one whose `sort.indexed` is absent, so `sort.paged` and `sort.cursor` stay `true`; default order, appended tie-breakers, and aggregation sorts are not judged).

A caller whose budget lets more through (`max-filter-values: 0` sets no bound), or that has none, meets the store's own limits, refused before any request (`storage-unsupported`): on Elasticsearch an `in`, `not-in` or `ids` of more than 65,536 values, a terms query's most; on ClickHouse a statement of more than 262,144 bytes, as a long `in` makes, or values of more than about 1 MiB in all, which travel in the request's URI; on PostgreSQL more than 65,535 bound values, as an `in` or a `contains-all` of that many on a collection binds. On PostgreSQL a `terms` group's `missingKey` holding a NUL is refused the same way, since its text cannot hold one; a filter's operand with a NUL is answered as on every backend.

## Sort and projection

`sort` is an array of `{"field": …, "direction": "asc" | "desc"}`, at most 32, each field once. A field sorts only where the descriptor says it does (`sort.paged`, `sort.cursor`). A missing value and `null` sort first ascending and last descending; an array sorts by its least element ascending, a `null` element being the least, and by its greatest descending. A store that cannot order an array whose elements may be `null` that way (Elasticsearch) does not offer its sort. A field declared with several types, such as a string or a number, sorts its values by kind: numbers, then strings, then booleans, each by value. The in-memory backend and MongoDB offer that sort; PostgreSQL and Elasticsearch offer none for such a field, and ClickHouse refuses a dataset that declares one. No backend orders a cursor by a field declared with types of two kinds, such as a string and a number (its `sort.cursor` is `false`): a cursor resumes by comparing values, which a store does within one kind; page it by offset instead.

Text sorts and compares (`gt`, `between`, …) by code point on every backend, in-memory included, as each store orders it: `Ａ` (U+FF21) before `😀` (U+1F600), which UTF-16 code units would order the other way.

Records that tie on every sort field are ordered by the record's unique key (`tenantId`, `aggregateId` on the snapshot model; a dataset's tenant column, when it has one, then its identity) in the direction of the last sort field, ascending when there is no sort. So a list, a page and a cursor sorted `lastEventTime` descending give tied records in descending key order, and the order is the same from page to page.

`projection` is `{"include": [paths], "exclude": [paths]}`; with neither, records come whole. An included path keeps its descendants. A path given twice, as written or by another name of the same field, counts once.

<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/projection.json -->

```json
{
  "kind": "list",
  "filter": { "op": "match-all" },
  "projection": { "include": ["aggregateId", "state.name", "state.price"] },
  "limit": 50
}
```

## Query kinds

| `kind` | Request properties | Response |
| --- | --- | --- |
| `single` | `filter`, `projection`, `sort` | The first record by `sort`; 404 `wow.query.not-found` when none matches |
| `list` | `filter`, `projection`, `sort`, `limit` | `{"list": [records], "limited": …}`; with `Accept: text/event-stream`, server-sent events |
| `paged` | `filter`, `projection`, `sort`, `pagination`, `total` | `{"total": …, "exact": …, "list": [records]}` |
| `cursor` | `filter`, `projection`, `sort`, `size`, `cursor` | `{"list": [records], "nextCursor": …}` |
| `count` | `filter`, `limit` | `{"count": …, "exact": …}` |
| `aggregate` | `filter`, `elements`, `groupBy`, `metrics`, `sort`, `limit`, `having` | `{"rows": [rows]}` |

`filter` defaults to `match-all` in every kind, which matches every record; a `null` filter is refused.

### `list`

`limit` is the most records returned, at least 1. None takes `wow.query.budgets.http.default-list-size` (100), and at most `max-list-size` (1000) are allowed (`size-out-of-range`). The JSON response is `{"list": [records], "limited": <bool>}`, where `limited` is `true` when more records matched than were returned. A `limit` below 1, a `pagination` index or size below 1, or more than 32 `sort` fields is refused as the body is read (`400 wow.query.malformed`, `invalid-request`). With `Accept: text/event-stream` the records stream as server-sent events, one `row` event each, and the stream always ends with an `end` event, `{"reason": …, "resumable": …}`:

- **Resumable.** Where the store pages by keyset (the descriptor's `record.stream.resumable`) and the sort orders a cursor, the server reads the matches in chunks of `wow.query.stream.chunk-size` records (500), at most the request's `limit` when it names one and every match when it names none; no budget bounds them (neither `default-list-size` nor `max-list-size`), and each `row` carries its position as its `id`. A request with `Last-Event-ID` goes on strictly after that record, on any node. A stream ends after `wow.query.stream.max-hold` (30 seconds) with `hold-expired`, when its store has no permit for the next chunk with `permit-reclaimed`, and when the node stops with `node-stopping`; each of these is resumable, so a client asks again from the last `id`. `complete` ends it once every match was sent.
- **Not resumable.** Any other list streams as a plain list would answer, under its bounds, its rows without an `id`, and every `end` says `"resumable": false`. Such a list must name its `limit`: without one it is refused, `wow.query.invalid` with `stream-not-resumable`, rather than stopping silently at the default size.

A failure after the first record ends the stream with an `error` event holding the problem. In Kotlin, `stream(query, after)` follows the same rules, each row with its position, and refuses an unresumable list without a `limit` the same way.

### `paged`

`pagination` is `{"index": 1, "size": 10}` by default: `index` counts from 1, `size` is at most `max-page-size` (100), and `index × size` at most `max-page-window` (10000). `total` says how the total is counted:

- `bounded` (the default): up to `wow.query.budgets.http.count-limit` (10000). `exact` is false when there are more, and `total` is the limit, read as "at least" (`10000+`).
- `exact`: every match; refused over HTTP unless `wow.query.budgets.http.allow-exact-count` is on.
- `none`: not counted; `total` is `null` and `exact` false.

<!-- sample: fragment -->

```json
{ "total": 10000, "exact": false, "list": [{ "aggregateId": "p-1", "...": "..." }] }
```

### `cursor`

A cursor page is the next `size` records after `cursor`, the `nextCursor` of the previous page; the first page has none. A page that names no `size` takes `default-list-size` (100), at most `max-page-size` (100), as a list without a `limit` does; with no default list size, `max-page-size`. The server appends the record's unique key to `sort` (`tenantId`, `aggregateId` on the snapshot model), in the direction of the last sort field, so the order is total and a page never repeats or skips a record. `nextCursor` is `null` on the last page. A cursor is opaque and belongs to its model and sort: send it with the same sort and filter (another sort is `invalid-cursor`). Endless scrolling uses a cursor; it never counts.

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

### `count`

`limit`, at least 1, bounds the count; none takes `count-limit`. `exact` is false when the count stopped at it. 
<!-- sample: examples/eshop/catalog/catalog-server/src/test/resources/docs/query-language/count.json -->

```json
{
  "kind": "count",
  "filter": { "op": "eq", "field": "state.status", "value": "PUBLISHED" },
  "limit": 1000
}
```

A count is for a filtered, bounded number; fixed statistics, such as orders per status, belong to a projection's counters or a dataset.

### `aggregate`

An aggregation groups the matches and computes metrics per group. `limit` is the most groups, 100 when the query names none (at most `max-list-size` when lower). A query that names both a `sort` and a `limit` asks for a top-N, and is answered with the first `limit` groups in that order. Any other with more groups than its limit, one that names a `sort` and no `limit` among them, is refused, 400 `wow.query.too-many-groups` (the violation `too-many-groups` at `limit`), rather than cut without a word: name both for a top-N, or raise `limit` for every group.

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

Each row holds the group aliases and the metric aliases. An alias is one segment that does not start with `__wow`. On MongoDB a metric may not be aliased `_id`, the field a group's key is kept in: such a query is `storage-unsupported`, and a group aliased `_id` is taken.

- **`elements`**: `[{"path": "state.lines", "filter": …}]` expands a collection so the groups and metrics run over its elements, its objects only: a `null` or a scalar in the array is no element (at most 5 levels); a field is then relative to the innermost element, and a group with `"scope": "root"` reads the record's absolute path instead.
- **`groupBy`**: `terms` (`field` or `expression`, optional `missingKey`), `histogram` (`field` or `expression`, `interval`), `date-histogram` (`field`, `unit`: `year`, `quarter`, `month`, `week`, `day`, `hour`, `minute`, `second`, `timeZone`, `dense`) and `date-part` (`field`, `part`: `day-of-week`, `day-of-month`, `hour-of-day`, `month-of-year`, `timeZone`, `dense`); each has an `alias`. A record without the group's value, a field's or an expression's (a division by zero), forms the `null` group of a `terms` or a `histogram`, on every backend and on every path, a top-N by a metric included; a `date-histogram` and a `date-part` leave it out of every bucket. `dense` fills the empty buckets and needs the group to be the only one. A `date-histogram` key is the epoch milliseconds at which the local `unit` period holding the record begins in `timeZone`, in that period's own offset: the hour a daylight-saving fall-back repeats is two buckets, the hour a spring-forward skips is none, and `previous` along it steps to the bucket before (with a `period`, to the bucket holding the same local time one period back). One limit: on the day a zone's offset changes by an amount that is not a whole number of the unit, as historical changes by minutes and seconds do (Africa/Monrovia's in 1972), or changes at a local time that is not on the unit (Pacific/Chatham's daylight saving, at 02:45 standard time), each store places that day's HOUR and MINUTE buckets by its own truncation, which may differ from this rule. On ClickHouse the same holds on every such day before 1970, mostly a zone's switch from local mean time (Asia/Shanghai's on 1901-01-01). Also on ClickHouse, a `date-histogram` or `date-part` over an epoch integer column fails when a matched row lies outside `1900-01-01` to `2299-12-31` in both UTC and the group's `timeZone`; filter the field to that range to exclude out-of-range sentinel rows. On Elasticsearch, single-valued floating-point fields and computed expressions merge `-0.0` and `+0.0` into one `0.0` bucket before grouping or distinct counting, while multi-valued floating-point arrays read native doc values directly (preserving arrays of more than 100 elements without Elasticsearch's runtime-field emission limit; `-0.0` and `+0.0` inside an array are not merged).
- **`metrics`**: `count`, `numeric` (`function`: `sum`, `avg`, `min`, `max`, `stddev`, `variance`, `expression`), `distinct-count` (`expression`), `percentile` (`expression`, `percentile`), `any` (`field`), `first` and `last` (`field`, `orderBy`: by default the model's event time, `lastEventTime` on the snapshots and `commitTime` on the events; required inside `elements`, `first-last-requires-order-by` otherwise), and `derived` (`expression` over other metrics: `metric-ref`, `constant`, `binary`, `total`, `running`, `previous`, `rank`). A plain-field `sum`, `min`, or `max` over an integer field returns a whole number (`Long`, or `BigInteger` past 64 bits; `null` when a group has no values) on every backend (a whole-number shape does not imply exact arithmetic on stores that compute in doubles, such as Elasticsearch past 2^53). `previous` reads the earlier period by moving the range of its date field back, in the query's own `filter` and in that of the metric it reads. With a range in the metric's, it is what the metric counts in the earlier period, not the value the earlier row shows. A query that conditions that date anywhere else is refused (`previous-unshiftable`): outside the outermost `and` of either filter, in an element's `filter`, or inside an `element-match`; on the events, a `ne` or a `not-in` on a date of the body in a metric's `filter` as well. The same error refuses a condition the earlier period has no counterpart of, for one of three causes. First, on a date field that counts days, hours or minutes, a bound that falls between two counts once moved back, as a day's does across a daylight-saving change of the group's `timeZone`: ask with a relative-time filter in that time zone, or group in one without offset changes, such as `UTC`. Second, on any date field, a range whose two ends meet or cross once moved, as noon of March 29th and noon of the 30th meet one month back, or an `or` that then leaves nothing out, as one that leaves out March 28th alone does by day: widen the range. Third, a range or an exclusion (a `ne`, a `not-in`, an `or` or a `nor` of conditions on that date alone, which otherwise move as a range does) that keeps a bucket whose earlier counterpart the moved filter reads nothing of. By hour up to `06:00` on March 30th (`< 2026-03-30T06:00:00Z`) and one month back, `10:00` on March 29th compares with `10:00` on February 28th, past the moved end: end the range at the start of a day. By day without March 28th (`ne`) and one month back, the 29th, 30th and 31st compare with February 28th, which is then excluded: leave out every day that compares with it, or widen the range or drop the exclusion. The query's `filter` and the metric's are judged together here too, except inside `elements`: each may move alone and the two leave nothing. With a `period`, a range up to the start of a day the earlier month lacks reads to that month's end, so the 29th, 30th and 31st compare with its last day, whole. With a `period`, any other bound moves to the same local time, on that last day where its own is missing; when such a bound falls within a day, whole days that compare with the earlier month's last day compare with only that part of it, and a bound written at `01:00` because its day's midnight is skipped moves to `01:00` too, where a relative-time filter moves to the start of the day. Without a `period`, a bound keeps its distance from the start of its bucket. Along `month`, `quarter` or `year` it is capped at the end of a shorter earlier bucket, so it never cuts into the next one: one month back, March 1st up to March 31st reads all of February and nothing of March. A range bound past that end that leaves a bucket's earlier counterpart unread, such as `>=` March 29th or `recent-days` of 30 on April 29th, is refused with `previous-unshiftable`, and so is a value compared for equality or excluded that has no counterpart day, such as `ne` March 31st. Two things are not moved and not refused: the `filter` of a metric no `previous` reads, and what the service appends to the query. Each but `derived` takes an optional `filter`, counting only what matches. `any` is the value of the first record by the record's key among those that hold one: a `first` by the key, the identity first (a snapshot's aggregate id, then tenant; a stream's aggregate id, tenant and version; a dataset's identity, then its tenant column, when it has one). A `first` or `last` tie on its `orderBy` goes by the same key, ascending for `first` and descending for `last`. Members tied on the key too are in no promised order, and a store may answer any one of them: the elements of one record, the records of a dataset whose identity repeats within one tenant, and every record of a dataset without an identity, where `any` is the store's own pick. On Elasticsearch, inside `elements`, `any` is the value most elements hold, and a tie stays in the shard's order: a nested document holds only its element's fields.
- **`sort`** names group and metric aliases; groups not named sort ascending after them. An `any`, `first` or `last` of a field declared with several types orders its groups by kind, as the field [sorts in a list](#sort-and-projection). An `any`, `first` or `last` of text orders its groups by code point, as a list orders text, on every backend and on every path, a store's own top N and the core's after a dense fill alike. A value of another kind than the field's declared type, such as a number in a text field, is read as each backend reads it in a list: PostgreSQL reads it as missing, so its `any`, `first` and `last` skip it for the nearest record holding a value of the field's type, or answer `null`; the in-memory backend and MongoDB answer the value itself, ordered by kind; Elasticsearch answers its text.
- **`having`** keeps the groups whose metrics match: `condition` (`metric`, `operator`, `value`), `between` (`metric`, `lower`, `upper`), `in` (`metric`, `values`), `is-null` (`metric`, `negated`), `and` and `or` (`operands`).

The descriptor's `analysis` says which of these the backend runs.

## The capability descriptor

`GET /<context>/<aggregate>/<model>/query` answers what the model accepts, for the caller's entry:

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

- `fields` lists each path with its value types, whether it may be `null`, its `semantic` type when it has one (a date, an epoch time, money, a duration, a reference), the operators its `filter` takes, whether it sorts in a page and in a cursor, and how it groups and aggregates. A field also carries its `title` and its `description` when the model declares them: the `@Summary` and the `@Description` of the state's property, else those of the property's type. `elements` are the collections an `element-match` or `elements` entry reaches.
- `dynamic` lists the patterns of map keys, such as a state's `Map<String, LocalDate>`. Each entry says what a field entry says of any one key: `nullable`, `semantic`, `filter`, `sort` and `aggregate`, so a client renders and queries `state.deliveryDates.berlin` as it would a declared field. A pattern whose values a query can read is listed even where the store filters, sorts and aggregates none of them, such as a `Map<String, Long>` on Elasticsearch: its `filter.operators` is empty, and its `types` tell a client which numbers to read exactly. A semantic annotation on a map property describes its values: `@QueryTemporal` on a `Map<String, Long>` makes each value an epoch time. A key that is also declared on its own is listed in `fields` and named in the pattern's `excludedKeys` (one sorted list per `{key}` slot in pattern order, omitted when no slot excludes any key).
- A `terms` group over an array field groups a record under each distinct element, so a record with `["a", "b", "a"]` counts once in `a` and once in `b`; a record with no element, an empty or absent array, joins the `null` group. Every backend that groups an array does it this way; one that cannot says so by leaving `terms` out of the field's `aggregate.groups`, and a query that asks for it is refused with `unsupported-capability`.
- `record.rootOperators` are the operators that name no field; the combinators `and`, `or` and `nor` apply everywhere.
- `version` is a digest of the descriptor. The response carries it as its `ETag`; a `GET` with `If-None-Match: "<version>"` answers 304 while the descriptor stays the same, so a client caches it and asks again cheaply.

## Errors

| Code | Status | When |
| --- | --- | --- |
| `wow.query.malformed` | 400 | The body does not read as a query: `empty-body`, `body-not-object`, `invalid-json`, `unknown-property`, `duplicate-property`, `unknown-type` (an unknown `op` or `type`), `unknown-value`, `invalid-value`, `invalid-request` (a rule of the query type, such as an empty `operands`) |
| `wow.query.invalid` | 400 | The model refuses it; each violation names its rule, such as `unknown-field`, `unsupported-capability`, `value-mismatch`, `element-scope-required`, `size-out-of-range`, `filter-too-large`, `expensive-operator-disabled`, `invalid-cursor`, `stream-not-resumable`, `storage-unsupported` |
| `wow.query.failed` | 500 | The backend failed |
| `wow.query.too-many-groups` | 400 | An `aggregate` that does not name both a `sort` and a `limit` found more groups than its limit, 100 when it names none |
| `wow.query.busy` | 429 | The store already runs as many queries as its bound allows; the query did not run (`Retry-After`) |
| `wow.storage.unavailable` | 503 | The store could not be reached or did not answer in time |
| `wow.query.timeout` | 504 | The query ran longer than `wow.query.budgets.http.timeout` (or, on Elasticsearch, a request ended at the store's `operation-timeout`; raise that key and the client's response timeout for longer queries); not retried |

Each violation of the problem's `violations` has a `path` (the JSON path in the body, such as `filter.operands`), a `code` and a `message`.
