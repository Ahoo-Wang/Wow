# Wow Insights Portal on Kubernetes

The Wow Insights portal (`platform/analytics/insights/server` + `platform/analytics/insights/console`) is a stateless, thin WebFlux portal with **no database of its own**:

- Aggregates live dataset catalogs across upstream Wow services and/or `analytics-catalog-service` via the federated dataset BFF (`wow.bff.datasets.*`).
- Relays optional `view-store-service` endpoints (`/console-config.json` and `/view-store/**`) when `settings.wow.console.view-store` (`enabled` and `upstream-url`) is configured, and gracefully degrades to browser-local view storage when omitted.
- Serves the built React console from `ui/`.

## Build a local image

```bash
pnpm --filter "wow-analytics-insights-console..." build
./gradlew :analytics-insights-server:installDist
docker build -t wow-analytics-insights-server:local platform/analytics/insights/server
```

## Install with Helm

```bash
helm upgrade --install analytics-insights deploy/helm/wow-service \
  -f deploy/analytics-insights/values.yaml --wait
```

Customize `settings.wow.bff.datasets.upstreams` in your environment overlay to list every upstream service exposing `/wow/dataset` (for example `analytics-catalog-service` and any domain service serving its own datasets).
