# Analytics catalog

**Incubating**: its artifacts are unpublished, and its image, published with every pre-release, may change without a deprecation cycle until the dataset and analytics modules are released stable. The analytics catalog service,
the control plane of the analytics platform, in place of the 9.x `dataset-registry/`, which stays until the 9.x cleanup. The data plane (the Sink's writes, the dataset queries) never calls it on its own path.

The data-source catalog is the warehouse's own metadata: every table or view of the configured databases is one source,
its id `<connection>:<database>:<table>`; the connection has an engine type (`clickhouse`, the one 10.0 implements). A table the Wow ClickHouse Sink keeps is described by its `wow_catalog` row,
adopted only from a trusted writer and only while the table's uuid and columns match; an analyst's table is drafted
from `system.columns` and reviewed. A dataset is a wide table over the sources: its definition names the
sources under aliases, the joins that bring them in (each keyed on the tenant, unless the joined source is a shared
dimension an approver reviewed), the columns (a source's value, `<alias>.<column>[.<path>]`, or an expression of the
functions the catalog allows), the filters and the subject, whose scope the rows take; each column's protection
follows its lineage. Each version compiles to one ClickHouse view, `ds_<context>_<name>_<digest>_v<N>`, the digest of
the exact id telling apart ids that read the same once made safe (`DatasetCompiler`, a
pure function: a source whose engine merges rows read through `FINAL`, by the columns the dataset reads of it, a left join's empty side `NULL`, JSON text sub-paths typed from `wow_catalog.path_types` (or `JSONExtractString` when untyped/text, with `nullIf(..., '')` guarding non-integer JSON text join keys), outer `LEFT ARRAY JOIN` unnests, inner `ARRAY JOIN` rollup unnests and right-hand pre-unnest join subqueries, scalar rollup metric expressions, every name quoted and every text escaped). Publishing creates the version's view
in `wow_datasets` (the only DDL the catalog runs); every node of the service reads the publications from the datasets'
snapshots (`DatasetPublicationWatcher`: what changed every 5 seconds, everything every 5 minutes) and serves the current
version under `/wow/dataset/<context>/<name>/query`, each value masked as its sources say. Those queries are the data
plane's: they need no catalog role, only the node's query policies (each caller reads its own tenant's, owner's and
space's rows), and run under the dataset bulkhead (`wow.query.dataset.max-concurrent`, 8). A Wow table whose aggregate
has an access policy is read under that policy, by its access columns, which the view carries hidden; of a rollup it
carries those of every row a group adds up, and shows what the group comes to only to a caller who may read each. A definition that
reads one whose `wow_catalog` row lists no access attributes, whose columns lack them, or whose row does not say whether
a policy decides its rows, is refused and a published one stops serving. So does one
whose adopted row says it has none, while a row within the liveness window of the adopted row's latest write says a policy decides the rows, whoever wrote it, or,
once no trusted row describes the table, does not say. A column whose source
declares it a reference (or a Wow table's `aggregate_id`) is declared `REFERENCE` to that aggregate, so a row's action
goes to the service that owns it. A retired dataset's views are
dropped 7 days later. A change of a source recompiles the datasets that read it (`DatasetRecompilation`): what compiles
with the same columns (names and types) from source columns of the same types is published as the next version (stricter
masking, another rendering); anything else (no longer compiling, columns that would change, a source column of another
type, a new approval) marks the dataset `NEEDS_REVISION`. Its published version goes on serving while its view still
gives the columns it was published with, its source columns have the types they had (`DatasetArtifact.sourceColumns`),
and it protects no less than its definition would today; once one does not hold, queries are answered 409
`wow.query.dataset-unavailable` ("needs revision"; the problems are in the dataset's state and the log) until the dataset
is published again or its sources come back. A version that does not say which types its source columns had, which an
earlier release candidate published, is served to no one.

| Module | Contents |
| --- | --- |
| `analytics-catalog-api` | Context `analytics-catalog`, the `source` and `dataset` aggregates' commands, events and values |
| `analytics-catalog-domain` | Aggregates `Source` and `Dataset`, the `WarehouseCatalog`, `TrustedWriters`, `KnownAggregates` and `DatasetSources` ports, the trust rules, the definitions' checks and lineage |
| `analytics-catalog-server` | The service: the ClickHouse catalog, the watcher that syncs changed tables, roles and routes |

## Commands

| Command | Who | Effect |
| --- | --- | --- |
| `DraftSource` | editor, admin | Drafts an analyst's table from its columns; refused for a table with a trusted `wow_catalog` row, or with any row that says an access policy decides its rows, its own or one of a table a `Distributed` definition links to it |
| `ReviseSource` | editor, admin | Declares an analyst's tenant, owner and space columns and its references to known aggregates, or that it is a shared dimension (`tenantless`) |
| `ReviewSourceSensitivity` | editor, admin | Records each value's protection; a Wow source's values are only tightened |
| `MarkSourceReviewed` | approver, admin | Draft → reviewed, once the tenant column (or a shared dimension) is declared and every string column reviewed, and no `wow_catalog` row says an access policy decides the table's rows |
| `SyncSource` | the watcher (internal) | Reads the table and its `wow_catalog` rows again; adopts a trusted row |
| `ApproveSensitivityChange` | approver | Accepts the lower protection a Wow source's row now gives the pending values |
| `DraftDataset` | editor, admin | Drafts the dataset `<context>.<name>` from a definition checked against the catalog |
| `ReviseDataset` | editor, admin | Replaces the dataset's definition, checked again |
| `PublishDataset` | editor, admin | Compiles the definition as the next version and creates its view; queries then read it |
| `RollbackDataset` | editor, admin | Switches queries back to an earlier version when its definition compiles today as it was published (its view created again if gone); otherwise publishes that definition as the next version, or requests it of an approver |
| `ConfigureDatasetDistribution`, `PromoteDatasetChannel` | editor, admin | Says who receives the dataset and pins published versions to channels and applications; an older version is pinned only when a publication of its definition today would protect no more, and its source columns have the types they had |
| `RetireDataset` | editor, admin | Stops the queries; the views are dropped after the retention (`DropDatasetViews`, scheduled, internal) |
| `ApproveDatasetPublication`, `RefuseDatasetPublication` | approver | Decides a publication that takes an approver: every one with `require-publication-approval`, and any that computes from, filters, joins or groups a rollup by sensitive values, expands an array protected as a whole, joins a source with `REFERENCE_ONLY`, or lowers a protection |
| `ApproveSource` | approver | With `require-source-approval`, lets the datasets read a reviewed or adopted source; ends what a sync recorded of a Wow table's policy row once no row says so |
| `RecompileDataset` | the catalog (internal) | Compiles a published dataset again after a source changed (or once after publication to catch a concurrent source change), and moves a channel or an application pinned to a version its sources protect more now, or whose source columns have other types now, to the version served |

The internal commands (`@InternalCommand`) are the catalog's own: its watcher, its recompilation saga and a retirement's schedule send them in process, and the public port answers their routes `404`. The watcher syncs each changed table every `refresh-interval` and every table when the node starts, including each table the catalog holds a source of that the warehouse no longer lists, so a table dropped while the catalog was down is marked missing.

Roles: `analytics.catalog.admin` (connections, trusted writers), `analytics.catalog.approver` (reviews and
sensitivity changes), `analytics.catalog.editor` (an analyst's own sources), `analytics.catalog.viewer` (reads).
They are platform roles: they count only for a caller of the tenant `(platform)`, and a caller of another tenant that
holds one is refused on every request (Operate › Security, Platform roles).

## Run

```bash
./gradlew :analytics-catalog-server:run --args='--wow.clickhouse.endpoint=http://localhost:8123 --wow.analytics.catalog.trusted-writers.default=shop'
```

Swagger UI: http://localhost:8087/swagger-ui.html

`wow.analytics.catalog.*`: `connection` (`default`), `databases` (`wow.clickhouse.database` when empty),
`trusted-writers.<account>` (the contexts it is trusted for; the catalog warns of any other account that holds `INSERT` on a
`wow_catalog`, when its own may `SELECT` from `system.grants` and `system.role_grants`), `refresh-interval` (30s), `watch.enabled` (on).
`wow.analytics.catalog.datasets.*`: `database` (`wow_datasets`; the account needs `CREATE DATABASE`, `CREATE VIEW` and
`DROP VIEW` there), `retention` (7d), `serving.enabled` (on), `refresh-interval` (5s), `reconcile-interval` (5m). The approval switches,
`require-source-approval` and `require-publication-approval`, are off by default. A node that serves
the datasets is ready (`/actuator/health/readiness`) once it read the publications; its metrics are
`wow.analytics.catalog.datasets.sync.age`, `wow.analytics.catalog.datasets.publication.lag` and
`wow.analytics.catalog.datasets.refused`.
