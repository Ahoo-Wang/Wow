# The view store on Kubernetes

The view store service (`platform/view-store/view-store-server`): saved views, preferences and dataset wording of the view engine's front ends, on MongoDB (or PostgreSQL), behind a CoSec gateway, with two nodes. It is deployed with Wow's chart ([`deploy/helm/wow-service`](../helm/wow-service/README.md)), as [eShop ordering](../eshop-ordering/README.md) is, and the choices there hold here too.

| File | What it holds |
| --- | --- |
| `values.yaml` | The service's own values, after the generated ones: the released image, the ports (`8080`, `9090`), the replicas, the platform (`partOf: wow-platform`), the profiles, the log partitions, OpenTelemetry, the secret and the resources |
| `values-postgres.yaml` | Passed after `values.yaml`: the `postgres` profile, the database's URL and its secret instead of MongoDB's |
| `values-kafka.yaml` | Passed last, when other contexts send the view store commands: Kafka's address, the command intake and the topics' validation |
| `secret.yaml` | The MongoDB connection string, an example value; add your credentials |
| `postgres-secret.yaml` | The PostgreSQL credentials, example values |

The build writes the values it knows from the service's contract (`generateWowHelmValues`): the service's name, `view-store-service`, which names every object (the HTTP service `view-store-service`, the headless service `view-store-service-cluster`), and the peers it calls.

## Before you install

1. Build the image, from the repository root:

   ```bash
   ./gradlew :view-store-server:installDist :view-store-server:generateWowHelmValues
   docker build -t wow-view-store-server:local platform/view-store/view-store-server
   ```

   For a local cluster, load the image into it (`kind load docker-image wow-view-store-server:local`). Otherwise use a released 10.x image (`ahoowang/wow-view-store-server:<version>`; its `latest` is still the 9.x view store) or push yours, and set `image` in a values file of your own.

2. Provide MongoDB: the replica set of [`deploy/mongodb`](../mongodb/README.md) (the service's database is `view_store`). The host creates its collections at startup. Apply `secret.yaml`, or on PostgreSQL instead `postgres-secret.yaml` with `values-postgres.yaml` passed after `values.yaml`, which expects `postgres:5432` (database `view_store`). The view store needs no Kafka of its own: its nodes share the partitions through leases in their store and forward commands over the internal port.

3. Only when other contexts send the view store commands, through their sagas or their services' command clients: provide Kafka (`kafka:9092`), create the topics the view store then owns, and pass `values-kafka.yaml` last. `WOW_KAFKA_DDL=validate`: a node does not start while one is missing, or while its command topic does not have exactly `WOW_LOG_PARTITIONS` partitions, and its log names each such topic; a state topic with fewer partitions than that refuses the start whatever `WOW_KAFKA_DDL` says:

   ```bash
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.view-store.commands --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.view-store.receipts --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.view-store.view.state --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.view-store.view_preferences.state --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   kafka-topics --bootstrap-server kafka:9092 --create --topic wow.view-store.dataset_wording.state --partitions 64 --replication-factor 3 --config min.insync.replicas=2
   ```

   A command a saga of another context derives runs as the saga derived it: for the owner of the commit it came from, in that commit's application (its request fact `app_id`). A commit that carried none is rejected (`view-store.app-required`), and the rejection goes back to the saga, to its `@OnRejected` handler of the command, or, without one, parks the saga's source aggregate. A caller's request another service relays (its command client) is decided by the view store's authorizer, by the roles that service vouches for. The ids of preferences and of dataset wording are derived on the view store's own port, which a command on the topic does not pass through, so only a request to that port (`wow.peers.view-store`, by a caller its authorizer admits) writes them. One on the topic writes nothing: it is refused, as `view-store.invalid` naming the id the service derives, or, before that, as any command of no application or of another application's aggregate is (`view-store.app-required`, `view-store.not-found`); a `ClearDatasetWording` with no id is refused as malformed. A preference or wording an earlier version committed on the topic under another id stays where it is, unread and no longer written. The views' commands go either way. With Kafka the node also publishes its streams (`wow.view-store.<aggregate>.state`) and, once the [ops service](../ops/README.md) is deployed, its ledger's parked entries to `wow.ops.commands`. On a cluster for trying it out, set `WOW_KAFKA_DDL=auto` instead.

   The command topic is an entrance around the CoSec gateway: a record a saga derived is trusted as the view store's own, whatever owner, tenant, application or reserved owner (`(shared)`, `(system)`) it names, and no role is asked of it. Give `Write` on `wow.view-store.commands` only to the contexts that send the view store commands, its own nodes and ops ([Restrict the command topics](https://wow.ahoo.me/operate/security#restrict-the-command-topics)). The view store's own principal writes its state topics, `wow.ops.commands`, and the receipts topics of the contexts whose sagas send it commands.

4. Put the CoSec gateway in front: it verifies each request's access token and forwards the identity it verified in `CoSec-Identity`, which the service reads (CoSec's gateway mode, `wow.cosec.mode: gateway`), holding no secret.

5. Label your CoSec gateway's pods `app.kubernetes.io/component: gateway` in the release's namespace, or set `networkPolicy.public.from` to match them in the namespace they run in, named by `kubernetes.io/metadata.name`, and route `/view-store/**` to the `view-store-service` service. Its `values.yaml` states that for CoSec (`networkPolicy.public.onlyGateway: true`): keep it only where `networkPolicy.public.from` admits the gateway's pods alone, the network plugin enforces NetworkPolicy and nothing reaches the pods around the pod network. A gateway whose policies allow paths one by one allows, beside the aggregates' command and query routes, the view store's own reads, which the Manifest lists as its service routes: `GET /view-store/system-views` (the system views, `?definitionId=` for one definition's) and `GET /view-store/views/{id}` (one view by id, personal, shared or system).

## Install and check

```bash
helm upgrade --install view-store deploy/helm/wow-service \
  -f platform/view-store/view-store-server/build/wow/helm/values.yaml -f deploy/view-store/values.yaml --wait
```

With Kafka, add `-f deploy/view-store/values-kafka.yaml` after the others.

Through the gateway, a front end's request carries the user's access token (`Authorization: Bearer`), issued for the front end's application (the token's `aud`); the gateway decides it in that application and forwards the user, the application and the user's roles in `CoSec-Identity`. A request without a token is answered 401.

## Choices

- **The application.** Every view, preference and wording is kept in the application of the request's CoSec scope (the request fact `app_id`), and read only there: the application the gateway decided the request in and forwarded in `CoSec-Identity`, never one a client names itself (CoSec reads no `CoSec-App-Id`). An identity without an application writes and reads nothing. The service believes the header as it comes, so this holds only while nothing but the gateway reaches the HTTP port: hence the chart's `view-store-service-public` NetworkPolicy, and a cluster whose network plugin enforces it.
- **Users and roles.** The user is the principal the gateway forwards, the owner of its own views. Every user reads the shared views (`Wow-Scope: owner="(shared)"`) and the stored system views (`Wow-Scope: tenant="(platform)", owner="(system)"`); `view-store.shared-writer` writes the shared views, preferences and the tenant's dataset wording, `view-store.system-writer` the system views.
- **Kafka.** The two choices above hold for the HTTP port, and for a caller's request another service relays, by its word. With `values-kafka.yaml` the command topic is a second entrance, whose writers only the topic's ACLs choose (step 3).
- **Traces and metrics.** As for [the ops service](../ops/README.md#choices): the OpenTelemetry Operator injects the Java agent (`instrumentation.opentelemetry.io/inject-java`), `values.yaml` names the collector, and without the agent the module records into no-ops.
