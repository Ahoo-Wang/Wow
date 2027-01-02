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
| `identity` | Column uniquely identifying a row within its tenant: target of `id` filters and, after the tenant column, the tie-breaker for every list, page, and cursor. Non-temporal string and integer keys support `id`/`ids` filters (integer keys match canonical ASCII integer text `0` or `-?[1-9][0-9]*`; non-canonical strings match no rows), while decimal and temporal identities still order rows and refuse `id`/`ids` filters. A `cursor` or `stream` that reads two rows sharing one cursor position (the same tenant, identity and sort values) fails instead of skipping one, as unmerged `__state` rows read without `FINAL` can: declare an identity unique to each row, or none. Must never be a sensitive column ([below](#protection)) |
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

- **Declarations can only tighten:** A dataset field may raise sensitivity or reveal fewer characters, while loosening protection below its source refuses startup. Lowering protection requires changing `@Sensitive` in code review or using the [analytics catalog](../data/datasets#sources).
- **`identity` and `eventTime` are never protected:** Both are compared raw (for id filters, tie-breaking, and `FIRST`/`LAST` metrics), so pointing either at a sensitive column refuses startup.
- **Document columns holding sensitive values cannot be read:** Masks apply whole-column, never inside JSON documents. Expose scalar columns from `_state_flat` instead; `events` on `_state_events` and `body` on `_events` are always treated as `confidential` and refused.
- **Non-state tables require `"lineage": "none"`:** Asserts a custom view or non-Wow table holds no `@Sensitive` state values (refused on known sink tables that have protected columns; omitting `lineage` on an unknown table serves `409 wow.query.dataset-unavailable`). See [Masking and Visibility](../reference/masking-and-visibility#dataset-and-ai-tool-visibility-alignment) for full lineage invariants.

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
- **Services and trusted code:** A service identity (`Caller.service`) bypasses access policies while remaining within its tenant. `NodeQueryApi.trusted()` has no caller and reads across **every** tenant—filter by tenant explicitly whenever returning rows to a caller (`SubscriptionContext.queries` inside handlers is pinned to the commit's tenant).
- **Binding guardrails:** The id column must be `String` and the aggregate must belong to this service. Over a known ClickHouse sink table ([Protection](#protection)), binding the table's aggregate must reference `aggregate_id` (other columns are refused). Any dataset over the table of a policy-protected aggregate—one with a service policy (`accessPolicy(aggregate = …)`) or Manifest access attributes—must bind to that aggregate or startup is refused, and once bound is served only by nodes hosting that aggregate. A dataset file over the table of an aggregate of this service that the node does not host is refused at startup whatever it declares, since only the hosting node knows whether a policy governs that aggregate: serve it from a node that hosts it. Aggregates without an access policy fall back to standard owner/space scoping.

## Where the rows come from

Datasets activate automatically once a dataset backend is wired:

- **ClickHouse:** `wow-clickhouse` on the class path with `wow.clickhouse.endpoint` (or a ClickHouse `Client` bean). Enable the sink with `wow.clickhouse.sink.enabled: true` to populate tables like `<context>__<aggregate>__state_flat` ([ClickHouse](../operate/clickhouse)).
- **PostgreSQL:** `wow-postgres`, a `DataSource` bean, and `wow.postgres.dataset.enabled: true` ([PostgreSQL datasets](#postgresql-datasets)).

## PostgreSQL datasets {#postgresql-datasets}

PostgreSQL dataset serving is **off by default** (`wow.postgres.dataset.enabled: false`) so services using PostgreSQL for event sourcing and ClickHouse for analytical datasets do not conflict at startup. Turn it on when a service exposes read-only datasets directly over PostgreSQL tables or views:

<!-- sample: fragment -->

```yaml
wow:
  postgres:
    dataset:
      enabled: true
      schema: analytics
      metadata-ttl: 30s
      max-offset-window: 5000
      fetch-size: 128
```

- **What they read:** Any existing read-only PostgreSQL table or view named in `"storage": { "table": "orders" }` (resolved in `wow.postgres.dataset.schema`, `public` by default) or schema-qualified as `"storage": { "table": "analytics.orders" }`. When both ClickHouse and PostgreSQL dataset backends are enabled on the same node, every dataset file must also declare `"backend": "postgres"` or `"backend": "clickhouse"` inside `storage` (other unknown `storage` properties are refused at binding).
- **Lineage & masking:** PostgreSQL datasets have no automatic Manifest lineage lookup, so declare `"lineage": "none"` (otherwise the dataset is served as unavailable with `409 wow.query.dataset-unavailable`) and declare any `sensitive` masks explicitly on the dataset's fields.
- **`wow.postgres.dataset.data-source`:** Optional Spring `DataSource` bean name; uses the sole `DataSource` bean when unset.
- **`wow.postgres.dataset.metadata-ttl`:** How long column metadata read from `pg_catalog` is cached (default `1m`; `0` reloads on every read).
- **`wow.postgres.dataset.max-offset-window`:** Maximum `offset + limit` reachable by an offset `paged` query (default `10000`; set to `0` to remove the storage bound so only the query budget applies). Prefer `cursor` pagination for deep scans.
- **`wow.postgres.dataset.fetch-size`:** JDBC rows fetched per round trip for streamed lists (default `256`).
- **`wow.postgres.operation-timeout`:** Default `30s`, shared with PostgreSQL event-sourcing stores (log, snapshots, leases, checkpoints). For datasets it bounds `pg_catalog` metadata reads, while dataset queries themselves are bounded by their query budget timeout.

## Enterprise dataset policies {#dataset-policy-resolver}

Layer 3 enterprise policies let a host integrate an external policy decision point (such as CoSec data policies) on top of source aggregate access policies (Layer 1 declarative rules and Layer 2 service policies). Register one or more `DatasetPolicyResolver` Spring beans—the host composes them automatically via `DatasetPolicyResolver.allOf(...)`:

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import org.springframework.context.annotation.Bean

@Bean
fun enterpriseDatasetPolicy(): DatasetPolicyResolver = DatasetPolicyResolver { caller, _, _ ->
    if (caller.hasRole("analyst") != true) {
        DatasetPolicyDecision.deny()
    } else {
        DatasetPolicyDecision.of(
            rowFilter = AccessPredicate.Comparison.of(
                AccessAttribute.single<Any, String>("region", String::class.java),
                AccessOperator.EQUAL,
                listOf("us-east"),
            ),
            columnActions = mapOf(
                "customer_phone" to ColumnAction.MASK,
                "customer_ssn" to ColumnAction.DENY,
            ),
            minGroupCount = 10,
        )
    }
}
```

Every `DatasetPolicyDecision` is **strictly narrowing-only**—it can never loosen tenant scoping, source aggregate policies, or static `@Sensitive` schema masking:

- **Row filter (`rowFilter`):** Always intersected via `AND` with source aggregate policies (`DatasetPolicyDecisions.intersect`). Returning `DatasetPolicyDecision.deny(code)` rejects the read immediately (`403 wow.auth.forbidden` by default).
- **Per-column actions (`columnActions`):** Applies `ALLOW`, `MASK` (non-comparable; preserves static mask shape or masks text to `***` / non-text to `null`), `REDACT` (`null` or omitted), or `DENY` (barred from projection, filtering, sorting, and aggregation). Composition always takes the stricter action (`DENY > REDACT > MASK > ALLOW`), static schema sensitivity stays underneath, and any non-`ALLOW` action targeting an unknown column fails closed by refusing the read.
- **Minimum group size (`minGroupCount`):** Optional k-anonymity threshold (`>= 1`). Above `1`, it refuses row-level reads (`SINGLE`, `LIST`, `PAGED`, `CURSOR`, `STREAM`) and window metrics (`TOTAL`, `RUNNING`, `PREVIOUS`, `RANK`), normalizes `COUNT` answers below `minGroupCount` to `0` (`exact: false`), and hides any `AGGREGATION` group (or ungrouped row) computed from fewer than `minGroupCount` matching records (keep `minGroupCount` at or below `wow.query.budgets.*.count-limit`, or set `count-limit` to `0`). When multiple resolvers run, the effective threshold is `max` of their `minGroupCount` values.
- **Services and trusted reads:** A service identity (`Caller.service`) bypasses `DatasetPolicyResolver` (Layer 3) while remaining within its tenant and retaining static schema masking. `NodeQueryApi.trusted()` has no caller, bypasses Layer 3, and reads across **every** tenant (filter by tenant yourself; static masking still applies unless `revealed()` is used; `SubscriptionContext.queries` inside handlers is pinned to the commit's tenant).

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

## Read datasets a peer hosts {#read-datasets-a-peer-hosts}

A service without a dataset backend reads a dataset from the service that hosts it: list the dataset under that peer's `wow.peers.<context>.datasets` *(experimental in 10.0)*. The Analytics Catalog hosts every dataset it publishes:

<!-- sample: fragment -->

```yaml
wow:
  peers:
    analytics-catalog:
      contract: manifest
      url: http://analytics-catalog:9097
      datasets: ["*"]
```

`QueryApi.of(caller).datasets(…)` and a handler's `context.queries.datasets(…)` then query that peer over HTTP, in the peer's own `mode`.

- **Entries:** `*` for any dataset, `<context>.*`, or `<context>.<dataset>`; the most specific one names the host. An entry of another form, or one listed twice, refuses the start.
- **Routing:** A dataset the node serves itself is always read in the node, even when it is hidden from the caller, unavailable (`409`), or its gateway failed to rebuild. A dataset listed under the node's own context also stays local (not read from a peer). Any other goes to its listed host, else to the peer of its own context, else it is refused. `trusted()` queries never leave the node.
- **Rows and sensitive values:** The host decides which rows the caller sees, and which services may read (`wow.callers.<service>.reads`). A handler reads the tenant of its commit. The Analytics Catalog shares no `DISPLAY` value (`wow.query.sensitivity.display-shared: false`), so a `revealed()` read of it is refused with `403`.
- **While the host is down:** A query fails with `wow.peer.unavailable`; a subscription waits and handles the commit once the host is back.

## Subscribe to an analytics catalog {#subscribe-to-an-analytics-catalog}

Datasets joining tables across multiple services—or authored and approved by analysts without shipping code—belong in the **Analytics Catalog**, which publishes each version as a ClickHouse view ([Datasets and the Analytics Catalog](../data/datasets)). A service with the `wow-clickhouse` dataset backend connected to the catalog's ClickHouse warehouse (with `SELECT` access on `wow_datasets` and on the underlying source tables the published views read) can serve catalog datasets locally by adding `me.ahoo.wow:wow-analytics-catalog-client` *(experimental in 10.0)* and enabling `wow.query.dataset.catalog.enabled: true` (a node with only the PostgreSQL dataset backend refuses ClickHouse catalog publications):

<!-- sample: fragment -->

```yaml
wow:
  query:
    dataset:
      precedence: file-first
      catalog:
        enabled: true
        endpoint: http://analytics-catalog:8087
        channel: stable
        app: retail-web
        contexts: [shop]
        tags: [retail]
        poll-interval: 30s
        reconcile-interval: 5m
        request-timeout: 10s
        lkg-path: /var/lib/wow/catalog-lkg.json
        headers:
          Authorization: "Bearer ${CATALOG_FEED_TOKEN}"
```

- **A query plane and dataset backend are required:** A node that enables the subscription refuses to start when the query plane is off (`wow.query.enabled: false`) — turn `wow.query.enabled` on or disable the subscription — or when no dataset backend is active, in which case the service should disable the subscription and [read the datasets from a hosting peer](#read-datasets-a-peer-hosts) instead.
- **Selection (`channel`, `app`, `contexts`, `tags`):** Sent as query parameters on `GET /analytics-catalog/publications`. `channel` defaults to `stable`. `app`, `contexts`, and `tags` are all OR-matched selectors against each dataset's `distribution.targets` (with `app` additionally choosing any matching `appOverrides` version): omitting all three receives every published dataset, while setting any selector excludes datasets whose `distribution.targets` do not match it. Send credentials required by the catalog's publication route via `headers` ([The Analytics Catalog Console](../operate/analytics-catalog-console#who-may-do-what)).
- **Polling & reconciliation (no SSE):** The subscriber polls `GET /analytics-catalog/publications` over HTTP every `poll-interval` (default `30s`) in bounded cursor pages (`limit`, `after`, and `next`, requesting 50 datasets per page with `request-timeout`, default `10s`, bounding each page) using incremental `since` cursors—incremental polls already deliver `RETIRED` withdrawal tombstones for retired, retargeted, or unmapped-channel datasets. Every `reconcile-interval` (default `5m`; `0` makes every poll a full one) it performs a full reconciliation without `since`. All pages of a sync are collected before anything is applied so a failure, timeout, cancellation, repeated page token, or feed exceeding 1,000 pages never applies a partial sync or overwrites LKG; the next poll restarts from page 1. Direct callers may pass `limit` (`1..100`, counting datasets read) and `after` (the previous page's `next` token); omitting both is answered whole when at most 100 dataset snapshots are read (before target filtering) and refused with `400` otherwise. The catalog refuses every page of a full feed while its `Dataset` snapshots are rebuilding or behind. A node that has already synced polls incrementally in the same round. On a cold start it loads the LKG snapshot first, and incremental polling begins with the next poll. In both cases the full reconciliation stays due until the catalog answers it. A poll fails and changes nothing when any page lacks the channel, the cursor, the `incremental` flag, or `next` (`null` or a non-blank token), is for another channel, switches mode mid-pagination, or is incremental where a full one was asked for. When an answer, full or incremental, holds a publication that names no dataset on any page, the node applies the ones it can name, removes no dataset merely for being absent, and makes the next poll a full one.
- **Cold-start fallback (`lkg-path`):** When set, each synced snapshot is persisted atomically at `<lkg-path>.<digest>` (where `<digest>` is the first 16 hex digits of the selection URL's SHA-256, excluding `headers` and endpoint user info). If the catalog is unreachable at startup, the node loads the last-known-good snapshot and serves those datasets immediately. Nothing is saved from an answer that holds a publication naming no dataset.
- **Name conflicts (`wow.query.dataset.precedence`):** Controls collisions between local file datasets (`META-INF/wow/dataset/` or `config-directory`) and catalog publications of the same `<context>.<dataset>` name: `file-first` (default, file wins), `catalog-first` (catalog replaces file while published, restoring the file if the catalog withdraws it), or `reject-conflict` (refuses the duplicate catalog publication).
- **Actuator health (`wowDatasetCatalog`):** Exposed beside `wow` whenever `wow.health.enabled` is on:
  - `OUT_OF_SERVICE` (`reason: initial catalog sync pending`) before the first sync finishes;
  - `UP` once synced, LKG persistence is healthy, and no dataset listener commit has failed, reporting `datasets` count, any `refused` dataset names, and cumulative `commitFailures` if earlier commits failed;
  - `DEGRADED` (`commitFailures`, `failedCommits: {<dataset>: <exception class>}`, `datasets`, and any `refused` dataset names) when synced and LKG persistence is healthy, but a dataset listener failed during commit — every poll makes the change again: failed puts and withholds also request a full poll, while removals, the dropping of a withheld dataset, and `catalog-first` file restorations are retried without one; the status clears back to `UP` once a subsequent mutation commits cleanly;
  - `DEGRADED` (`degraded: lkg-persist-failed`, `lkgPersistFailure: <exception class>`, `datasets`, and any `refused` dataset names) when synced but the last LKG snapshot write failed — persistence is retried on every subsequent successful poll and clears back to `UP` once a write succeeds (verify that `wow.query.dataset.catalog.lkg-path` points to a writable location);
  - `DEGRADED` (`degraded: catalog-unreachable`, `servingLkg`, `datasets`, `savedAt` when LKG is loaded, any `refused` dataset names, and `lkgPersistFailure` if the last LKG write failed before the catalog became unreachable) while polls fail and the node continues serving previously synced or LKG datasets, or while polls succeed incrementally because the catalog is reachable but refuses the full feed due (its snapshots are rebuilding or behind);
  - `DEGRADED` (`degraded: catalog-feed-incomplete`, `datasets`) while the last answer holds a publication that names no dataset; every poll is a full one until an answer names them all;
  - `DOWN` (`degraded: catalog-unreachable`) when polls fail and the node has neither synced nor LKG datasets to serve.

## Federated dataset BFF {#federated-dataset-bff}

When a UI or analytical workspace queries datasets served by multiple Wow services (for example, local governed service datasets alongside the Analytics Catalog), the **Wow Insights** server provides a federated dataset BFF configured under `wow.bff.datasets.*` *(experimental in 10.0; see [Wow Insights › Federated Dataset BFF](../data/insights#federated-dataset-bff) and [Module Configuration](../reference/module-configuration#wow-bff-datasets) for the full contract)*:

<!-- sample: fragment -->

```yaml
wow:
  bff:
    datasets:
      prefix: /api/datasets
      timeout: 30s
      connect-timeout: 5s
      upstreams:
        ordering: http://ordering-service:8080
        catalog: http://analytics-catalog:8087
```

- **Directory aggregation & path rewriting:** `GET /wow/dataset` (with optional `?tag=<tag>` and `ETag`/`304` support) queries every configured upstream concurrently and rewrites each entry's `path` to `{prefix}/{upstream}/wow/dataset/...` (`prefix` defaults to `/api/datasets`, starting with `/` and without a trailing `/`). Requests to `{prefix}/{upstream}/wow/dataset` and any subpath beneath it are proxied transparently; `connect-timeout` (default `5s`) bounds TCP connection establishment, and `timeout` (default `30s`) bounds each directory fetch, the wait for a proxied response's head, and each pause between reads of a streamed response body.
- **Precedence on duplicate names:** `upstreams` is an ordered map—when two upstreams answer with the same dataset `name`, **the upstream listed first wins** among those that answered. Each upstream must be a Wow service itself (chaining another dataset BFF is not supported).
- **Partial outages & caller refusals:** When some upstreams fail to answer while at least one succeeds, `GET /wow/dataset` returns the available datasets alongside a `missing` array naming the degraded upstreams and omits `ETag`. Upstreams that refuse the caller (`401`/`403`) are not placed in `missing`; if no upstream returns a listing, the BFF answers `403` when every upstream refused the caller, one of them with `403`, else `401` when one answered `401`, and otherwise `503 wow.peer.unavailable`. When `upstreams` is empty, `GET /wow/dataset` returns an empty dataset list.
