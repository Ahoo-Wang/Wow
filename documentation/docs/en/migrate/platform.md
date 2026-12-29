---
title: Platform Services
description: How 9.x's companion platform services—compensation, view store, and dataset registry—map to V10 and how to migrate each in the estate window.
outline: deep
---

# Platform Services

9.x shipped three companion platform services: the compensation service, the view store, and the dataset registry. V10 keeps the view store, replaces the compensation service with the ops service over per-service failure ledgers, and replaces the dataset registry with the analytics catalog.

| 9.x service | V10 successor | How data moves |
| --- | --- | --- |
| Compensation service | Ops service and console over each service's failure ledger | `migrate-data`, alongside each service's event history |
| View store | V10 view store | Event history imports via `migrate-data`; 9.x saved views whose configs use 9.x keywords are refused by the V10 view engine and must be recreated |
| Dataset registry | Analytics catalog *(incubating)* | Redefined over V10 warehouse tables, not migrated |

Treat platform services as nodes in your estate dependency graph and cut them over in the same window as the services that rely on them ([Find the estate](./cutover#find-the-estate)). For a feature-level breakdown, see [9.x Capabilities in V10](./capabilities).

## Compensation service → ops service

In 9.x, failed event handling was recorded and retried by an external compensation service, where operators could also skip failures. In V10, nothing is skipped in silence and nothing leaves the owning service: a handler that exhausts its in-process retries parks only that aggregate in the service's own failure ledger beside its checkpoints, and retries it over a longer horizon. The ops service aggregates ledgers across services so operators can inspect, retry, or skip parked entries from one console ([The Ops Service and Console](../operate/ops-console)).

Migration steps:

1. **Deploy the ops service** and connect every V10 service to it.
2. **Pass the 9.x compensation database to `migrate-data`** when migrating each service's data. It imports every unresolved execution (`FAILED` or `PREPARED`) as a parked aggregate on the mapped V10 subscription, starting at the failed version with its retry state preserved ([Migrate the Data](./data)).
3. **Stop the 9.x compensation service alongside the 9.x application**—before `import` on the offline path, or before `import --final` on the online path.

After cut-over, each V10 service drives its own retries. Move 9.x failure alert webhooks to each service's own webhook (`wow.ops.webhook.*`), which fires when an aggregate parks or exhausts its retries ([Webhooks](../operate/ops-console#webhooks)).

## View store → V10 view store

The view store (saving user views and dashboards for the view engine) is rewritten directly on V10. Because it is a standard Wow service, `migrate-data` imports its 9.x view history into the V10 log like any other service, and the V10 view store reads that stored history natively:

- **View `kind` upgrade:** 9.x recorded no `kind` on views, whereas revision 2 of `ViewCreated` and `ViewSaved` requires it. Built-in `@Upgrade` functions extract `kind` from the 9.x view config; any 9.x view whose config omits it fails the read and names the view ([Evolve Events](../guide/event-evolution)).
- **History-only audience move:** 9.x audience transfers (owner moves) remain readable via the history-only event `ViewAudienceChanged`. Views still load with their audience and owner intact, while no V10 command emits the event again.

**9.x saved views whose configs hold 9.x keywords (sort direction, filter operator, group or metric type, or summary) do not open in the V10 view engine and must be recreated.** Upgrading revision-1 events adds `kind` and leaves the saved config's keywords as 9.x wrote them (`TERMS`, `COUNT`, `SUM`, `EQ`, `DESC`), whereas the V10 view engine reads only V10's lowercase keywords (`terms`, `count`, `sum`, `eq`, `desc`) and refuses 9.x configs (for example, `analysis.group.unsupported` and `analysis.metric.type-unknown` on analyses, or a refused sort on record views). Views stored in browser storage (`localStorageSnapshot`) by a 9.x page carry the same 9.x keywords and have no import.

To rebuild saved views after cut-over:

1. Point the V10 view engine and `@ahoo-wang/wow-view-store` clients at the V10 view store routes.
2. List existing 9.x views via `POST /view-store/view/snapshot/query` to inspect each view's definition, audience, owner, and saved config (`GET /view-store/views/{id}` inspects one view by known id): each user lists only their own views in that app; list shared views with `Wow-Scope: owner="(shared)"`; a read-only cross-owner inventory (one tenant and app at a time) requires a role in `wow.cosec.tenant-level.roles`.
3. Recreate views in dependency order (each recreated view gets a new id): recreate record and analysis views first (each user recreates their own; a `view-store.shared-writer` holder recreates shared views), update or recreate dashboards to reference the new ids, update default-view and order preferences, and delete the superseded 9.x views last.

## Dataset registry → analytics catalog

In 9.x, the dataset registry described datasets for the analytics service. In V10, the analytics catalog serves as the analytics control plane:

- It discovers warehouse tables as sources (tables maintained by the ClickHouse sink register themselves in `wow_catalog`).
- It defines datasets as wide tables over those sources and publishes each version as a ClickHouse view.
- Both catalog nodes and subscribed services (with `wow-analytics-catalog-client` and `wow.query.dataset.catalog.enabled: true`) serve published datasets under `/wow/dataset/<context>/<name>/query`, enforcing caller scope on rows and source field masking on columns.

The analytics catalog is incubating: each release publishes its server image and the client a service subscribes with (`wow-analytics-catalog-client`), while its other modules are not published as Maven artifacts (the companion **Wow Insights** console explores published datasets and builds dashboards on top of the view store, also shipped as a container image). Because V10 ClickHouse warehouse tables differ from 9.x's, 9.x dataset definitions are redefined rather than migrated. Services that do not need the catalog can also declare datasets over their own tables in `META-INF/wow/dataset/` ([ClickHouse](../operate/clickhouse#datasets)).
