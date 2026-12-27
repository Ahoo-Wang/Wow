---
title: Publish Datasets from a Service
description: Declare a dataset over a service's warehouse tables in a file, scope its rows to their callers, mask its fields, and query it like a snapshot model.
outline: deep
---

# Publish Datasets from a Service

Turn your service's warehouse tables into governed, BI-ready analytical endpoints with a single JSON file—zero hand-written SQL controllers and zero duplicated security rules. Datasets inherit `@Sensitive` masking and aggregate access policies straight from your service's Manifest, enforce caller tenant/owner/space scoping automatically, and speak the exact same unified Query Language as snapshot models. (For cross-service datasets managed without a release, see the [Analytics Catalog](../data/datasets).)

## Declare a dataset

Place a JSON file named `<context>.<dataset>.json` on the class path under `META-INF/wow/dataset/`. *(The dataset file format is experimental in 10.0; a 10.x minor release may change its keys or structure.)* Here is how eShop's ordering service exposes sales over its flattened ClickHouse orders view:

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
| `title` | Human-readable dataset name |
| `identity` | Column uniquely identifying a row within its tenant: target of `id` filters and, after the tenant column, the tie-breaker for every list, page, and cursor. Non-temporal string and integer keys support `id`/`ids` filters (integer keys match canonical ASCII integer text `0` or `-?[1-9][0-9]*`; non-canonical strings match no rows), while decimal and temporal identities still order rows and refuse `id`/`ids` filters. Must never be a sensitive column ([below](#protection)) |
| `eventTime` | Default column for relative-time filters and ordering key for `FIRST`/`LAST` metrics. Must never be a sensitive column either |
| `scope` | Columns mapping each row's `tenant`, `owner`, and `space` so callers only see rows in their scope. Scope key columns must be non-temporal strings or integers (boolean, decimal, float, and temporal scope keys are refused at binding); integer scope keys match only canonical ASCII integer text (`0` or `-?[1-9][0-9]*`), so non-canonical caller values fail closed with no rows. Use `"tenantless": true` for tables without a tenant column (rows belong to the default tenant; refused on ClickHouse sink tables, which always carry `tenant_id`). Set `access` to enforce an aggregate's access policy ([below](#rows-of-an-aggregate-with-an-access-policy)) |
| `storage` | Backend binding: on ClickHouse, the `table` and optional `deduplicate` (`"NONE"` default, or `"FINAL"` on a merging MergeTree engine or a `Distributed` table whose inspectable local engine merges and whose sharding key names columns of the local sorting key only). Because `<ctx>__<agg>__state` is a `ReplacingMergeTree`, reading it directly without `"deduplicate": "FINAL"` exposes unmerged commits; prefer `<ctx>__<agg>__state_flat` (which already reads `_state FINAL`) or set `"deduplicate": "FINAL"` |
| `lineage` | Protection source: `source` (default) or `none` ([below](#protection)) |
| `fields` | Column definitions (`types`, `nullable`, optional `semantic`, `enum`, `description`). `BigDecimal` maps to `decimal` and `BigInteger` to `integer` with full precision ([ClickHouse](../operate/clickhouse#the-columns-and-the-ddl)); ClickHouse strips trailing fractional zeros (`2.50` returns as `2.5`) |

- **Field-level masking:** A field can declare a stricter mask than its source—e.g. `"sensitive": {"level": "confidential", "keepSuffix": 4}`, or `"redact": true` in place of `keepSuffix` to return `null` (required for confidential numbers, which have no partial text to keep).
- **Runtime overrides:** A file under `<wow.query.dataset.config-directory>/wow/dataset/` (`config/wow/dataset/` by default) takes precedence over the class-path file of the same name, letting operators adjust datasets without rebuilding.

## Protection follows the source {#protection}

Columns inherit their source's `@Sensitive` protection automatically from the service's Manifest—using the same lookup the ClickHouse sink writes into `wow_catalog`—even if the dataset JSON omits `sensitive`. Every `CONFIDENTIAL` column is masked and barred from filtering or sorting just like a snapshot read. See [Masking and Visibility](../reference/masking-and-visibility) for the full cross-surface masking rules.

| Table | Inherited protected columns |
| --- | --- |
| `<ctx>__<agg>__state_flat` | Every flat column whose state property carries `@Sensitive`, masked identically to state reads |
| `<ctx>__<agg>__state` | The same flat columns, plus `state` and `state_numbers` document columns |
| `<ctx>__<agg>__state_events`, `<ctx>__<agg>__events` | `state`, `state_numbers`, `events`, and `body` document columns |
| `<ctx>__<agg>__state_mv`, `<ctx>__<agg>__events_mv` | Same as `_state` and `_events`, which these views populate and read |

Dataset-specific protection rules enforced at startup:

- **Declarations can only tighten:** A dataset field may raise sensitivity or reveal fewer characters, but loosening protection below its source refuses node startup (naming the state path). Because a service dataset has no external approver, lowering protection requires changing `@Sensitive` in code review or using the [analytics catalog](../data/datasets#sources).
- **`identity` and `eventTime` are never protected:** Both are compared raw (for id filters, tie-breaking, and `FIRST`/`LAST` metrics). Naming a sensitive column—or one containing or nested inside a sensitive field—refuses startup. If a custom `QuerySchemaSource` bean protects either column, queries fail with `500 wow.query.failed` naming it. The analytics catalog enforces the same rule ([Datasets and the Analytics Catalog](../data/datasets)).
- **Protected tenant columns still break cross-tenant ties:** Because `identity` is unique only per tenant, cross-tenant lists, pages, and `any`/`first`/`last` still order ties by the tenant column even when protected. Its raw value stays hidden and filtering, sorting, or cursoring on it is refused, though tied row ordering can still reveal which rows share a tenant.
- **Document columns holding sensitive values cannot be read:** Masks apply whole-column, never inside JSON documents, so datasets exposing a protected document column are refused—read the scalar column from `_state_flat` instead.
- **Event document columns are always confidential:** Because any decision can schedule any command (`wow.schedule.ScheduleSet`, even targeting another context), no schema bounds its payload. Thus `events` on `_state_events` and `body` on `_events` are always treated as `confidential`, and any dataset reading them is refused regardless of aggregate fields.
- **Non-state tables require `"lineage": "none"`:** Wow cannot inspect arbitrary operator views, joins, or non-Wow tables; declaring `"lineage": "none"` asserts the table holds no `@Sensitive` state values (applying only masks declared in the dataset). Declaring `none` over a known sink table that has protected columns refuses startup (when the Manifest is present on the ClickHouse backend; without a Manifest or with custom dataset bindings, `none` is served unchecked with a one-time log entry). Omitting `lineage` on an unknown table serves the dataset as unavailable (`409 wow.query.dataset-unavailable`) and logs why at startup.

## Rows of an aggregate with an access policy

When each row belongs to an aggregate governed by an access policy ([Write an access policy](./ownership#write-an-access-policy)), bind the aggregate and its id column in `scope` so the policy's `read` rule replaces owner/space scoping:

<!-- sample: fragment -->

```json
"scope": { "tenant": "tenant_id", "access": { "aggregate": "shop.order", "id": "order_id" } }
```

How access-policy evaluation behaves on datasets:

- **Evaluated against current state:** A row is visible iff the caller may read its aggregate *now*, regardless of historical row values. On ClickHouse, attributes come from the aggregate's latest commit in `<context>__<aggregate>__state`, updating as soon as the sink writes a transfer or attribute change. Newly added attributes receive their `access_<name>` column when the new sink starts, and populate on each row once the version's access walk stamps it after older nodes stop ([Replay](../operate/replay#access-attributes)) or upon the next commit.
- **All-or-nothing per aggregate:** The policy predicate evaluates strictly on the aggregate (never on row columns), and lists, pages, counts, and aggregations all see the exact same row set.
- **No attributes, no rows:** Until the sink writes an aggregate's attributes to the warehouse, restricted callers see none of its rows (callers granted unrestricted read see all rows).
- **Services and trusted code:** Self-service callers and trusted in-process code bypass access policies while remaining tenant-bounded.
- **Binding guardrails:** The id column must be `String` and the aggregate must belong to this service. Over a known ClickHouse sink table ([Protection](#protection)), binding the table's aggregate must reference `aggregate_id` (other columns are refused). Any dataset over the table of a policy-protected aggregate—one with a service policy (`accessPolicy(aggregate = …)`) or Manifest access attributes—must bind to that aggregate or startup is refused, and once bound is served only by nodes hosting that aggregate. A dataset file over the table of an aggregate of this service that the node does not host is refused at startup whatever it declares, since only the hosting node knows whether a policy governs that aggregate: serve it from a node that hosts it. Aggregates without an access policy fall back to standard owner/space scoping.

## Where the rows come from

Datasets activate automatically once a dataset backend is wired:

- **ClickHouse:** `wow-clickhouse` on the class path with `wow.clickhouse.endpoint` (or a ClickHouse `Client` bean). Enable the sink with `wow.clickhouse.sink.enabled: true` to populate tables like `<context>__<aggregate>__state_flat` ([ClickHouse](../operate/clickhouse)).
- **PostgreSQL:** `wow-postgres`, a `DataSource` bean, and `wow.postgres.dataset.enabled: true`.

## Query it

| Request | Answers |
| --- | --- |
| `POST /wow/dataset/<context>/<dataset>/query` | Executes a query against the dataset |
| `GET /wow/dataset/<context>/<dataset>/query` | Returns the dataset's capability descriptor |
| `GET /wow/dataset` | Lists the datasets visible to the caller |

Send any query in the [Query Language](../reference/query-language) (for example, an `aggregate` grouped by `status` summing `totalAmount`). Callers automatically read only rows in their tenant, owner, and space. In Kotlin, run the same queries via `QueryApi.of(caller).datasets(DatasetName.of(context, dataset), rowType)`.

- **Bulkheads & status codes:** `wow.query.dataset.max-concurrent` (default `8`) isolates analytics under its own bulkhead so analytical queries never starve the warehouse sink, returning `429 wow.query.busy` when saturated. Unavailable datasets (e.g., an unrecognized catalog protection) return `409 wow.query.dataset-unavailable`; unknown ones return `404 wow.query.dataset-not-found`. On cold start before the sink creates a known aggregate table, an empty event log returns an exact `0`, whereas a non-empty log marks responses with `Wow-Freshness: rebuilding` (HTTP) and `exact: false` on counts and pages until the table exists.
- **Non-finite floats and PostgreSQL `numeric` (`NaN`, `±Infinity`):** Any query reading a stored `NaN` or infinity—in returned rows, filters, sorts, `terms`/`histogram` groups, metrics (including expressions, `first`/`last` ordering, and per-metric filters), or cursor positions—fails with `500 wow.query.failed` naming the offending field, group, or metric before `having` or `limit` can drop it (indexed float or `numeric` sorts with `limit` may stop early on leading finite rows). Rows excluded by tenant, access policy, or filters on columns that are neither float nor PostgreSQL `numeric` are never read and do not fail. On PostgreSQL, non-finite guards wrap float and `numeric` filter predicates in `CASE` (so an index on that column cannot serve them), evaluate float and `numeric` aggregation metrics through a materialized CTE, and fence guarded ordinary views with `OFFSET 0` (preventing index-order `LIMIT` pushdown across the view). Arithmetic overflow on finite inputs follows [the expression overflow rule](../reference/query-language#search-and-expressions). To serve such columns safely, map non-finite values to `NULL` in a view—`ifNotFinite(ratio, NULL) AS ratio` on ClickHouse, `CASE WHEN ratio IN ('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8) THEN NULL ELSE ratio END AS ratio` for PostgreSQL floats, or `CASE WHEN amount - amount = 'NaN'::numeric THEN NULL ELSE amount END AS amount` for PostgreSQL `numeric`—and declare `"nullable": true`.
- **PostgreSQL temporal values and filter bounds:** Filters on PostgreSQL `date`, `timestamp`, and `timestamptz` columns require lowered comparison bounds to fall from `-4712-01-01T00:00:00Z` (4713-01-01 BC) through `+294276-12-31T23:59:59.999999Z` (date filters compare at millisecond resolution); any filter whose lowered bound falls outside that range—including relative time filters or `gt`/`lte` bounds lowered past the end—is refused with `400 wow.query.invalid` (`storage-unsupported`) instead of binding `-infinity` or failing in PostgreSQL. Stored `'infinity'` and `'-infinity'` values return `"infinity"` and `"-infinity"` in record reads (`list`, `single`, `page`, `cursor`, `stream`) and sort/compare naturally (including `first`/`last` order keys), while date computations (`date-histogram`, `date-part`, `date-diff`) over surviving infinite rows fail with `500 wow.query.failed` naming the group, metric, or column before `having` or `limit` can drop them (`date-diff` refuses an infinite operand even when its other operand is `NULL`, and indexed sorts with `limit` may stop early on leading rows). Typed Kotlin/Java row models (`datasets(name, rowType)`) cannot decode `"infinity"`/`"-infinity"` into an `Instant` property—declare such open-ended columns as `String`, or map infinite values to `NULL` in a view (`CASE WHEN isfinite(valid_to) THEN valid_to END AS valid_to`) with `"nullable": true`. When computing over open-ended tables, filter both ends out (for example, `valid_to gte "0001-01-01T00:00:00Z"` and `valid_to lt "9999-12-31T00:00:00Z"`) or use that view mapping.

## Datasets across services

Datasets joining tables across multiple services—or authored and approved by analysts without shipping code—belong in the **Analytics Catalog**, which publishes each version as a ClickHouse view served by its own nodes and by any service that subscribes: it adds `me.ahoo.wow:wow-analytics-catalog-client` and sets `wow.query.dataset.catalog.enabled: true` ([Datasets and the Analytics Catalog](../data/datasets)).
