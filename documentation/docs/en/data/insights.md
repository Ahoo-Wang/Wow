---
title: Wow Insights & Federated Datasets
description: Give business tenants a self-service BI portal with Wow Insights and unify datasets across multiple Wow services behind one origin with the Federated Dataset BFF.
---

# Wow Insights & Federated Datasets

An analytics platform serves two very different audiences: **platform data owners** who register warehouse tables, review sensitivity and publish ClickHouse views, and **business users** in each tenant who discover datasets, build charts and dashboards, and embed views into their own apps.

Wow keeps those two roles in separate services (both incubating in 10.0) so business tenants never sit inside a service that holds ClickHouse DDL credentials:

| Service | Module | Audience | Holds |
| --- | --- | --- | --- |
| **Analytics Catalog** | `platform/analytics/catalog` | Platform tenant (`(platform)`) analysts and approvers | Source governance, dataset definitions, approval workflows, ClickHouse view DDL ([Datasets and the Analytics Catalog](./datasets)) |
| **Wow Insights** | `platform/analytics/insights` | Business tenants' analysts, operators and product teams | **Zero database, zero metadata, zero permissions of its own.** A thin consumption portal combining a federated dataset BFF, the Insights SPA and the view-store relay |

```mermaid
flowchart TB
    SvcA["Ordering Service<br>/wow/dataset"] --> BFF["Federated Dataset BFF<br>wow.bff.datasets.*"]
    SvcB["Catalog Service<br>/wow/dataset"] --> BFF
    Cat["Analytics Catalog<br>/wow/dataset"] --> BFF
    BFF --> SPA["Wow Insights SPA<br>Plaza · Explore · Dashboards · Embed"]
    SPA --> Relay["View Store Relay<br>wow.console.view-store.*"]
    Relay --> VS["View Store Service<br>platform/view-store"]
```

## What business users get in Wow Insights

Once connected to your upstream Wow services, Wow Insights (`platform/analytics/insights`) gives every tenant four ready-to-use surfaces built directly on `@ahoo-wang/wow-view-engine`:

- **Data Plaza (`/plaza`)** — Browse and search every dataset visible to the signed-in caller across all federated services, with favorites and live availability indicators.
- **Explore (`/explore`)** — Open any dataset directly in the interactive [Workbench](./workbench): filter, sort, summarize, pivot into charts, drill down into underlying rows and save personal or shared views.
- **Dashboards (`/dashboards`)** — Combine saved views and ad-hoc analyses from multiple datasets onto one tabbed 24-column board with shared filters.
- **Embed Center (`/embed`)** — Pick any dataset, preview it live (static or interactive, light or dark), and copy ready-to-paste React snippets for four integration levels:
  - `<QuickAnalysis />` and `<QuickTable />` (`@ahoo-wang/wow-view-engine/ui/embed` + `embed.css`) — zero `ViewStore`, zero `instanceId`.
  - `<ViewHost>` with `<DataWorkbench />` or `<DatasetWorkbench />` (`@ahoo-wang/wow-view-engine/ui/workbench`) — full workbench powered by `createWowViewApp`.

Every query runs with the signed-in user's credentials forwarded to the owning upstream service. Tenant isolation, row-level `AccessPolicy` rules and `@Sensitive` field masking are enforced by the upstream service—never re-implemented in the portal.

## Federated Dataset BFF (`wow.bff.datasets.*`) {#federated-dataset-bff}

A real system publishes datasets from several places: individual domain services declaring local datasets (`META-INF/wow/dataset/`), plus the Analytics Catalog serving cross-service wide tables. The browser should not need to know ten service origins or manage CORS for each one.

Wow Insights (`platform/analytics/insights/server`) includes the **Federated Dataset BFF** to aggregate `GET /wow/dataset` across multiple upstreams and proxy every `/wow/dataset/**` call under one same-origin prefix:

```yaml
wow:
  bff:
    datasets:
      prefix: /api/datasets
      connect-timeout: 5s
      timeout: 30s
      upstreams:
        catalog: http://analytics-catalog-service:8080
        ordering: http://ordering-service:8080
        inventory: http://inventory-service:8080
```

How the BFF merges and routes requests:

