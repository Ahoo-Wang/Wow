# Wow Insights (`analytics-insights-service`)

> **Incubating:** artifacts are unpublished and container images may evolve across minor releases until the analytics modules reach stable.

The **stateless, tenant-facing BI and data-exploration portal** for Wow v10. Business users, analysts, and product teams discover governed datasets, build interactive charts and dashboards, and generate ready-to-embed React snippets — with **zero standalone database or metadata store of its own**.

## Control Plane vs. Data Consumption Plane

- **[Analytics Catalog](../catalog)** *(Control Plane — platform data owners)*: registers ClickHouse sources, governs `@Sensitive` lineage and approvals, compiles SQL views, and publishes dataset versions.
- **Wow Insights** *(Data Consumption Plane — business tenants)*: a thin, zero-DB web portal that federates `/wow/dataset/...` endpoints from domain services and the Analytics Catalog through the built-in **Federated Dataset BFF** (`wow.bff.datasets.*`), enforcing every caller's tenant, scope, `AccessPolicy`, and field masking at the owning service.

### Key capabilities

- **Data Plaza:** browse every dataset visible to the signed-in caller across federated services.
- **Explore:** interactive `@ahoo-wang/wow-view-engine` table and chart exploration with filters, groupings, metrics, and drill-downs.
- **Dashboards:** compose multi-dataset boards (stored in browser `localStorage` by default, or shared via [`view-store-service`](../../view-store)).
- **Embed Center:** export copy-pasteable `<QuickTable />`, `<QuickAnalysis />`, `<ViewHost />`, and `createWowViewApp()` snippets for your own frontend apps.

## Modules

| Module | Project | Contents |
| --- | --- | --- |
| [`server`](server) | `:analytics-insights-server` | Spring Boot host (`:8088`) serving the SPA, Federated Dataset BFF (`/api/datasets/{upstream}/wow/dataset/...`), and optional `/view-store/**` relay |
| [`console`](console) | `wow-analytics-insights-console` | React + `@ahoo-wang/wow-view-engine` + `@ahoo-wang/wow-view-store` portal |

## Run locally

Build the frontend workspace dependencies and console once, then start the server (JDK 21):

```bash
pnpm install
pnpm --filter wow-analytics-insights-console^... build
pnpm --dir platform/analytics/insights/console build

./gradlew :analytics-insights-server:run --args='--wow.bff.datasets.upstreams.catalog=http://localhost:8087'
```

Open `http://localhost:8088` and name a caller (or paste a CoSec access token) on the sign-in screen; local `dev` runs send `Wow-User`, `Wow-Tenant`, and `Wow-Roles` headers.

For hot-reloading UI development:

```bash
pnpm --dir platform/analytics/insights/console dev
```

### Configuration highlights

- `wow.bff.datasets.upstreams.<name>=<baseUrl>`: register any Wow domain service or Analytics Catalog node to federate under `/api/datasets/<name>/wow/dataset/...`.
- `wow.console.view-store.enabled: true` + `upstream-url` (or gateway `base-path`): enable persistent shared dashboards, preferences, and dataset wordings via [`view-store-service`](../../view-store).
- Activate the `cosec` profile behind a CoSec gateway in production.

## Learn more

- [Wow Insights Guide](https://wow.ahoo.me/data/insights) — Data Plaza, Explore, Dashboards, Embed Center, and BFF setup
- [Data in a Wow System](https://wow.ahoo.me/data/) — end-to-end event log → ClickHouse → Insights → AI tools pipeline
- [Datasets and the Analytics Catalog](https://wow.ahoo.me/data/datasets)
