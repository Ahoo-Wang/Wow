---
title: Datasets and the Analytics Catalog
description: Define governed cross-service wide tables over ClickHouse with automatic sensitivity lineage, access policies, versioned views, channel pinning and zero catalog-downtime impact.
---

# Datasets and the Analytics Catalog

Cross-service analytics is where governance usually breaks: teams hand-write SQL views across ClickHouse tables, forget to mask `@Sensitive` fields, drop row-level `AccessPolicy` rules, or accidentally join rows across tenants.

The **Analytics Catalog** (`platform/analytics/catalog`, incubating in 10.0 on ClickHouse) replaces ad-hoc SQL views with governed, versioned datasets:

- **Automatic protection & access lineage:** Columns inherit `@Sensitive` masking and aggregate `AccessPolicy` enforcement from `wow_catalog`; unauthorized `LEFT` joins mask only the joined columns instead of distorting primary totals.
- **Tenant-safe joins by construction:** Every join must pair tenant columns (except approver-reviewed shared dimensions), and definitions use a constrained expression language—never raw SQL.
- **Versioned views & zero-DDL distribution:** Each publish compiles a ClickHouse view (`ds_<context>_<name>_<digest>_v<N>`). Pinning `stable`/`canary` channels or rolling back simply switches a version number.
- **Flexible consumption (local subscribers vs. remote consumers):** Subscribed services (adding `implementation("me.ahoo.wow:wow-analytics-catalog-client")` with `wow.query.dataset.catalog.enabled: true`, off by default, plus a local ClickHouse dataset backend) cache publications ahead of time (and optionally on disk via `lkg-path`) and answer queries directly without calling the catalog, surviving catalog downtime. Services without a local dataset backend (for example `wow.clickhouse.dataset.enabled: false`) can instead query catalog-hosted datasets remotely by listing the catalog under `wow.peers.<context>.datasets` ([Read datasets another service hosts](../guide/datasets#read-datasets-a-peer-hosts)); remote consumers depend on the catalog at query time.

For a dataset over a single service's own tables, declare it in a JSON file inside that service instead ([Publish Datasets from a Service](../guide/datasets)). To expose published datasets to business tenants in a self-service BI portal, deploy [Wow Insights](./insights).

```mermaid
flowchart LR
    CH[("ClickHouse<br>Sink Tables & wow_catalog")] --> Src["Governed Sources<br>Wow or Analyst Tables"]
    Src --> Def["Dataset Definition<br>Joins · Rollups · Columns"]
    Def -->|Publish & Approve| View[("Versioned View<br>ds_…_vN")]
    Def --> Pub["Distribution<br>stable · canary · per-app"]
    Pub -->|HTTP Stream| Nodes["Catalog & Subscribed<br>Service Nodes"]
    Nodes -.->|Direct Query| View
    Nodes --> Portal["Wow Insights · Workbench<br>DatasetClient"]
```

## Sources

Every table and view in the warehouse's configured databases is a source with id `<connection>:<database>:<table>`. Two kinds exist:

- **Wow Sink tables** describe themselves in `wow_catalog` (written by the ClickHouse sink): their aggregate, tenant/owner/space columns, expected ClickHouse columns (`columns`), sensitivity marks, and whether an `AccessPolicy` governs their rows. The catalog adopts rows only from trusted writers (`wow.analytics.catalog.trusted-writers.<account>`) whose table UUID and column types match. Protection can only tighten automatically; lowering a Wow table's protection requires an approver (`ApproveSensitivityChange`, naming the pending `keys` and the source's version via `If-Match`).
- **Analyst tables** are drafted from their warehouse columns (`DraftSource`), configured with scope columns and aggregate references (`ReviseSource`)—or declared a shared dimension (`tenantless`) that any tenant may join—reviewed for string sensitivity (`ReviewSourceSensitivity`), and marked reviewed by an approver or admin (`MarkSourceReviewed`, with `If-Match`).

A service's own local dataset files inherit the same protection from its Manifest, but have no approver: declarations can only tighten protection, and tables outside the service's state require `"lineage": "none"` ([Protection follows the source](../guide/datasets#protection)). Datasets that lower a protection or join across services belong in the catalog.

<details>
<summary>Governance invariants & troubleshooting for <code>wow_catalog</code> sources</summary>

- **Trusted writer & table shape:** The catalog adopts a `wow_catalog` row only from a trusted writer when the table UUID matches and every listed column exists with the same type (in any order; an empty column list is refused). Datasets may read only columns listed in the adopted row. A trusted writer's newer refused row still tightens sensitivity, records the refusal on the source, and stops serving (`409`) while its access rule differs; a superseded release's late row cannot restore a differing access rule until running nodes agree (up to about an hour after the older release stops). The catalog reads only a `wow_catalog` whose `writer` column is `MATERIALIZED currentUser()` on a `ReplacingMergeTree` (as created by the sink); other shapes fail sync. Each account's last row per content is read (older `wow_catalog` tables created before `writer` entered the sorting key may drop one on merge until migrated to a new database; see [`wow_catalog`](../operate/clickhouse#wow-catalog)).
- **Access-policy safety for analyst sources:** Any `wow_catalog` row stating that an access policy governs a table's rows is honoured for an analyst source regardless of writer. No analyst may draft such a table; an existing analyst source receiving such a row cannot be reviewed or approved, and datasets reading it move to `NEEDS_REVISION` and return `409 wow.query.dataset-unavailable`. Each writer's last row counts; a row that omits the policy flag (for example from a sink node with `wow.query.enabled: false`) is treated as policy-governed unless the same writer has a row that states otherwise, and so is a row of a `wow_catalog` format this catalog does not support, which it never adopts. Recreating a table or emptying `wow_catalog` does not lift a refusal.
- **Diagnosing affected tables:** Query each writer's last row with `SELECT database, table, writer, argMax(access, written_at) AS says, argMax(format, written_at) AS format FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default' OR format != 1`. Then either serve the dataset from the owning service ([Rows of an aggregate with an access policy](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)), or adopt the table as a Wow source from a matching trusted writer's newer row and revise the dataset. Never delete stale rows by hand: when an old account wrote a stale row, let a trusted writer refresh its row so the stale row falls outside the adopted row's write time (a restart rewrites only rows whose definition or table UUID changed or that are older than the 15-minute refresh interval). For `Distributed` tables, use the underlying table as the Wow source (and list the local table's database in `wow.analytics.catalog.databases`: a `Distributed` table over an unconfigured database is refused as `UNSUPPORTED`); links between `Distributed` tables in configured databases are tracked automatically, and a plain view is held to what `wow_catalog` says of every table it reads, through other views too: an analyst's view over a Wow table is refused whatever that table's `wow_catalog` row says. Tables of an engine outside `MergeTree`-family, `Memory`, `Log`-family, `Distributed` and views (forwarding engines such as `Merge`, `Buffer`, `Alias`, `StorageProxy`, `LiveView`, `WindowView`, and external or lookup engines such as `Dictionary`, `Join`, `URL`, `PostgreSQL`), and a view that reads one, a table function, a dictionary or `Join` lookup, a table outside the configured databases or one the catalog's account cannot see (`GRANT SHOW TABLES` on it), are refused as `UNSUPPORTED` (read the underlying table, or copy external rows into a `MergeTree` table), whereas materialized-view `TO` tables, executable UDFs or renamed copies require reviewer inspection. With `wow.analytics.catalog.watch.enabled: false`, existing analyst sources are refused only on review or approval.

</details>

## Define a dataset

A definition declares aliased `sources`, optional `rollups` (pre-aggregated one-to-many sources so joins never double-count primary totals), `joins`, `columns`, `filters`, and a `subject` (the source whose tenant, owner and space each row inherits; a rollup cannot be the subject):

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

Post this as `DraftDataset` to `POST /analytics-catalog/dataset/<context>.<name>/draft-dataset`, and update drafts with `ReviseDataset`. The catalog validates every source, column, join key and expression before accepting the definition:

- **Tenant-safe joins:** Joins must pair whole tenant columns (`<alias>.<column>`) unless the joined source is an approver-reviewed shared dimension. Other join keys may reference a whole column (`<alias>.<column>`), a declared JSON sub-path (`<alias>.<column>.<path>`), or an unnested array field on either side (subject to `wow_catalog.declared_paths` and sensitivity rules). Referencing a right-hand unnest alias wraps the right-hand source in a pre-unnest subquery with inner `ARRAY JOIN` before `ON` (dropping empty arrays rather than emitting blank match rows). Join keys use typed extraction only when both sides are integer; otherwise JSON text keys (including rollup keys sourced from JSON text) are wrapped in `nullIf(..., '')` so missing keys yield `NULL` and never false-match on `'' = ''`. `kind` defaults to `INNER`; `LEFT` yields `null` on missing matches.
- **Unmatched rows on restricted joins (`allowUnmatched`):** On a join, `allowUnmatched` (default `true`) counts only for a `LEFT` join with `accessMode: RESTRICT` onto a Wow source or a rollup of one: `true` keeps subject rows that have no match on the right and drops rows whose matched right row the caller may not read; `false` drops both unmatched rows and unauthorized matches. On analyst sources, `allowUnmatched` has no effect (use `INNER` to drop unmatched rows).
- **Unnests (`unnests`):** Expand a JSON array into one row per element with `{ "alias", "from": "<alias>.<column>[.<path>]" }`; `from` may reference a source or an earlier unnest, never a rollup. Top-level unnests compile to `LEFT ARRAY JOIN` (keeping a row with empty fields when the array is empty and wrapping nullable `LEFT`-join parents in `ifNull(..., '')`); unnests inside a rollup or right-hand pre-unnest subquery compile to inner `ARRAY JOIN`, dropping empty arrays. ClickHouse's former analyzer (`enable_analyzer = 0`) refuses two `ARRAY JOIN`s in one `SELECT`, so where a `SELECT` would have two, each unnest is expanded in a subquery of its source instead, with the same rows. When `wow_catalog.path_types` is present, references crossing an un-unnested array are refused (referencing the array container itself, such as `length(o.state.items)`, remains allowed), and unrelated parallel unnests that would form a Cartesian product are refused unless linked by a join key or top-level `AND` equality filter. Every element is a row of its own, so an `identity` that leaves out any top-level unnest is refused: combine the subject's key with a value of each unnest that is never null, as in the example below, or omit `identity` (unnests inside a rollup need none). Binding cannot see the data: where an array holds the same value twice, or a plain 1:N join repeats the subject, rows still share an identity, and a `cursor` or `stream` that reads two of them with the same sort values fails instead of skipping one.
- **Rollups (`rollups`):** Pre-aggregate a 1:N source before joining onto the subject so 1:N rows do not multiply subject totals: `groupBy` (must include the source's tenant column unless the source is a shared dimension, which has none), `metrics` (`SUM`, `COUNT`, `MIN` or `MAX` over `from` or a scalar `expression` such as `if(item.kind = 'CREDIT', -item.amount, item.amount)`; only `COUNT` may omit both; `SUM` rejects non-numeric columns, untyped JSON text paths and non-numeric expressions; an integer `SUM` adds up in 128 bits, or 256 for wider inputs, unsigned when its inputs are, so a total of 64-bit integers never wraps around), optional `filters` over its own source (or inner `unnests`), and optional inner `unnests`. A join onto a rollup keys on its `groupBy` keys. All references across `unnests`, `groupBy`, `filters` and `metrics` (including condition branches and `COUNT` arguments) propagate sensitivity and trigger approval when sensitive. A rollup produces one row for each combination of its `groupBy` keys: a join that leaves a `groupBy` key out gives the subject one row for each value of that key, so a sum or count over the subject counts it several times and `identity` names several rows (a plain join to a source with many rows repeats the subject in the same way). Join on every `groupBy` key or leave the extra key out of the rollup; omitting a key is refused unless `identity` is omitted or references every omitted key (over a `LEFT` join, compute the key as non-null such as `ifNull(toString(pay.region), '')`; for a policy-governed rollup, join as `INNER`, or `LEFT` with `accessMode: RESTRICT` and a non-null expression such as `ifNull(...)`) and requires publication approval naming the omitted keys.
- **Predefined KPI metrics (`metrics`):** Named KPI aggregations offered on the dataset (`name`, `kind`, optional `field`, `quantile`, `filter`, `title`, `description`, `semantic`, `group`). `kind` is one of the nine `DatasetMetricKind` values: `COUNT`, `SUM`, `AVG`, `MIN`, `MAX`, `DISTINCT_COUNT`, `STDDEV`, `VARIANCE` or `PERCENTILE`. `COUNT` takes no `field`; every other kind requires a declared dataset column `field`. `PERCENTILE` requires a `quantile` strictly between `0` and `1` (other kinds refuse `quantile`). An optional `filter` holds a column `field` and either `value` or `values` (not both). Neither `field` nor `filter.field` may reference a sensitive column.

Example of `allowUnmatched`, `rollups` and `metrics` inside an order-grain `definition` (where `crm__customer__state` is a Wow source governed by an `AccessPolicy`):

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

Example of top-level `unnests` (expanding an order's line items to one row per item, where `item.id` is unique within its order; `ifNull` keeps the identity non-null for the row of an empty array):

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

- **Lineage-tracked columns & expressions:** A column reads `<alias>.<column>`, a JSON sub-path `<alias>.<column>.<path>` (for Wow tables, only paths declared in `wow_catalog.declared_paths`, with `{key}` matching typed map keys), or a safe single-row `expression` (arithmetic, comparisons, boolean logic, `in`, `between`, `is null` and an allowlisted set of ClickHouse scalar functions—nothing that reads other rows, tables or server state). When `wow_catalog.path_types` is present on a `__state` source, scalar JSON sub-paths extract with their declared ClickHouse types (`Nullable(Int64)` for `int32`/`int64`, `Nullable(Int256)` for unbounded integers, `Nullable(Decimal(76, 38))` for `decimal`, `Nullable(Float64)` for other numbers, `Nullable(Bool)` for booleans, and `Nullable(String)` for strings: a missing path and a JSON `null` both read as `NULL`, never as `''`).
- **Protection & key constraints:** Any column derived from a sensitive value inherits its sensitivity; lowering it requires an approver. The subject's `tenant_id`, `owner_id` and `space_id` follow their source too (a dataset whose `tenant_id` is protected cannot use cursors or resumable streams). Neither `identity` nor `eventTime` may be a protected column (unless explicitly lowered with approval). Query nodes key a dataset on its scope columns (`tenant_id`, `owner_id`, `space_id`) and `identity`, which must be single non-null values: publishing refuses any view where a key column is `Nullable`, `LowCardinality(Nullable)`, `Dynamic`, `Variant` or `Array(...)` before creating it (or drops it if created; note that `if(isNull(x), '', x)` stays `Nullable` in ClickHouse—use `ifNull(...)` or `coalesce(...)` to produce a non-null type), and binding refuses any `identity` or `eventTime` that reads, directly or through another join, a `LEFT`-joined policy-governed source or rollup under `MASK_COLUMNS` (join it as `INNER`, or with `accessMode: RESTRICT` and a non-null expression such as `ifNull(...)` for `identity`, or drop it).
- **Access policies enforced across joins and rollups:** A Wow table whose aggregate has an `AccessPolicy` is always read under that policy:
  - As the `subject` or an `INNER` join, the policy filters rows.
  - As a `LEFT` join, unauthorized rows stay in the result with that source's columns masked to `null` (so primary totals stay accurate), unless `accessMode: RESTRICT` is set to drop the row. The columns of every source or rollup whose `LEFT` join keys on it are masked with it. A definition filter, an `INNER` join, or a governed `LEFT` join with `RESTRICT` that reads a masked source is refused: set `accessMode: RESTRICT` on the masked join, or make it `INNER`.
  - A **rollup** of a policy-governed source outputs one row per group and shows the group's totals only to callers allowed to read *every* row in that group (`LEFT` blanks the rollup's columns for others; `INNER`/`RESTRICT` drops the row).
  - A joined Wow table **without** a policy (`access: default`), or a rollup of one, is held to its own owner and space boundary in the same way, by its `access_owner` and `access_space` columns: the dataset's own `owner_id` and `space_id` are the subject's alone. As the `subject`, such a table is read by the dataset's scope.
  - Join an aggregate's current state (`_state` or `_state_flat`): a history table (`_state_events`, `_events`) has no access columns, and an analyst table with an owner or space column has no rule to hold its rows to, so either is joined only with `accessMode: REFERENCE_ONLY`.
  - `REFERENCE_ONLY` bypasses the joined source's access (requires an approver and forbids sensitive columns from that source).
  - Declarative policies travel in `wow_catalog`; code-based policies ask the owning service at query time, any of its nodes. When none answers, the whole query is refused, usually with `wow.peer.unavailable`, a `LEFT` join's too: its columns are masked only where the service denies the caller or this node has no identity of the caller to send. Tables without access attributes/columns (or written by nodes with `wow.query.enabled: false`) are refused—serve those from a dataset file bound to the aggregate on the owning service instead ([Rows of an aggregate with an access policy](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)). See [When a changed rule applies](../guide/ownership#when-a-changed-rule-applies) for how soon a changed rule or code policy takes effect on datasets served by the catalog and subscribed services.

<details>
<summary>ClickHouse expression precision, typed JSON sub-paths, nullability, case-folding & writer-liveness details</summary>

- **Typed JSON sub-paths & decimal precision:** Comparing a typed numeric JSON path with non-numeric text (such as `''`) or calling `nullIf(num, '')` is refused at bind time because missing JSON numbers already read as `NULL`. `state_numbers` stores exact text for top-level flat columns only (`_state_flat` / `o.total`): reading any `decimal` through a JSON sub-path (`o.state.total` or nested `item.amount`) passes through ClickHouse's JSON parser and loses precision beyond ~15 significant digits (reference the flat column when exact >15-digit top-level decimals are needed). On untyped JSON paths without `path_types`, `MIN`/`MAX` compare lexicographically as text.
- **Exact decimals & wide integers in expressions:** Expressions compute using the nearest `Float64` for decimals over 38 digits (`BigDecimal`), whereas direct column selection and conversions (`toDecimal64(o.total, 2)`, `toString(o.total)`, `concat(o.total, ' CNY')`) preserve every digit. Non-computing selectors (`ifNull`, `coalesce`, `nullIf`, `if`, `multiIf`, `greatest`, `least`) also stay exact when every branch is a matching-scale decimal, integer literal or `null` (`ifNull(o.discount, 0)` is exact; `ifNull(o.discount, 0.5)` is `Float64`; mix with integer columns via `toFloat64(o.points)`). Integer `+`, `-` and `*` that may need more than 64 bits compute in 256 and wrap around only past that; beside a double they compute as `Float64`, and beside a decimal exactly as `Decimal256`, so `o.supply * o.price` needs no cast. Beside a `Dynamic` value integers compute as written and may wrap around. ClickHouse has no common type for a `UInt256` column and a signed integer: in a choice, write `toFloat64(...)` around one of them. Guard against division by zero with `o.a / nullIf(o.b, 0)` so queries never fail on `NaN`/`Infinity` ([Query it](../guide/datasets#query-it)).
- **Nulls & Unicode case-insensitive text:** In definition `filters`, `not`, `!=` and `not in` retain rows whose value is `null` (unlike query `expression` filters, which never match missing values). `containsIgnoreCase`, `startsWithIgnoreCase` and `endsWithIgnoreCase` take a quoted literal as their second operand and use Unicode simple case folding (so `λόγος` contains `σ` and `Maſſe` starts with `mas` consistently across backends).
- **Competing writer liveness window (45 minutes):** Even when the adopted `wow_catalog` row says `default`, any other writer's last row for that table (or a linked table) within 45 minutes of the adopted row's latest write that claims a policy stops serving (`409 wow.query.dataset-unavailable`, naming the rows in `governedBy`). When rotating sink accounts, add the new account to `wow.analytics.catalog.trusted-writers` and stop the old nodes so their rows age out (up to ~1 hour).

</details>

## Publish and version

`PublishDataset` compiles the definition into the next ClickHouse view in `wow_datasets`, named `ds_<context>_<name>_<digest>_v<N>` (where `<context>` and `<name>` are cut to 64 characters and `<digest>` is the first 32 hex digits of SHA-256 over both the full `<context>.<name>` and the compiled `SELECT`, so views of different definitions never share a name—always read the view name from the publication record rather than constructing it). If ClickHouse refuses the compiled query, the command is refused with its reason (`analytics.catalog.view-failed`) before any approval is requested, and no version is published. Catalog nodes reload publications (incremental every 5s, full every 5m) and mark ready only after loading; subscribed services poll every 30s (`wow.query.dataset.catalog.poll-interval`).

| Command | Does |
| --- | --- |
| `PublishDataset` | Compiles and publishes the definition as the next version |
| `ApproveDatasetPublication`, `RefuseDatasetPublication` | Decides a publication waiting on an approver (requires `If-Match`; compiles and publishes the requested definition under its requested title as it compiles at approval time; refused if the definition no longer compiles, its view cannot be created, or new approval reasons emerged since the request—publish, or roll back, again to re-request) |
| `RollbackDataset` | Re-serves an earlier version if it still compiles identically today (recreating its view if dropped), or publishes it as the next version / requests approval |
| `ConfigureDatasetDistribution`, `PromoteDatasetChannel` | Pins a published version to a channel (`stable`, `canary`) or a single app without recompiling it (recreating its view if it was dropped after retirement), provided it still compiles with matching source types and no weakened protection. The first promotion to a channel other than `stable` also pins `stable` to the current version, and is refused before any view is created when no query node can read that version |
| `RetireDataset` | Stops serving queries and clears any pending publication approval request (requesting again after retirement remains valid); views drop after the retention period (7 days default), before which republishing restores the dataset |

A publication requires an approver when it computes from, filters on, joins on or groups a rollup by sensitive values; joins a rollup without all of its `groupBy` keys (when `identity` is omitted or references every omitted key); expands an array whose length is protected; lowers protection; uses `REFERENCE_ONLY`; or when `wow.analytics.catalog.require-publication-approval: true` is enabled (`require-source-approval: true` similarly gates every source on `ApproveSource`). Both switches are off by default. An approval publishes the requested definition (under its requested title) as it compiles against the sources at that moment—no request-time compilation digest is recorded, so a changed compilation result is not by itself a reason to refuse; approval is refused when the definition no longer compiles, its view cannot be created, or it now takes an approver for a reason the request did not give. Every approver decision (`MarkSourceReviewed`, `ApproveSource`, `ApproveSensitivityChange`, `ApproveDatasetPublication`, `RefuseDatasetPublication`) must carry `If-Match` naming the record version it was decided over (missing or `*` answers `428 analytics.catalog.version-required`, a stale version `412`), and `ApproveSensitivityChange` requires a non-empty `keys` list. Adopting a `wow_catalog` row that changes a source's governance attributes (access policy rule, scope columns, role, aggregate, service, ownership, or switching from an analyst source to a Wow source) resets its `ApproveSource` approval while normal schema or revision updates keep it.

## When a source changes

When a source changes, the catalog recompiles every published dataset that reads it. After a start of the catalog service it recompiles all of them, and once more 15 minutes later, since an upgrade may hold a source to more than the release that published a dataset did:

- **Compatible change (same output columns & types, no new approval needed):** Automatically publishes the next version (for example, a stricter mask).
- **Incompatible or approval-triggering change:** Marks the dataset `NEEDS_REVISION`. The previously published version keeps serving as long as its view still returns its published columns, every source column it reads still has its original ClickHouse type (including `Nullable`), its definition is not now refused for a reason other than a missing or under-review source (while a source is missing or under review, the other sources are still compared), no new approval is required (such as a partial rollup `groupBy` join published without approval), and its protection is no weaker than today's definition. Otherwise its queries answer `409 wow.query.dataset-unavailable` until republished, approved or the source recovers; each version is judged on its own, so a channel or application pinned to another version that still meets these conditions keeps serving when the current version stops. A version that query nodes cannot read is refused when it is published or pinned (`analytics.catalog.definition-invalid`).
- **Transient warehouse unavailability (no verdict):** If ClickHouse is unreachable, overloaded, timed out or out of memory while recompiling, exposed datasets stop serving immediately (`NEEDS_REVISION`, `409`) while unexposed datasets keep serving as before, and the catalog schedules a 5-minute `RecompileDataset` retry without blocking sibling datasets. Publishing, approving, rolling back and pinning a version answer `503 wow.storage.unavailable` for the same transient failures. Only an error ClickHouse itself gives a statement counts as its refusal of a view: any other failure (such as a proxy's error page) fails the command and leaves the dataset as it was, except that an exposed dataset still stops serving.

Why strict type checking matters: ClickHouse silently casts view output to the view's creation-time type (for example truncating `2.75` to `2` when an `Int` evolved to `Double`). The catalog records each version's `sourceColumns` and typed JSON sub-paths (`wow_catalog.path_types`) and stops serving (`409`, naming the column or path and both types) rather than returning silent wrong numbers—including when a JSON sub-path switches between untyped text and a typed number or boolean; republishing the dataset compiles a fresh view with the new types.

<details>
<summary>Channel pin movement, analyst views & watcher notes</summary>

- **Analyst-created ClickHouse views:** The catalog inspects the columns and typed JSON sub-paths of the source named in the definition, not those of the tables behind an analyst's own ClickHouse view. A custom SQL view can be an `ANALYST` source (for shapes outside declarative definitions, such as `UNION ALL`) only over tables no trusted `wow_catalog` row describes: a view over a Wow table is refused, since it would drop that table's owners, spaces and masks. Place such views in a dedicated views database rather than inside a Sink database so rebuilding a Sink database never drops them, and recreate any affected ClickHouse view first before republishing ([Rebuild the warehouse](../operate/clickhouse#rebuild-the-warehouse)).
- **Watcher disabled:** With `wow.analytics.catalog.watch.enabled: false`, the catalog stops polling table metadata and will not detect source type changes.
- **Automatic pin advancement:** Channel and application pins are re-validated on every source change, publication and rollback. If a pinned older version would now weaken protection, change row scoping, read a changed source column type or fail compilation for reasons other than a missing/under-review source (while a source is missing or under review, the other sources are still compared), the pin automatically advances to the currently served version (`DatasetDistributionConfigured`). The publication or rollback that ends a retirement recreates the view of every version still pinned, which may have been dropped by then: the pin stays, and advances only if ClickHouse refuses the view. Pinning or promoting a version whose view was dropped recreates it too, and is refused (`analytics.catalog.view-failed`) if ClickHouse refuses it. To re-pin an older definition under current protection rules, run `RollbackDataset` and pin the resulting version. Pins created before 10.0.0 are validated at the same triggers and on the next `PublishDataset`.
- **Incremental feed withdrawals:** On incremental `since` polls of `GET /analytics-catalog/publications` (a service route in the catalog's Manifest and OpenAPI document), retired datasets as well as datasets that no longer match the subscriber's targets or have no version on the requested channel emit a `RETIRED` withdrawal tombstone carrying only the dataset name (no table, schema or access policy), so subscribers drop them immediately without waiting for the next full reconciliation.

</details>

## Query a dataset

Every published dataset answers the same [Query Language](../reference/query-language) and capability descriptor (`GET` / `POST /wow/dataset/<context>/<name>/query`) as snapshots—from HTTP, Kotlin (`QueryApi.of(caller).datasets(…)`), TypeScript (`DatasetClient`), [View Engine](../typescript/view-engine/) (`<QuickTable />`, `<QuickAnalysis />`, `createWowViewApp`), or [Wow Insights](./insights).

- **Scope:** Each caller sees only rows matching its own tenant, owner and space (plus any aggregate `AccessPolicy`). An owner-scoped, ungoverned dataset without a declared owner column is closed to owner-scoped callers and to unstated ownerless callers alike — only stated tenant-level callers read it (datasets bound to an `Ownership.TENANT` aggregate or governed by a primary-source `AccessPolicy` follow that tenant or policy instead). A dataset whose subject is a shared dimension is served tenantless (readable by the default tenant and cross-tenant callers reading it).
- **Read-only with aggregate references:** Datasets have no commands of their own; reference columns link rows back to the owning aggregate so an app's view can declare commands against the owning service.
- **Bulkhead isolation:** Dataset queries run under their own per-node bulkhead (`wow.query.dataset.max-concurrent`, 8), answering `429 wow.query.busy` when saturated so analytics never starve the ClickHouse sink. Unknown datasets answer `404 wow.query.dataset-not-found`.
- **Streaming & pre-materialization:** A resumable `stream()` reads 500-row keyset chunks (`wow.query.stream.chunk-size`), where each chunk is a separate ClickHouse query and chunks do not form one snapshot. Streaming tens of thousands of rows over a live multi-database catalog view repeats its `GLOBAL JOIN` and `FINAL` merges on every chunk and holds bulkhead permits shared with interactive queries. For large batch scans over non-policy-governed data, materialize into a dedicated `MergeTree` target table ordered by `(tenant_id, <identity>)` in a separate analytics database (for example via a scheduled Refreshable Materialized View) and register that target table as an `ANALYST` source. Low-frequency (daily or hourly) atomic swaps work cleanly with `CatalogWatcher` (updating `table_uuid` with a no-op recompilation when columns stay unchanged), whereas per-minute swaps would append `SourceTableChanged` and trigger `RecompileDataset` fan-out on every refresh. Never materialize a source governed by an `AccessPolicy`, because row-level access rules are not preserved in a derived analyst table.

## Roles

| Role | May |
| --- | --- |
| `analytics.catalog.admin` | Everything an editor does, marking sources reviewed, managing connections and trusted writers; cannot approve |
| `analytics.catalog.approver` | Review sources, accept lowered protection, approve sources and decide publications |
| `analytics.catalog.editor` | Draft and revise sources and datasets, publish, roll back and retire |
| `analytics.catalog.viewer` | Read the catalog |

All four are platform roles valid only in tenant `(platform)` ([Platform roles](../operate/security#platform-roles)). Querying a published dataset needs none of these roles—only the serving node's query policies. A service that subscribes to the publication feed needs one of them ([Who may do what](../operate/analytics-catalog-console#who-may-do-what)). Configuration lives under `wow.analytics.catalog.*` (see [`platform/analytics/catalog` README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog)), console usage in [The Analytics Catalog Console](../operate/analytics-catalog-console), tenant BI consumption in [Wow Insights](./insights), and 9.x migration in [Platform Services](../migrate/platform).