- **Unified directory (`GET /wow/dataset`)** — Queries every configured upstream in parallel, merges their dataset entries and rewrites each entry's path to `{prefix}/{upstream}/wow/dataset/...`. A client calling `DatasetClient.fromEntry(entry)` or `<QuickTable />` follows that path transparently.
- **Deterministic precedence** — If two upstreams serve the same `<context>.<dataset>` name, the upstream listed first in `wow.bff.datasets.upstreams` wins among those that answered.
- **Honest partial-failure reporting** — If one upstream is unreachable or times out, the BFF still returns the available datasets and lists the failed upstream names in the response's `missing` array (omitting `ETag` so clients do not cache an incomplete directory). An upstream that explicitly refused the caller (`401` / `403`) is *not* listed in `missing`. If no upstream returns a listing, the BFF answers `403` when every upstream refused the caller, one of them with `403`; else `401` when one answered `401`, since the caller has to sign in again whatever the others answer; and otherwise `503 wow.peer.unavailable`, rather than pretending the list is empty or that a `403` speaks for an upstream that failed.
- **Zero trust boundary bypass** — The BFF does not authorize requests itself; it forwards the caller's credential to each upstream, which decides. Of the request headers it forwards a fixed list and nothing else: the `Wow-` headers a client may send, `Authorization`, `CoSec-Device-Id`, `CoSec-Space-Id`, `CoSec-Request-Id`, `Accept`, `Content-Type`, `If-None-Match`, `Last-Event-ID`, `traceparent` and `tracestate`. Any other header, such as `Cookie`, `X-Real-IP` or `X-Original-URL`, never reaches an upstream, so an upstream cannot authenticate a caller of the portal by a cookie. Both the portal BFF and the view-store relay share `platform/console-relay`, which strips untrusted `CoSec-Identity` headers by default unless the service itself trusts the gateway. Both relays stream `POST`/`PUT`/`PATCH` request bodies and upstream responses; declared `DELETE` request bodies are bounded to 256 KiB (`413` above).

All BFF keys are listed in [Module Configuration Keys](../reference/module-configuration#wow-bff-datasets).

## Persisting views with `console-relay`

By default (`wow.console.view-store.enabled: false`), saved views and dashboards in Wow Insights (as well as the Ops and Analytics Catalog consoles) stay in browser `localStorage`. To share views, dashboards, preferences and tenant dataset wordings across users and browsers, connect `platform/view-store` via `wow.console.view-store.*`:

```yaml
wow:
  console:
    view-store:
      enabled: true
      # Option A: server-side relay to an internal view-store service
      upstream-url: http://view-store-service:8080
      timeout: 15s
      # Option B: leave upstream-url empty and route /view-store/** via your gateway
      # base-path: /api
```

- The Insights SPA reads this setting at startup from `GET /console-config.json`. Keep `GET /console-config.json` reachable without authentication on any gateway in front of the portal: the console refuses to start if that read fails with anything other than `404`.
- Setting `upstream-url` activates `platform/console-relay`, which proxies `/view-store/**` same-origin to `view-store-service` without exposing the view store directly to browsers.
- Leave `upstream-url` blank and set `base-path` if your API gateway already routes `/view-store/**` under a same-origin prefix.

All relay keys are documented in [Module Configuration Keys](../reference/module-configuration).

## Deploy Wow Insights

`platform/analytics/insights/server` is a stateless Spring Boot WebFlux server that bundles the Insights SPA in its `ui/` directory:

1. Build the SPA (`pnpm --filter 'wow-analytics-insights-console...' build`) and the server distribution (`:analytics-insights-server:installDist` or its container image).
2. Configure `wow.bff.datasets.upstreams.*` with the internal URLs of your domain services and Analytics Catalog, and optionally `wow.console.view-store.*` for shared views.
3. Run with the `cosec` Spring profile (`wow.cosec.mode: gateway`) behind your CoSec gateway so every request carries a verified caller identity.
4. Open the portal through the CoSec gateway's route and sign in with an access token your CoSec issued (a CoSec single sign-on that stored its token in this browser signs the portal in too). Every dataset-reading page requires a signed-in caller (cookie-only gateway setups land on the sign-in form and cannot bypass it); when a token expires or is refused (`401`), the portal signs out and brings the sign-in form back with the reason. Browser-kept views and dashboards are isolated per tenant and user (earlier release-candidate local boards saved under the unkeyed `wow-insights` key are not carried over).

## Where to go next

| Goal | Read |
| --- | --- |
| Define and govern wide-table datasets in ClickHouse | [Datasets and the Analytics Catalog](./datasets) |
| Embed `<QuickTable />` or `<QuickAnalysis />` in your own React app | [View Engine Concepts](../typescript/view-engine/) |
| Operate the Analytics Catalog console | [The Analytics Catalog Console](../operate/analytics-catalog-console) |
| Connect saved views to `platform/view-store` | [Saved Views](../typescript/view-engine/storage) |
