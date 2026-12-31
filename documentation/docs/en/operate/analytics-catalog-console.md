---
title: The Analytics Catalog Console
description: Deploy the analytics catalog's console, sign the data owners in, and use it to review sources, publish datasets, approve what needs an approver and act on a dataset's rows.
---

# The Analytics Catalog Console

The **Analytics Catalog** (*Wow Analytics Catalog* in the UI) turns raw ClickHouse event tables into **governed, self-service analytics datasets** without sacrificing domain security:

- **Inherited security lineage:** Every published ClickHouse dataset view automatically inherits tenant, owner, space isolation, and `@Sensitive` masking from its upstream Wow sources.
- **Dual-control governance:** Built-in review and approval workflows protect sensitive columns, protection downgrades, and cross-source joins before any query reads them.
- **Closed-loop row actions:** Data owners can trigger domain commands straight from a dataset row — relayed safely to the owning service under the caller's own credentials and authorized by the owning domain, never bypassing domain invariants.

> [!NOTE]
> The analytics catalog is incubating: each release ships its container image and `wow-analytics-catalog-client`, while its other modules are not published as Maven artifacts ([Platform Services](../migrate/platform#dataset-registry-→-analytics-catalog)).

## How it fits together {#how-it-fits-together}

- **Single-origin console hosting:** The catalog service serves the console SPA directly from its distribution's `ui/` folder. The browser talks exclusively to the catalog's control-plane routes (`/analytics-catalog/…`) and dataset query routes (`/wow/dataset/…`).
- **Server-enforced decisions:** Every catalog mutation is a Wow command authorized and validated by the catalog service. The console fetches `/analytics-catalog/settings` up front so it only enables actions permitted by this deployment and explains why others are disabled.
- **Data-plane row reads:** Dataset rows flow through the node's standard query policies — enforcing tenant, owner, space scoping, and source masking automatically. Reading rows requires **no** catalog role.
- **Safe row-level command relay:** When a dataset column references an aggregate ID, the console offers that aggregate's commands and the catalog relays the chosen command to the owning service under the **data owner's own credentials** (the owning service performs authorization, not the catalog):
  - `@InternalCommand` commands are never offered or relayed (`404` on the owning service's public port; `wow.command.unhandled` from the catalog).
  - Relays require a Manifest-backed peer client (`wow.peers.<context>` with `contract: manifest` and `mode: user`); contexts without one offer no row actions.
  - By default (`wow.peer.mode: service`), the catalog fetches the owning service's Manifest over its **internal port** (`wow.peers.<context>.url` or DNS discovery), keeping `wow.http.manifest.enabled` off on the public port. Under `wow.peer.mode: user`, the owning service must enable `wow.http.manifest.enabled: true`.
  - In Kubernetes, `wow-service`'s default internal `NetworkPolicy` allows pods within the same namespace; if the catalog lives in another namespace, add its pods to each owning service's `networkPolicy.internal.from` (`namespaceSelector` + `podSelector`).

## Deploy it {#deploy-it}

[`deploy/analytics-catalog`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/analytics-catalog) holds Helm values for a two-node deployment on MongoDB (or PostgreSQL via `values-postgres.yaml`), matching the eShop setup ([Kubernetes](./kubernetes)):

1. **Build the image:** Build the console SPA, then the server distribution (bundling the SPA into `ui/`), then the container image.
2. **Provision MongoDB/PostgreSQL and ClickHouse grants:**
   - The catalog never creates ClickHouse tables. Grant its ClickHouse account `CREATE DATABASE`, `CREATE VIEW`, `DROP VIEW`, and `SELECT` on `wow_datasets` (it queries each view for no row before publishing it — existing catalog accounts must be granted `SELECT` on `wow_datasets` before upgrading), plus `SELECT` on every source table its views read.
   - **Grant `wow_catalog` visibility on every configured database:** Run `GRANT SELECT ON <db>.wow_catalog TO <account>` for every database listed in `wow.analytics.catalog.databases` (even databases that do not currently have a `wow_catalog` table). The catalog distinguishes grant-hidden tables from absent tables: without that grant, syncing and grant auditing for `<db>` fail with `ClickHouseCatalogHiddenException` (other configured databases continue syncing). For a `SQL SECURITY DEFINER` `_state_flat` view whose backing `_state` table is not granted `SELECT`, the catalog relies on Sink DDL validation (logging one warning) unless you grant `GRANT SHOW TABLES ON <db>.<ctx>__<agg>__state TO <account>` so it can verify the backing engine without data access; on a cluster with a `Distributed` `_state`, grant `SHOW TABLES` on both `_state` and its local `_state_local` table (zero column or row access) so `DistributedFinal` can verify the local engine, `ORDER BY`, and sharding key.
   - **Protect `wow_catalog` trust boundaries:** Only grant `CREATE TABLE` and `ALTER` on monitored databases — and `INSERT` on `wow_catalog` — to trusted sink accounts listed in `wow.analytics.catalog.trusted-writers`. (While the catalog rejects any `wow_catalog` whose `writer` is not `MATERIALIZED currentUser()` on `ReplacingMergeTree`, an `ALTER` could materialize a plain `writer` column over previously forged rows.)
   - **Automatic grant auditing:** At startup and every 5 minutes (even with `wow.analytics.catalog.watch.enabled: false`), once any configured database contains a `wow_catalog` table, the catalog audits ClickHouse grants and warns about any untrusted account (including roles or administrators — revoke via `REVOKE INSERT ON <db>.wow_catalog FROM <account>`) holding `INSERT` on `wow_catalog` (prefix-wildcard grants are flagged separately; in a cluster only the connected ClickHouse server is audited).
   - **Enable audit visibility:** Grant `GRANT SELECT ON system.grants TO <account>` and `GRANT SELECT ON system.role_grants TO <account>` to the catalog account; without both, **no grant audit runs** (logged once after a `wow_catalog` table appears).
   - **Let cancelled queries be killed (optional):** Grant `GRANT SELECT ON system.processes TO <account>`, plus `GRANT KILL QUERY ON *.* TO <account>` where the server requires it, so that a cancelled dataset query is stopped with `KILL QUERY`. Without them, the first `497` (`ACCESS_DENIED`) logs one `WARN`, later kills are skipped, and `cancel_http_readonly_queries_on_client_close` and `max_execution_time` remain the backstops ([ClickHouse › Datasets](./clickhouse#datasets)).
3. **Run behind CoSec (`cosec` profile):** The CoSec gateway verifies tokens and forwards `CoSec-Identity` while the catalog holds no token secrets. Enforce network policies so *only* the gateway can reach the catalog's HTTP port ([Secure a Deployment](./security#put-the-gateway-in-front)).

The console uses hash routing (`/#/sources`, `/#/datasets`), so no server-side HTML fallback rule is needed.

- **Production memory sizing:** `deploy/analytics-catalog/values.yaml` defaults to `requests.memory: 768Mi` / `limits.memory: 1Gi`. In production clusters with **100k+ events, warehouse sources, or dataset query/compilation volumes**, raise `wow-analytics-catalog-server` to at least **`limits.memory: 2Gi`** (for example, `requests.memory: 1536Mi`, `limits.memory: 2Gi`) to avoid OOM during catalog syncs and concurrent queries ([Kubernetes › Memory](./kubernetes#memory)).

## Who may do what {#who-may-do-what}

Data owners sign in by pasting a CoSec access token (`Authorization: Bearer`). The gateway enforces the token's `aud` (and `cosec-app-id` on app-scoped routes; the console sends no `CoSec-App-Id` header, which CoSec 8 ignores). Any `401` signs the console out with the reason (expired or refused). Callers belong to `(platform)` with no owner, and roles control the control plane:

| Role | Permitted actions |
| --- | --- |
| `analytics.catalog.viewer` | Read sources and datasets |
| `analytics.catalog.editor` | Analyst workflow: draft, revise, and review source protections; draft, revise, publish, roll back, and retire datasets |
| `analytics.catalog.approver` | Mark a source reviewed; approve protection downgrades; approve sources for dataset use; approve or refuse dataset publications |
| `analytics.catalog.admin` | Everything an editor does, plus marking a source reviewed |

- **Platform roles only (`(platform)`):** All four roles apply *exclusively* to `(platform)` principals; any non-platform tenant principal holding one receives `403 wow.auth.forbidden` on every request ([Platform roles](./security#platform-roles)).
- **Control-plane read guard:** Reading sources, columns, protections, and lineage requires at least one of the four roles (`403 wow.auth.forbidden` otherwise). Reading dataset *rows* stays open to authorized data-plane callers without any catalog role.
- **Publication feed:** The services that subscribe poll `GET /analytics-catalog/publications`, a service route in the catalog's Manifest and OpenAPI document. Publications carry the datasets' storage bindings, so the feed needs one of the four roles in `(platform)` (`403 wow.auth.forbidden` otherwise), whether or not CoSec decides; a subscriber sends its credential with `wow.query.dataset.catalog.headers`. Where CoSec decides in the catalog itself (`cosec.pipeline.mode: enforce`), the subscriber also needs a CoSec policy that allows `analytics-catalog:publications` on `route/publications`, which `CoSecServiceRouteAuthorizer` evaluates too with `wow.cosec.authorizer.enabled: true`. Behind the CoSec gateway (the `cosec` profile), the gateway's policy names `http:GET` on the path ([Action names](./security#action-names)).
- **Separation of duties:** An `admin` cannot approve protection downgrades, sources, or publications — privileged approvals belong exclusively to `analytics.catalog.approver`.
- **Internal maintenance commands:** `SyncSource`, `RecompileDataset`, and `DropDatasetViews` are `@InternalCommand` ([Keep a command internal](../guide/aggregates#keep-a-command-internal)) — `404` on the public port even for admins. Only the single node holding the `#analytics-catalog-watch` lease (`catalogWatch` health detail `watching=true`) watches the warehouse; standby nodes do not watch the warehouse, so restarting one re-syncs no source (any node's start still recompiles every published dataset, see [When a source changes](../data/datasets#when-a-source-changes), and `#analytics-catalog-inserters` is leased independently). Every `wow.analytics.catalog.refresh-interval` (30 s) the watching node syncs changed tables and flags dropped tables as missing. On restart or lease takeover of the watching node, unchanged held sources are skipped on the first look and then re-evaluated at a paced rate of 5 tables per `refresh-interval`; to force a full re-evaluation, restart the node whose `catalogWatch` reports `watching=true`. When ClickHouse gives no verdict during recompilation, `RecompileDataset` schedules its own 5-minute retry.
- **Under CoSec policy authorization (`wow.cosec.authorizer.enabled: true`):** CoSec policies decide every command, while the console still gates button enablement on the documented roles (since it cannot read CoSec policies ahead). Grant the corresponding token role alongside the CoSec policy so UI controls remain enabled (or invoke the API directly; policy denials return `wow.auth.forbidden`).

## Approvals {#approvals}

Two optional gates are off by default:

| Setting | Behavior when enabled |
| --- | --- |
| `wow.analytics.catalog.require-source-approval` | Datasets may only read sources explicitly approved by an approver (beyond being reviewed or adopted) |
| `wow.analytics.catalog.require-publication-approval` | Every dataset publication waits for approver sign-off before it becomes the current version |

Regardless of those switches, **three high-risk changes always require an approver**:

- **Sensitive or weakened publications:** Reading sensitive values into a non-masking column, joining a source without its access policy (`REFERENCE_ONLY`), or lowering protection (dataset detail shows the exact reason).
- **Lowering a Wow table's protection:** When a `wow_catalog` row requests weaker protection than currently enforced (tightening applies automatically).
- **Reviewing an analyst's source:** Requires an approver (or admin) once its tenant column (or shared-dimension flag) is declared and every string column's protection is reviewed.

**Optimistic version locking:** Every edit and approval carries the record's exact version (and lists the exact pending fields for protection downgrades). If the record changed concurrently, the catalog rejects with a conflict and the console refreshes so the approver reviews the current state before confirming. Waiting or refused publications (listed in _Awaiting approval_) never disrupt the dataset's current or pinned versions; retiring a dataset clears any pending publication approval request (a new publication can still be requested and approved afterward). An approval publishes the requested definition (under its requested title) as it compiles against the sources at that moment—a changed compilation result is not by itself a reason to refuse; approval is refused when the definition no longer compiles, its view cannot be created, or it now takes an approver for a reason the request did not give.

## The settings it reads {#the-settings-it-reads}

Once authenticated, the console fetches `GET /analytics-catalog/settings` once:

```json
{
  "connection": "default",
  "requireSourceApproval": false,
  "requirePublicationApproval": false,
  "rolesDecide": true
}
```

- `connection`: Default warehouse connection prefix (`<connection>:<database>:<table>`) from `wow.analytics.catalog.connection`.
- `requireSourceApproval` / `requirePublicationApproval`: Controls whether _Awaiting approval_ appears for sources and whether the publish dialog warns that every publication awaits sign-off.
- `rolesDecide`: `true` when catalog roles authorize commands, `false` when CoSec policies decide. Either way, controls lacking the required token role or disallowed by record state render disabled with an explanation. Sharing views/dashboards and editing dataset field wordings require `view-store.shared-writer`; writing system views requires `view-store.system-writer`.

## Work with the console {#work-with-the-console}

- **Sources (home page):** Filter warehouse tables/views via _All_, _To review_, _Awaiting approval_ (when enabled), _Wow tables_, _Analysts' tables_, _Tables gone_, and _By status_. Inspect connection/scope, `wow_catalog` lineage, pending protection downgrades (current vs. requested), and refused catalog rows; edit analyst table scope, aggregate references (`column=context.aggregate`), and column protections; run _Mark reviewed_, _Approve for datasets_, and _Approve lower protection_.
- **Datasets:** Track _All_, _Needs revision_ (showing whether a published version still serves), _Awaiting approval_, _Published_, _Drafts_, _Retired_, and _By status_. Inspect the current version, any pinned versions (channels and app overrides), and revision/approval reasons; edit title and JSON definitions (with line/column error reporting); review published version history (the current one first: view, sources, fields, DDL); and run _Publish_, _Approve/Refuse_, _Roll back_ (to a version that is not the current one), or _Retire_.
- **Rows:** Query any served dataset as a normal data-plane reader. Reference columns surface the target aggregate's commands with auto-generated forms (server-computed body properties are omitted). Integer IDs preserve exact digits beyond `2^53` (rows with pre-rounded numeric IDs disable actions and explain why). Nodes without a dataset query backend (such as local memory runs) note that rows are unavailable.
- **Dashboards & shared views:** Compose multi-dataset dashboard panels side by side. By default (`wow.console.view-store.enabled: false`), saved views and dashboards stay in browser storage. Enable `wow.console.view-store.enabled: true` (read from `GET /console-config.json`) to persist views, preferences, and dataset wordings in `view-store-service` via gateway routing (`/view-store/**`, optional `wow.console.view-store.base-path`) or server-side relay (`wow.console.view-store.upstream-url`, `wow.console.view-store.timeout` default 15 s). Keep `GET /console-config.json` reachable without authentication on any gateway in front of the console: the console refuses to start if that read fails with anything other than `404`.
- **Draft:** Create analyst sources (connection/database/table) or draft new datasets from JSON, opening straight into their detail pages.

Every action confirms before submitting, supports single or bulk selections, waits on `Wow-Wait: snapshot`, and surfaces exact service codes (`analytics.catalog.incomplete`, `analytics.catalog.definition-invalid`, `wow.auth.forbidden`, etc.). Lists refresh every 15 seconds and immediately after actions. The UI supports English and Chinese (auto-detected from browser language, switchable in the top-right menu).

## Export and restore dataset definitions {#export-and-restore-dataset-definitions}

Sources and dataset definitions are stored as ordinary `analytics-catalog.source` and `analytics-catalog.dataset` aggregates. To back up definitions, promote them across environments, or restore them into a rebuilt catalog over REST (using a `(platform)` token with `analytics.catalog.viewer` to export and `analytics.catalog.editor` / `analytics.catalog.approver` to restore):

1. **Export analyst sources and dataset snapshots** via `POST /analytics-catalog/source/snapshot/query` and `POST /analytics-catalog/dataset/snapshot/query` (use `cursor` pagination when a catalog holds more than `1000` records). For each dataset, export `state.context`, `state.name`, `state.title`, `state.status`, `state.current`, the full `state.versions` list (`state.current` is served to every reader without an app override while no channel is configured; a configured channel or app override reads its mapped entry in `state.versions`, while `state.definition` holds the working draft), `state.definition`, `state.problems`, and `state.distribution`:

```bash
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/source/snapshot/query" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"kind":"list","filter":{"op":"match-all"},"limit":1000}' \
  > sources-backup.json

curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/snapshot/query" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"kind":"list","filter":{"op":"match-all"},"limit":1000}' \
  > datasets-backup.json
```

2. **Prepare sources in the target catalog:** `CatalogWatcher` automatically adopts only Wow sink tables that carry a trusted `wow_catalog` row; it does **not** recreate analyst sources (`Source.onSync` is a no-op when a non-Wow source does not exist). Wait for Wow tables to sync, then restore each exported analyst source on its ID-bearing route (`<id>` is `<connection>:<database>:<table>`) in this exact order:
   - For a new source, run `POST /analytics-catalog/source/<id>/draft-source` (which registers `database` and `table` only), then **must** run `POST /analytics-catalog/source/<id>/revise-source` with the exported `state.tenantColumn`, `ownerColumn`, `spaceColumn`, `references`, and `tenantless` (an existing source starts directly at `revise-source`); without `revise-source`, `mark-source-reviewed` fails with `analytics.catalog.incomplete`.
   - Restore column sensitivity reviews via `POST /analytics-catalog/source/<id>/review-source-sensitivity`.
   - Have an `analytics.catalog.approver` or `analytics.catalog.admin` run `POST /analytics-catalog/source/<id>/mark-source-reviewed` with quoted `If-Match: "<n>"` (the record's latest `version`).
   - When `wow.analytics.catalog.require-source-approval` is enabled, have an `analytics.catalog.approver` (approver only, not admin) run `POST /analytics-catalog/source/<id>/approve-source` with quoted `If-Match: "<n>"` set to the record's latest `version`.
3. **Import and publish datasets by status:** Always send `DraftDataset` to the ID-bearing route `POST /analytics-catalog/dataset/<context>.<name>/draft-dataset` (calling `/analytics-catalog/dataset/draft-dataset` without `<context>.<name>` generates a random UUID that the domain rejects). Respect each exported dataset's `state.status`:
   - **`PUBLISHED`:** Collect every version referenced by `state.distribution.channels` or `state.distribution.appOverrides` together with `state.current`. Publish the other referenced versions first and `state.current` **last**, so that it becomes the target catalog's current version even when the exported dataset was rolled back. Take each from `state.versions` (`draft-dataset` for the first, `revise-dataset` for each subsequent version with its exported definition and title, followed by `publish-dataset`), and record the old-to-new version number map as each version publishes. If a publication requires approval, have it approved **before** calling `revise-dataset` for the next version: a revision clears the pending publication request. Only after `state.current` is published (and approved if required), apply `revise-dataset` with `state.definition` and `state.title` if the exported working draft differed from the `state.current` version, and pass the mapped version numbers to `configure-dataset-distribution`.
   - **`DRAFT`:** Run `draft-dataset` only; do **not** publish.
   - **`RETIRED`:** Skip during restore (or draft without publishing if needed for audit).
   - **`NEEDS_REVISION`:** Inspect `state.problems` and fix the definition before deciding whether to publish.

```bash
# Create a new dataset on its ID-bearing route (<context>.<name>):
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/draft-dataset" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{"context":"shop","name":"orders","title":"Orders","definition":{...}}'

# Or update an existing dataset definition in place:
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/revise-dataset" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{"title":"Orders","definition":{...}}'

# Compile the ClickHouse view and publish the next version (for PUBLISHED datasets):
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/publish-dataset" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{}'

# Restore distribution targets, channels, and app overrides (replaces the whole distribution):
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/configure-dataset-distribution" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{"distribution":{"targets":{"apps":["retail-web"],"contexts":["shop"],"tags":["retail"],"catalogHosted":true},"channels":{"stable":1},"appOverrides":{}}}'
```

- **Approval gates & `If-Match`:** When `wow.analytics.catalog.require-publication-approval` is enabled—or when a dataset triggers a high-risk approval rule ([Approvals](#approvals))—`PublishDataset` creates a pending publication request that an `analytics.catalog.approver` confirms with `POST /analytics-catalog/dataset/<context>.<name>/approve-dataset-publication` (`{}` with quoted `If-Match: "<n>"` carrying the snapshot record's `version`, **not** the published `state.current` version number; omitting it fails with `428 analytics.catalog.version-required`, and an unquoted value fails with `400`).
- **Distribution targets & version remapping:** `ConfigureDatasetDistribution` replaces the entire `distribution` object (`targets`, `channels`, `appOverrides`). Always restore `targets` (`apps`, `contexts`, `tags`, `catalogHosted`) whenever subscribing services filter by selectors—newly drafted datasets start with empty `targets` and are excluded from selector-filtered publication feeds until restored. Because rebuilt catalogs start published versions at `1`, remap exported version numbers in `channels` and `appOverrides` to the target catalog's newly published version numbers.

## Run it locally {#run-it-locally}

Without the `cosec` profile, running in the `dev` profile accepts caller headers (`Wow-User`, `Wow-Tenant`, `Wow-Roles`) configured directly from the console sign-in page and stored in the browser. Production deployments reject header-injected callers and sign the console out automatically. See the console [README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog/console) for local build, run, and E2E test commands.
