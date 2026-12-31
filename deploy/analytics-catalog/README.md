# The analytics catalog on Kubernetes

The analytics catalog (`platform/analytics/catalog/server`): the datasets of the ClickHouse warehouse the services' Sinks write to (the ordering's, with its `clickhouse` profile, which `deploy/eshop-ordering` leaves off), their descriptions and their queries, on MongoDB (or PostgreSQL), behind CoSec, with two nodes. It is deployed with Wow's chart ([`deploy/helm/wow-service`](../helm/wow-service/README.md)), as [eShop ordering](../eshop-ordering/README.md) is, and the choices there hold here too. The catalog is incubating: its image, its values and its configuration may change without a deprecation cycle until the dataset and analytics modules are released stable.

| File | What it holds |
| --- | --- |
| `values.yaml` | The service's own values, after the generated ones: the released image, the ports (`8087`, `9097`), the replicas, the platform (`partOf: wow-platform`), the profiles, the log partitions, OpenTelemetry, the secret and the resources |
| `values-postgres.yaml` | Passed after `values.yaml`: the `postgres` profile, the database's URL and its secret instead of MongoDB's |
| `values-insights.yaml` | Passed after `values.yaml`, when the Insights portal queries the catalog: the portal's pods beside the gateway's in the public NetworkPolicy, and the statement to CoSec that goes with them |
| `secret.yaml` | The MongoDB connection string and the ClickHouse password, example values; replace them |
| `postgres-secret.yaml` | The PostgreSQL credentials and the ClickHouse password, example values |

The build writes the values it knows from the service's contract (`generateWowHelmValues`): the service's name, `analytics-catalog-service`, which names every object (the HTTP service `analytics-catalog-service`, the headless service `analytics-catalog-service-cluster`), and the peers it calls.

## Before you install

1. Build the image, from the repository root, with the console in it:

   ```bash
   pnpm install --frozen-lockfile --filter wow-analytics-catalog-console...
   pnpm --filter wow-analytics-catalog-console... build
   ./gradlew :analytics-catalog-server:installDist :analytics-catalog-server:generateWowHelmValues
   docker build -t wow-analytics-catalog-server:local platform/analytics/catalog/server
   ```

   `installDist` copies the built console into the distribution's `ui/`, which the server serves. Without the two `pnpm` commands that folder is empty, and the image has no console.

   For a local cluster, load the image into it (`kind load docker-image wow-analytics-catalog-server:local`). Otherwise use the released image, which `values.yaml` names, or push yours and set `image` in a values file of your own.

2. Provide MongoDB and ClickHouse: the replica set of [`deploy/mongodb`](../mongodb/README.md) (the service's database is `wow_analytics_catalog`) and `http://clickhouse:8123`. Apply `secret.yaml`, or on PostgreSQL instead `postgres-secret.yaml` with `values-postgres.yaml` passed after `values.yaml`, which expects `postgres:5432` (database `wow_analytics_catalog`). The host creates its collections or tables at startup; the catalog creates none in ClickHouse.

3. Put the CoSec gateway in front, its pods labelled `app.kubernetes.io/component: gateway` in the release's namespace (`values.yaml` names another in `networkPolicy.public.from`): it verifies each request's access token and forwards the identity it verified in `CoSec-Identity`, which the service reads (CoSec's gateway mode, `wow.cosec.mode: gateway`), holding no secret. Admit `GET /console-config.json` without authentication on the gateway: the console reads it before signing in and refuses to start if that read fails with anything other than `404`. The service believes any such header, so only the gateway, and with step 4 the Insights portal behind it, may reach its HTTP port (the chart's `analytics-catalog-service-public` NetworkPolicy). Its `values.yaml` states to CoSec that the gateway alone does (`networkPolicy.public.onlyGateway: true`): keep it only where `networkPolicy.public.from` admits the gateway's pods alone, the network plugin enforces NetworkPolicy and nothing reaches the pods around the pod network.

4. Only when the Insights portal ([`deploy/analytics-insights`](../analytics-insights/README.md)) queries the catalog: pass `values-insights.yaml` after `values.yaml`. The portal then reaches the HTTP port beside the gateway, so step 3's statement would be false. The file turns it off (`networkPolicy.public.onlyGateway: false`), states instead that only trusted callers reach the port (`COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH: "true"` in `config`), and names both in `networkPolicy.public.from`: the gateway's pods and the portal's (`wow.ahoo.me/service: analytics-insights-service`), in the release's namespace. The catalog believes the `CoSec-Identity` the portal relays, so the portal itself must stay behind the gateway alone, as its `values.yaml` keeps it. The chart checks none of a statement made in `config`, which stays in effect with the NetworkPolicies off too: keep them on and enforced, `publicService.type: ClusterIP`, and the metrics off the HTTP port. Helm replaces a list whole, so a `networkPolicy.public.from` of your own (a gateway in another namespace, say) goes in a values file passed after this one, with both entries.

## Install and check

`deploy/analytics-catalog/values.yaml` names the released image, `ahoowang/wow-analytics-catalog-server`. To install that image:

```bash
helm upgrade --install analytics-catalog deploy/helm/wow-service \
  -f platform/analytics/catalog/server/build/wow/helm/values.yaml -f deploy/analytics-catalog/values.yaml --wait
```

To install the local image step 1 built, `wow-analytics-catalog-server:local`, override the image's values. Without the override, the command above installs the released image instead:

```bash
helm upgrade --install analytics-catalog deploy/helm/wow-service \
  -f platform/analytics/catalog/server/build/wow/helm/values.yaml -f deploy/analytics-catalog/values.yaml \
  --set image.repository=wow-analytics-catalog-server --set image.tag=local --wait
```

With the Insights portal, add `-f deploy/analytics-catalog/values-insights.yaml` after `values.yaml` in either command (step 4).
