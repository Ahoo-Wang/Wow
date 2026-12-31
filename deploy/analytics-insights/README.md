# Wow Insights Portal on Kubernetes

The Wow Insights portal (`platform/analytics/insights/server` + `platform/analytics/insights/console`) is a stateless, thin WebFlux portal with **no database of its own**:

- Aggregates live dataset catalogs across upstream Wow services and/or `analytics-catalog-service` via the federated dataset BFF (`wow.bff.datasets.*`).
- Relays optional `view-store-service` endpoints (`/console-config.json` and `/view-store/**`) when `settings.wow.console.view-store` (`enabled` and `upstream-url`) is configured, and gracefully degrades to browser-local view storage when omitted. Any gateway in front of the portal must admit `GET /console-config.json` without authentication: the console reads it at startup and refuses to start if that read fails with anything other than `404`.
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

Open the portal through the CoSec gateway's route and sign in with an access token your CoSec issued; a CoSec single sign-on that stored its token in this browser signs the portal in too (cookie-only gateway setups land on the sign-in form and cannot bypass it).

The portal's reach is its upstreams' public ports and nothing else. Each upstream's public NetworkPolicy must admit it by its service label (`wow.ahoo.me/service: analytics-insights-service`), as `deploy/analytics-catalog/values-insights.yaml` and `deploy/view-store/values-insights.yaml` do: pass them when you install those services, before the portal. On their `values.yaml` alone they admit only the gateway and refuse the portal. The portal is in no platform's membership (`partOf: wow-insights`): the platform's internal ports and MongoDB do not admit it, and it needs neither.

Customize `settings.wow.bff.datasets.upstreams` in your environment overlay to list every upstream service exposing `/wow/dataset` (for example `analytics-catalog-service` and any domain service serving its own datasets). An upstream of your own in CoSec's gateway mode needs the same three values as those files set: the portal's entry in `networkPolicy.public.from` beside the gateway's, `networkPolicy.public.onlyGateway: false`, and `COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH: "true"` in `config`.
