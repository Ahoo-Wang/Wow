# Wow Analytics Catalog (`analytics-catalog-service`)

> **Incubating:** artifacts are unpublished and container images may evolve across minor releases until the dataset and analytics modules reach stable.

The **control plane of Wow's governed analytics platform**. Instead of maintaining brittle external ETL jobs and hand-synced BI permissions, the Analytics Catalog turns ClickHouse tables populated by Wow's ClickHouse Sink (and reviewed analyst tables) into **versioned, access-controlled, automatically masked datasets** — with zero runtime coupling to the write or query data plane.

## What it does

- **Automatic lineage & masking (`wow_catalog`):** adopts tables written by trusted ClickHouse Sink writers, inheriting every `@Sensitive` column mask and `AccessPolicy` attribute automatically. Masking can only be tightened without explicit approver sign-off.
- **Pure SQL compilation (`DatasetCompiler`):** compiles wide-table definitions — tenant-keyed joins (or reviewed shared dimensions), typed JSON sub-paths via `wow_catalog.path_types`, `LEFT ARRAY JOIN` / rollup unnests, and `FINAL` deduplication — into versioned ClickHouse views (`wow_datasets.ds_<context>_<name>_<digest>_v<N>`).
- **Decoupled data plane:** the ClickHouse Sink and dataset query nodes never call the catalog on the hot path. Query nodes watch published dataset snapshots (`DatasetPublicationWatcher`, incremental every 5 s / full reconcile every 5 m) or subscribe to `/analytics-catalog/publications` with `wow-analytics-catalog-client` (keyset-paginated via `limit`, `after`, and `next` so cold start and full/incremental syncs stay bounded, with incremental `RETIRED` withdrawal tombstones when a dataset is retired, retargeted away, or removed from a channel) and serve `/wow/dataset/<context>/<name>/query` under tenant/scope/`AccessPolicy` rules and the dataset bulkhead (`wow.query.dataset.max-concurrent`, default 8).
- **Safe schema evolution & governance:** source schema changes trigger `DatasetRecompilation` (auto-republishing compatible views, flagging `NEEDS_REVISION` and returning `409 wow.query.dataset-unavailable` if protection or types break, or scheduling a 5-minute retry when ClickHouse gives no verdict). Supports dual-control approvals, channel/app version pinning (pins advance off versions that would weaken protection; a dropped view is recreated for its pin, which moves, or is refused when new, only if ClickHouse refuses the view), instant rollback, and 7-day delayed view cleanup after retirement (which also clears pending publication requests).
- **Actionable rows (`REFERENCE`):** columns referencing Wow aggregates expose direct, caller-authorized aggregate commands in the console.

## Modules

| Module | Gradle project | Contents |
| --- | --- | --- |
| [`api`](api) | `:analytics-catalog-api` | `analytics-catalog` context commands, events, and values for `source` and `dataset` |
| [`domain`](domain) | `:analytics-catalog-domain` | `Source` and `Dataset` aggregates, trust rules, lineage checks, and `DatasetCompiler` |
| [`server`](server) | `:analytics-catalog-server` | Spring Boot host (`:8087`), ClickHouse catalog sync watcher, RBAC, and console hosting |
| [`client`](client) | `:analytics-catalog-client` | Published as `wow-analytics-catalog-client`: the publication feed's messages, and the subscription a service adds to serve the catalog's datasets |
| [`console`](console) | `wow-analytics-catalog-console` | Data-owner React console ([console/README.md](console/README.md)) |

## Key commands & platform roles

| Command | Roles | Effect |
| --- | --- | --- |
| `DraftSource`, `ReviseSource`, `ReviewSourceSensitivity` | `editor`, `admin` | Draft analyst tables, declare tenant/owner/space/reference columns, and review column sensitivity (Wow tables may only tighten) |
| `MarkSourceReviewed` | `approver`, `admin` | Mark an initial source sensitivity review complete (requires `If-Match`) |
| `ApproveSource`, `ApproveSensitivityChange` | `approver` | Approve analyst sources and explicit sensitivity-lowering changes (each requires `If-Match`; `ApproveSensitivityChange` requires non-empty `keys`) |
| `DraftDataset`, `ReviseDataset`, `PublishDataset`, `RollbackDataset`, `RetireDataset` | `editor`, `admin` | Author, compile, publish, roll back, or retire dataset versions (views dropped 7 d after retirement) |
| `ConfigureDatasetDistribution`, `PromoteDatasetChannel` | `editor`, `admin` | Pin published dataset versions to channels and applications |
| `ApproveDatasetPublication`, `RefuseDatasetPublication` | `approver` | Decide gated publications (each requires `If-Match`; required under `require-publication-approval`, or when computing/filtering/joining sensitive columns or `REFERENCE_ONLY` sources) |
| `SyncSource`, `RecompileDataset`, `DropDatasetViews` | *Internal (`@InternalCommand`)* | Automated catalog sync, source-change recompilation, and retired-view cleanup (`404` on public port) |

Platform roles (`analytics.catalog.admin`, `analytics.catalog.approver`, `analytics.catalog.editor`, `analytics.catalog.viewer`) apply only in tenant `(platform)` — callers from any other tenant holding a platform role are refused ([Platform roles](https://wow.ahoo.me/operate/security#platform-roles)).

## Run locally (JDK 21)

From the repository root (build `console` first if you want the UI served at `http://localhost:8087`):

```bash
./gradlew :analytics-catalog-server:run --args='--wow.clickhouse.endpoint=http://localhost:8123 --wow.analytics.catalog.trusted-writers.default=shop'
```

Swagger UI: `http://localhost:8087/swagger-ui.html`

Key settings (`wow.analytics.catalog.*`): `connection` (`default`), `databases`, `trusted-writers.<account>`, `refresh-interval` (`30s`), `watch.enabled`, `datasets.database` (`wow_datasets`), `datasets.retention` (`7d`), `datasets.serving.enabled`, `require-source-approval`, and `require-publication-approval`. Readiness waits for the initial full publication sync, which requires `Dataset` snapshots that are neither rebuilding nor behind (resolving any parked entry lets the node become ready), and exports `wow.analytics.catalog.datasets.{sync.age,publication.lag,refused}`.

## Learn more

- [Datasets and the Analytics Catalog](https://wow.ahoo.me/data/datasets) — end-to-end governance workflow
- [The Analytics Catalog Console](https://wow.ahoo.me/operate/analytics-catalog-console) — deployment, RBAC, and operations
- [Wow Insights](../insights) — tenant-facing BI consumption portal for published datasets
- [Console development & E2E tests](console/README.md)
