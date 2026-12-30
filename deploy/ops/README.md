# The ops service on Kubernetes

The ops service (`platform/ops/ops-server`): every service's parked entries in one place and the operator's console, on MongoDB and Kafka (or PostgreSQL), behind CoSec, with two nodes. It is deployed with Wow's chart ([`deploy/helm/wow-service`](../helm/wow-service/README.md)), as [eShop ordering](../eshop-ordering/README.md) is, and the choices there hold here too.

| File | What it holds |
| --- | --- |
| `values.yaml` | The service's own values, after the generated ones: the released image, the ports (`8088`, `9098`), the replicas, the platform (`partOf: wow-platform`), the profiles, the log partitions, OpenTelemetry, the secret and the resources |
| `values-postgres.yaml` | Passed after `values.yaml`: the `postgres` profile, the database's URL and its secret instead of MongoDB's |
| `secret.yaml` | The MongoDB connection string, an example value; add your credentials |
| `postgres-secret.yaml` | The PostgreSQL credentials, example values |

The build writes the values it knows from the service's contract (`generateWowHelmValues`): the service's name, `ops-service`, which names every object (the HTTP service `ops-service`, the headless service `ops-service-cluster`), and the peers it calls.

## Before you install

1. Build the image, from the repository root, with the console in it:

   ```bash
   pnpm --filter wow-ops-console... build
   ./gradlew :ops-server:installDist :ops-server:generateWowHelmValues
   docker build -t wow-ops-server:local platform/ops/ops-server
   ```

   For a local cluster, load the image into it (`kind load docker-image wow-ops-server:local`). Otherwise use a released image (`ahoowang/wow-ops-server:<version>`) or push yours, and set `image` in a values file of your own.

2. Provide MongoDB and Kafka: the replica set of [`deploy/mongodb`](../mongodb/README.md) (the service's database is `wow_ops`) and `kafka:9092`. The host creates its collections at startup. Apply `secret.yaml`, or on PostgreSQL instead `postgres-secret.yaml` with `values-postgres.yaml` passed after `values.yaml`, which expects `postgres:5432` (database `wow_ops`).

3. Create the Kafka topics the ops service owns. `WOW_KAFKA_DDL=validate`: a node does not start while one is missing, or while its command topic does not have exactly `WOW_LOG_PARTITIONS` partitions, and its log names each such topic:

   ```bash
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.ops.commands --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.ops.receipts --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   ```

   Neither `ops.parked` nor `ops.topology` publishes a state topic. On an upgraded cluster where `wow.ops.parked.state` or `wow.ops.topology.state` already exist, `WOW_KAFKA_DDL=validate` ignores them and they can be deleted once every ops replica has rolled to the new version.

   Every service whose ledger the console shows publishes its entries to `wow.ops.commands` (by itself once this service is deployed: `wow.ops.publish.enabled` is `auto` by default); an operator's action goes to that service's own command topic, `wow.<context>.commands`, which it owns. On a cluster for trying it out, set `WOW_KAFKA_DDL=auto` instead.

4. Put the CoSec gateway in front and route `/` to the `ops-service` service: it verifies each request's access token and forwards the identity it verified in `CoSec-Identity`, which the service reads, holding no secret. Admit `GET /console-config.json` without authentication on the gateway: the console reads it before signing in and refuses to start if that read fails with anything other than `404`. Label the gateway's pods `app.kubernetes.io/component: gateway` in the release's namespace, or set `networkPolicy.public.from` to match them in the namespace they run in, named by `kubernetes.io/metadata.name`. Its `values.yaml` states that for CoSec (`networkPolicy.public.onlyGateway: true`): keep it only where `networkPolicy.public.from` admits the gateway's pods alone, the network plugin enforces NetworkPolicy and nothing reaches the pods around the pod network.

## Install and sign in

```bash
helm upgrade --install ops deploy/helm/wow-service \
  -f platform/ops/ops-server/build/wow/helm/values.yaml -f deploy/ops/values.yaml --wait
```

Open the console through the CoSec gateway's route, and sign in with an access token your CoSec issued (the console's sign-in page; a CoSec single sign-on that stored its token in this browser signs the console in too). Reached around the gateway (a `kubectl port-forward` to the service, say), every request is anonymous and answered 401. The service reads the operator from the identity the gateway forwards:

- **Roles.** `ops.operator` acts on parked entries (retry, skip, mark recoverable, apply a retry spec) and removes decommissioned contexts from the topology; `ops.viewer` only reads: parked entries, topologies and when each was read (`GET /ops/topology-reads`), and the ops service's own subscriptions (`GET /wow/ops/subscriptions`). A principal with neither reads nothing: both are tenant-level roles (`wow.cosec.tenant-level.roles` in the `cosec` profile), whose scope has no owner, and cross-scope roles (`wow.cosec.cross-scope.roles`), since the subscriptions and the actions that concern every tenant (running a job, firing a timer) take a caller that acts across scopes. Those actions stay the operator's alone.
- **Tenant.** The services' ledgers publish every tenant's entries to the platform's tenant, `(platform)`, CoSec's too. The two roles are platform roles: they count only for a principal of `(platform)`, and a principal of another tenant that holds one is refused 403 `wow.auth.forbidden`. Give them to your operators' accounts in `(platform)`, and bind the ops policies of the gateway's CoSec documents in the tenant document of `(platform)`, not in CoSec's platform document.
- **Application.** The gateway decides each request in the app the operator's access token is issued for (its `aud`), or in the one the gateway's route names (`cosec-app-id` in its metadata); a client names none of its own, as CoSec reads no `CoSec-App-Id`. The ops service does not use it to decide anything.

A request without a token, or with one the gateway refuses or that has expired, is answered 401; the console then signs out.

## Choices

- **CoSec.** The `cosec` profile runs CoSec's gateway mode (`wow.cosec.mode: gateway`) behind the CoSec gateway: the gateway verifies each token and decides the request, and the service reads the principal, its tenant and its roles from the `CoSec-Identity` header the gateway forwards, holding no secret, documents or Redis of CoSec's. It believes any such header, so only the gateway may reach the HTTP port (the chart's `ops-service-public` NetworkPolicy, in a cluster whose network plugin enforces it). Whether a caller is an operator is the service's to say, by its roles.
- **Traces and metrics.** The image carries Wow's observability module (`wow-observability`), whose spans and meters go through the OpenTelemetry Java agent. The pod asks the [OpenTelemetry Operator](https://opentelemetry.io/docs/kubernetes/operator/automatic/) to inject it (`instrumentation.opentelemetry.io/inject-java`), which needs an `Instrumentation` resource in the namespace. Where nothing injects the agent, the module records into no-ops. `values.yaml` names the collector (`OTEL_*`; the chart names the service); `wow.observability.enabled=false` turns the module off.
- **Internal port & static topology.** The ops service's own internal port (`9098`) is reached by its own nodes and the platform's pods (`partOf: wow-platform`). To populate the topology map, ops reads each listed service's `GET /wow/manifest` on that service's internal port every 5 minutes (retrying every minute on failure) using `wow.peers.<context>` entries with `contract: manifest` and `url` (configured under `settings.wow.peers` in `values.yaml`), together with its own Manifest in memory. When `NetworkPolicy` is enforced, each listed service's internal `NetworkPolicy` must admit ops pods (`wow.ahoo.me/service: ops-service` in `networkPolicy.internal.from`, or share `partOf: wow-platform`). Services whose parked entries ops shows still publish their failure ledgers through Kafka.
