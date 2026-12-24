---
title: Publish Datasets from a Service
description: Declare a dataset over a service's warehouse tables in a file, scope its rows to their callers, mask its fields, and query it like a snapshot model.
outline: deep
---

# Publish Datasets from a Service

A dataset is a read-only table for analysis, declared over the service's warehouse tables and queried like a snapshot model: filters, groups and metrics, in the caller's scope. A service declares its own datasets in files; the analytics catalog defines datasets across services. This page declares one.

## Declare a dataset

A dataset is a JSON file named `<context>.<dataset>.json`, on the class path under `META-INF/wow/dataset/`. The dataset file format is experimental in 10.0: a 10.x minor release may change its keys or structure. The eShop's ordering service declares its sales over the ClickHouse view of its orders:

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

| Property | Declares |
| --- | --- |
| `title` | What the dataset is called |
| `identity` | The column that identifies a row within its tenant: the target of id filters and, after the tenant column, the tie-breaker of every list, page and cursor, so never a sensitive column ([below](#protection)) |
| `eventTime` | The column a relative-time filter reads by default, and the order of FIRST and LAST metrics: never a sensitive column either |
| `scope` | The columns of each row's tenant, owner and space: a row is shown only to callers whose scope it is in. `"tenantless": true` instead declares a table with no tenant column, whose rows are all the default tenant's and read by its callers; every table the ClickHouse sink writes has one, `tenant_id`, so a tenantless dataset over it, or one naming another tenant column, is refused ([below](#protection)). `access` names the aggregate each row is of, whose access policy then decides the rows ([below](#rows-of-an-aggregate-with-an-access-policy)) |
| `storage` | The backend's binding: on ClickHouse, the `table` it reads and an optional `deduplicate` (`"NONE"` by default, or `"FINAL"` on a merging MergeTree engine or a `Distributed` table whose inspectable local engine merges and whose sharding key names columns of the local sorting key only). `<ctx>__<agg>__state` is a `ReplacingMergeTree`, so a dataset declared directly over `_state` without `"deduplicate": "FINAL"` reads every unmerged commit row until ClickHouse merges parts; prefer `<ctx>__<agg>__state_flat`, which already reads `_state FINAL` and needs no `deduplicate`, or set `"deduplicate": "FINAL"` on `_state` |
| `lineage` | Where its protection comes from: `source`, the default, or `none` ([below](#protection)) |
| `fields` | Each column: its `types`, `nullable`, an optional `semantic` type, `enum` values and a `description`. A state's `BigDecimal` is a `decimal` column, its `BigInteger` an `integer` one, each with its every digit ([ClickHouse](../operate/clickhouse#the-columns-and-the-ddl)); ClickHouse answers a decimal without the zeros at its end, `2.50` as `2.5` |

A field may also declare its own mask, with `"sensitive": {"level": "confidential", "keepSuffix": 4}`, stricter than its source's ([below](#protection)). With `"redact": true` in place of `keepSuffix` the answer is `null`; that is how a confidential number is masked, as it has no text to keep a part of.

A file in the working directory, `<wow.query.dataset.config-directory>/wow/dataset/` (`config/wow/dataset/` by default), takes precedence over the class path's file of the same name, so an operator can adjust a dataset without a new build.

## Protection follows the source {#protection}

A dataset's columns are protected as their source is, whether the dataset declares them `sensitive` or not. When the table is one the ClickHouse sink writes for an aggregate of the service's own Manifest, a column that holds a value the state marks [`@Sensitive`](./queries#describe-what-types-cannot) is masked in every result, and compared only as a state read compares it: a `CONFIDENTIAL` column cannot be filtered on or sorted by its value. Wow reads the protection with the function the sink uses for its `wow_catalog` rows, from the same Manifest, so the dataset never holds a second copy of it.

| Table | Its protected columns |
| --- | --- |
| `<ctx>__<agg>__state_flat` | Each flat column whose state property is `@Sensitive`, masked as the state masks it |
| `<ctx>__<agg>__state` | The same flat columns. The `state` and `state_numbers` columns, documents holding the protected values |
| `<ctx>__<agg>__state_events`, `<ctx>__<agg>__events` | The `state`, `state_numbers`, `events` and `body` columns, documents holding the protected values |
| `<ctx>__<agg>__state_mv`, `<ctx>__<agg>__events_mv` | As `_state` and `_events`, the tables these views fill and read as |

- **A declaration only tightens.** A field may declare `sensitive`: at a higher level, or with a mask that keeps less of the value, it is masked as declared. A declaration looser than its source, a lower level or a mask that keeps more, is refused, and the node does not start; the message names the state's path. A service's dataset has no approver, so loosening a protection is a change to the state's `@Sensitive`, reviewed with the code. A dataset that must lower one belongs in the [analytics catalog](../data/datasets#sources).
- **The identity and the event time are never protected.** A dataset compares both raw: its `identity` in id filters and, after the tenant column, as the tie-breaker of every list, page and cursor, its `eventTime` as the order of FIRST and LAST metrics. A dataset whose `identity` or `eventTime` names a column it declares `sensitive`, at either level, a column its source protects, or a column with a sensitive field inside or above it, is refused, and the node does not start; the message names the column, its role and the sensitive field. An application's `QuerySchemaSource` bean that protects either column fails each query of the dataset with `500 wow.query.failed`, naming it. Name a column that holds no sensitive value. The analytics catalog refuses such a definition too ([Datasets and the Analytics Catalog](../data/datasets)).
- **A protected tenant column still ends an order.** An identity is unique within its tenant alone, so a list or a page across tenants orders tied rows by the tenant column too, and `any`, `first` and `last` choose by it, even where the declaration, the source or a dataset policy protects that column. Its raw value is not shown, a filter or a sort that names it is refused as on any protected column, and so is a cursor, whose position holds it; but the order of tied rows still tells a caller who reads across tenants which of them share one.
- **A document column is not read.** A field masks a column whole, never one value inside it, so a dataset that reads a document column holding a protected value is refused. Read the value from its own column, as `_state_flat` holds it.
- **A schedule's command is in every aggregate's events.** A schedule's event (`wow.schedule.ScheduleSet`) holds the command it will send, whole, and any decision may schedule any command, one of another context's included, so no schema bounds what it holds. The `events` document of `_state_events` and the `body` document of `_events` therefore always hold a protected value, `confidential`, and a dataset that reads either is refused, whatever the aggregate's state and events hold.
- **A table of no state needs `"lineage": "none"`.** Wow cannot tell what an operator's own view, a join's result, another service's table or a table of no Wow service holds. A dataset over one states `"lineage": "none"`, its author's assertion that the table holds no value a state marks `@Sensitive`, and is masked only where it declares `sensitive`. Over a table the sink writes Wow can tell, so `none` over one with a protected column is refused, and the node does not start. Wow tells what a table holds only when its dataset backend reads the sink's tables from the service's Manifest, as the ClickHouse backend does when the Manifest is a resource of the application. Without a Manifest, or with dataset bindings of the application's own, a dataset of `none` over a sink table is served as declared, unchecked here and against the scope and binding checks below, and the node logs it once. Without it the dataset is served unavailable: its queries are answered `409 wow.query.dataset-unavailable`, and the node logs why when it starts.

## Rows of an aggregate with an access policy

A dataset whose rows are each of one aggregate names that aggregate in its scope, with the column holding each row's aggregate id:

<!-- sample: fragment -->

```json
"scope": { "tenant": "tenant_id", "access": { "aggregate": "shop.order", "id": "order_id" } }
```

When the aggregate has an access policy ([Write an access policy](./ownership#write-an-access-policy)), the policy's `read` decides the rows, in place of the owner and space columns:

- **By what the aggregate is now.** A row shows exactly when the caller may read its aggregate as it is now, whatever the row recorded when it was written. On ClickHouse these are the attributes of the aggregate's newest commit in the sink's `<context>__<aggregate>__state`, in the database the sink writes to, so a transfer or a changed attribute shows in the dataset once the sink has written that commit. An attribute a later version of the service declares gets its column on `_state` (`access_<name>`) when that version's sink starts, but each row keeps the attributes it was written with, so it has no value in an aggregate's newest row until that version's access walk stamps the row, once the last node of the earlier version has stopped ([Replay](../operate/replay#access-attributes)), or until the aggregate's next commit.
- **All of an aggregate's rows or none.** The policy's whole predicate is decided on the aggregate, never on a row's own columns, and every operation of the dataset (a list, a page, a count, an aggregation) reads the same rows.
- **No attributes, no rows.** A row is hidden from every caller the policy restricts when the warehouse holds no attributes of its aggregate: an aggregate the sink has not written yet. A policy that grants a caller every aggregate reads every row.
- **Services and trusted code.** A service reading as itself and trusted in-process code are read by no access policy, bounded by the tenant, as for any query.

The id column is a `String` column, and the aggregate one of the service's: a dataset bound to an aggregate the service does not have is refused. Over a table the ClickHouse sink writes, where the node knows it ([Protection](#protection)), a binding of the table's aggregate names its id column, `aggregate_id`: another column would read each row by another aggregate's attributes, and is refused. A dataset over the table of an aggregate read through an access policy is bound to that aggregate: one that binds none, or another aggregate, would read the rows without the policy, and is refused, so the node does not start. Such an aggregate is one with a policy among the service's, which the node holds whether it hosts the aggregate or the policy names it (`accessPolicy(aggregate = …)`), or one whose Manifest declares access attributes. Bound, it is served only by a node that hosts the aggregate, and the refusal says so on a node that does not. Over the table of an aggregate the node does not host, declaring no attribute, that no policy the node holds names, the node cannot see a policy, and the binding is the author's to declare. An aggregate without an access policy leaves the rows to the owner and space columns, as for any dataset.

## Where the rows come from

Datasets are served when a dataset backend is wired: ClickHouse's, with `wow-clickhouse` on the class path and `wow.clickhouse.endpoint` set or a ClickHouse `Client` bean, or PostgreSQL's, with `wow-postgres`, a `DataSource` bean and `wow.postgres.dataset.enabled: true`. The ClickHouse sink, switched on by `wow.clickhouse.sink.enabled: true`, writes each published aggregate's commits to tables a dataset reads, such as `<context>__<aggregate>__state_flat`, the current states with the state's scalar fields as columns ([ClickHouse](../operate/clickhouse)).

## Query it

| Request | Answers |
| --- | --- |
| `POST /wow/dataset/<context>/<dataset>/query` | A query of the dataset |
| `GET /wow/dataset/<context>/<dataset>/query` | Its capability descriptor |
| `GET /wow/dataset` | The datasets the caller sees |

The body is a query of the [Query Language](../reference/query-language): a buyer's sales by status, say, is an `aggregate` grouped by `status` with a sum of `totalAmount`. Each caller reads only the rows of its own tenant, owner and space. In Kotlin, `QueryApi.of(caller).datasets(DatasetName.of(context, dataset), rowType)` runs the same queries.

`wow.query.dataset.max-concurrent` (8) bounds how many dataset queries a node runs at once, under a bulkhead of their own, so analytics never take the warehouse the sink is writing to; a query beyond it waits briefly, then answers `429 wow.query.busy`. A dataset that is served but cannot be queried now, such as one whose publication from a subscribed catalog asks for a protection this node cannot read, answers `409 wow.query.dataset-unavailable`, and an unknown one `404 wow.query.dataset-not-found`. On cold start before the sink creates a known aggregate table, an empty event log answers an exact `0`, whereas a log that already holds commits marks answers with `Wow-Rebuilding: true` over HTTP and `exact: false` on counts and pages until the sink creates the table.

A float column may hold `NaN` or an infinity, which is no number an answer can carry. Any query that reads one — in a returned record, a filter comparison, a sort, a `terms` or `histogram` group, an aggregation metric (plain or expression, including `first`/`last` ordering and per-metric filters), or a cursor position — fails with `500 wow.query.failed` naming the offending field, group, or metric, on every backend before `having` or `limit` can drop it (when sorting by an indexed float column with `limit`, the store may stop after the leading finite rows without visiting a later non-finite row). Rows excluded by a non-float filter, tenant, or access policy are not read and do not fail the query. Computed arithmetic over finite inputs that overflows a double still follows [the expression overflow rule](../reference/query-language#search-and-expressions).

To serve such rows, read them through a view that turns the value into `NULL`, `ifNotFinite(ratio, NULL) AS ratio` on ClickHouse or `CASE WHEN ratio IN ('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8) THEN NULL ELSE ratio END AS ratio` on PostgreSQL, and declare the column `"nullable": true`.

## Datasets across services

A dataset that joins the tables of several services, or that analysts define and review without a release, belongs to the analytics catalog, which publishes each version as a ClickHouse view. Its own nodes serve it, and those of each service that subscribes with `wow.query.dataset.catalog.enabled: true` ([Datasets and the Analytics Catalog](../data/datasets)).
