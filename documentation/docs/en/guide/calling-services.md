---
title: Call Other Services
description: Send command objects to any context with the typed command client, in process, through a command topic or over HTTP; configure peers, service and user modes, and call commands by name.
outline: deep
---

# Call Other Services

Inside a Wow service, application code—service routes, custom controllers, and background jobs—uses the host's typed `CommandClient` to send commands to any aggregate with the exact same Kotlin API whether that aggregate lives in-process, behind a peer's Kafka command topic, or over HTTP. The client resolves routing directly from your models and peer `*-api` contracts on the class path with zero URLs or serialization glue. (In a saga, derive commands declaratively instead: [Write a Saga](./sagas). From a non-Wow application, see [Call Wow from Other Services](./calling-from-other-services).)

## Send a command

Inject the host's `CommandClient` bean, select the caller with `of(caller)` (inside a service route, use `call.commands` instead so it honors the route's scope: [Service Routes](./service-routes)), and send the command object with the target aggregate id:

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#send -->

```kotlin
val ref = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "client-alice-1")
val submitted = basket.bean<CommandClient>().of(alice).wait(SubmitOrder(items), "client-alice-1")
submitted.ref.assert().isEqualTo(ref)
```

No path or aggregate type name is needed: the client resolves the aggregate type from the command class via the service's models and class-path contracts. Creating commands can omit the id to let the server assign one.

| Call | Answers |
| --- | --- |
| `send(command, id)` | The result once accepted (for a peer command: once acknowledged by its command topic, or once committed over HTTP in `service` mode) |
| `wait(command, id)` | The result of the wait plan. Defaults to `snapshot` in-process/user-mode HTTP, or `committed` for peer topics/service-mode HTTP ([How far a wait goes](#how-far-a-wait-goes)) |
| `stream(command, id)` | A `Flow` of results for each wait hop (final element matches `wait`); collecting the flow sends the command. Over HTTP in `service` mode, emits that single commit result |

Import the extension calls from `me.ahoo.wow.api.client` (e.g., `import me.ahoo.wow.api.client.wait`). Request customization options:

- **Target by `id` or `ref`:** Pass an `id` or `to = ref` (carrying type, optional id, and tenant). These are separate overloads—passing both will not compile.
- **Request builder block:** Every call accepts a `CommandRequest.Builder` lambda, e.g., `wait(command, id) { wait(WaitPlan.COMMITTED); requestId(key) }`, supporting `to(ref)`, `type` (required for universal lifecycle commands like `DeleteAggregate`), `wait` plan and `timeout`, idempotent `requestId` (auto-generated if omitted; over HTTP the Kotlin client requires printable ASCII `0x20..0x7E` with no space at either end and refuses anything else before sending with `CommandRejectedException` / `wow.command.malformed`, while in-process sends and command topics also take text outside ASCII within admission's limits—at most 256 characters, no unpaired UTF-16 surrogate, never `wow:`—and saga business keys accept any non-blank text), `expectedVersion`, and cross-scope targeting via `targetScope` (`TargetScope.of(tenant, scope)`) or `targetTenant`. Otherwise the caller's own tenant and scope apply (a `targetTenant` alone uses the caller's scope in that tenant, both in-process and over HTTP).
- **Pre-built requests:** Pass a request built with `command.toCommandRequest(id) { … }` (`import me.ahoo.wow.api.client.toCommandRequest`) or `CommandRequest.builder(command)` directly (supplying a builder block alongside an already-built `CommandRequest` fails).
- **Accountable callers only:** Commands have no trusted mode. Without `of(caller)`, the client sends as the anonymous caller; system jobs must pass their own service caller.

## What comes back

`send` and `wait` return only succeeded results; any rejection or failure throws:

| Exception | When | Retry |
| --- | --- | --- |
| `CommandRejectedException` | Rejected by the aggregate or admission (unknown, malformed, invalid, or forbidden). Exposes `code`, `error`, and field `violations` | No—the same request will be rejected again. Check whether [a downstream step failed](#when-what-failed-came-after-the-command) |
| `WowProblemException` | Technical failure (busy/closing node, unavailable store or broker, wait timeout). Exposes `code`, `status`, and any peer `violations` (e.g., `wow.request.invalid`) | Follow `retry` and `retryAfter` (`SAME_REQUEST`, `NEW_REQUEST`, or `NONE`) |

- **Retry & settlement semantics:** Branch on both the exception type and `retry`. `SAME_REQUEST` (`wow.command.unknown`, `wow.wait.timeout`) means the command may have committed—always supply an explicit `requestId` and keep reusing it until an outcome settles at command handling (`COMMITTED` with `retry != SAME_REQUEST`, or `wow.command.request-voided`); `NEW_REQUEST` committed nothing; `NONE` (`wow.command.failed`) will fail identically again. Always generate a fresh `requestId` when modifying a command body, and if an HTTP exception's `requestId` starts with `wow:` (auto-derived by a service route or decide function), retry the enclosing route or decision under its own `Wow-Request-Id` rather than resending the derived id directly ([Service Routes](./service-routes#parameters), [Retry and Idempotency](../reference/retry-and-idempotency)).
- **Command-topic refusals:** Commands sent via a peer's Kafka command topic are decided asynchronously after `send` returns `ACCEPTED`. Peer-side refusals surface to a `wait` for `COMMITTED` while it is open (unless the peer disables `wow.kafka.command-intake.enabled` for ledger-only intake, which passes commands over without a receipt or signal so `wait` times out). Regardless of waiters, the peer increments `wow.command.refusals` by aggregate and code ([Observability](../operate/observability)) and logs a `WARN`. If a peer authorizer fails transiently, the peer keeps and retries the command, parking it in its failure ledger if the failure persists ([Commands on a topic](../reference/protocols#commands-on-a-topic)).
- **Streaming:** `stream` emits every hop result regardless of status, except when an earlier attempt by the same client remained unknown and the retry returns an attempt-only failure—in that case `stream` fails with the earlier problem. See [Rejections and Error Codes](./rejections#what-the-caller-receives) for catching rejections by code.

### When what failed came after the command

A wait terminates at the first failing hop, so either exception may report a failure *after* the original command already committed. Inspect the exception's `result`:

- **The command itself failed/was rejected** when `hop.stage` is `ACCEPTED` or `COMMITTED` and `commandId == correlationId`.
- **The command already committed** when `hop.stage` is `HANDLED`, or when `commandId != correlationId` (a saga-derived command). The failure occurred in a downstream handler or derived command.
- **`wow.subscription.parked` never means the command was rejected.** At `HANDLED`, the command committed and a downstream subscription parked; at `COMMITTED`, the command is queued behind an earlier parked command on the same aggregate and will run once that entry is retried or skipped.

In the last two cases, never resend under a new `requestId` (it would execute twice). Retrying with the original `requestId` is safe—over HTTP the exception's `requestId` gives you that id; otherwise keep it yourself, because a derived command's result reports its own id.

## Where each command goes

| Aggregate location | Transport used by `CommandClient` |
| --- | --- |
| Same service | In-process (zero serialization) |
| Peer context (default) | Peer's Kafka command topic `wow.<context>.commands`; `send` returns on topic ack |
| Peer configured under `wow.peers` | HTTP to the peer service |

The client discovers peers automatically from `*-api` contracts on the class path—your application only needs the peer's `*-api` dependency.

Commands and reads are routed apart. `CommandClient` puts a peer's command on its Kafka command topic unless `wow.peers` lists the peer. `QueryApi` reads every peer whose `*-api` contract is on the class path over HTTP, with no `wow.peers` entry; `wow.peers.<context>` is there to override the mode, URL, or timeout. An entry added for the reads sends that peer's commands over HTTP too.

### How far a wait goes

| Transport | Default wait return point | Permitted wait plans |
| --- | --- | --- |
| In-process | `snapshot` (or `committed` if snapshots are disabled) | Any stage or multi-hop chain |
| Peer command topic | Peer's `committed` | `accepted`, `committed` |
| HTTP (`service` mode, default) | Peer's `committed` | `accepted`, `committed` (both answered at commit) |
| HTTP (`user` mode) | `snapshot` (or `committed` if snapshots are disabled) | Any stage or multi-hop chain |

Requesting an unsupported stage (`snapshot`, `queryable`, `handled(…)`, or a cross-context hop) over a peer topic or service-mode HTTP fails locally before sending: `wait` throws `CommandRejectedException` (`wow.wait.invalid`) and `stream` emits the rejected result. When a peer command returns at `committed`, achieve read-your-own-write via `state(id, minVersion)` ([Read your own write](./reading-state#read-your-own-write)); list queries include the update once the peer writes its snapshot.

## Configure a peer over HTTP

Peers are called over HTTP, for reads and for the commands of peers configured under `wow.peers.<context>`, in one of two modes (`wow.peer.mode` or per-peer `mode`). Discovery finds internal ports only, so a peer in `user` mode needs its `public-url`:

| Mode | Target port & URL | Caller identity | Wait reach |
| --- | --- | --- | --- |
| `service` (default) | Internal port (`url`) | This service (`Wow-Service`), acting on behalf of the specified caller | Up to `committed` (further hops refused) |
| `user` | Public port (`public-url`) | End user, forwarding request headers (`wow.peer.forwarded-headers`, default `Authorization, Wow-Space`, plus `CoSec-Identity` when [trusted in gateway mode](../operate/security#run-services-in-gateway-mode)) | Full wait plan |

In `service` mode, the client identifies itself via `Wow-Service` (`wow.service`). Because the internal port is isolated to platform pods, the peer trusts this header and enforces any allow-list under its `wow.callers`. Synchronous saga calls use the same `url`. Only `service` mode can reach a peer's `@InternalCommand`s ([Keep a command internal](./aggregates#keep-a-command-internal)); `user` mode hits public routes and gets `404`. For example, the eShop basket calls ordering's internal port:

<!-- sample: examples/eshop/basket/basket-server/src/main/resources/application.yaml#calls -->

```yaml
# The checkout saga submits the order to the ordering service synchronously, through its command
# gateway on its internal port (wow.internal.port there; its public port refuses a call), naming this service
# (Wow-Service), which the ordering service lists the commands of (wow.callers there).
peers:
  eshop-ordering:
    url: http://127.0.0.1:9093
```

Key peer configuration and authorization rules:

- **Caller propagation & authorization (`service` mode):** The client asserts the caller's tenant, owner, space, subject, application, cross-scope reach, and explicit target (`targetScope`, `QueryApi.of(caller, target)`, or `Wow-Scope`) in `Wow-Call` ([Wire Protocols](../reference/protocols#wow-call)). The peer enforces its own scope, fixed-tenant, `(platform)`, and reserved-subject (`service:`, `system:`) rules, records the caller without causation, and applies public-port refusals (`403` for undecided operational commands, `404` for internal commands, `400` for caller-supplied `wow:` request ids). Because `Wow-Call` carries no roles or extra attributes, role-based access policies and CoSec's `CommandAuthorizer` will not match/will deny these calls (with default `wow.cosec.authorizer.enabled: false`, CoSec's public-edge filter is bypassed and the peer authorizes via admission, `wow.callers`, custom `CommandAuthorizer`s including `CommandAuthorizer.operational`, kernel guards, and access policies). When the peer must evaluate caller roles or CoSec per-action rules, use `user` mode to forward the caller's credential, or add a custom `CommandAuthorizer` on the peer.
- **Trusted service calls vs. regular caller requests:** Only two calls remain trusted derived commands in the root's tenant/scope: synchronous saga calls, and explicit self-service calls via `commands.of(Caller.ofService(name))` matching this service's own `wow.service` (or `spring.application.name`). Every other call—another service's identity, a passed-in caller, or bare `commands` (anonymous)—runs as a normal request under public-port rules (anonymous has no subject/owner/space in the default tenant, is allowed in default or fixed non-platform tenants on aggregates that record no owner unless blocked by an access policy, and gets `403` in unreserved targets or `(platform)`, or `404 wow.aggregate.not-found` / `403` under a restrictive policy). `@InternalCommand` is refused locally unless sent as the service's own identity. In `user` mode, targets travel via `Wow-Scope`, and a decide function's auto-derived `wow:` request id ([Remote calls in a decide function](./rejections#remote-calls-in-a-decide-function)) is rejected locally because public ports refuse framework-namespace ids—supply a deterministic business `requestId` or use `service` mode.
- **Authenticated service root identity:** A peer recognizes only `service:<Wow-Service>` (`wow.service` or `spring.application.name`, regardless of Manifest name) as the calling service itself. Subscription handlers and `context.queries.revealed()` read peers under this identity in the handled commit's tenant.
- **Peer entry naming & environment variables:** Write peer context keys verbatim in YAML (e.g., `eshop-ordering`). Because Spring relaxed binding strips dashes and environment variables cannot include them (`WOW_PEERS_ESHOPORDERING_URL` binds `eshopordering`), startup fails if an unknown peer key matches a known context after relaxed normalization. Define the entry in YAML (then override via `WOW_PEERS_ESHOP_ORDERING_URL` or `SPRING_APPLICATION_JSON`, as Helm's `settings` does), and remove any entry pointing to the service's own context (self-calls never use HTTP).
- **Peer discovery (`dns`, `static`, `spring-cloud`):** Without a `url`, `wow.peer.discovery: dns` (the default) queries SRV records matching `wow.peer.dns.name-template` (`_internal._tcp.{service}-cluster.{namespace}.svc`, where `{service}` comes from the peer's `wow { service }` contract and `{namespace}` from `wow.peer.dns.namespace` or the pod's service account). For peers in another namespace, map them in YAML or `SPRING_APPLICATION_JSON` (not env vars, which lose dashes):

```yaml
wow:
  peer:
    dns:
      namespaces:
        eshop-payment-service: payments
```

  Missing namespace configuration off-Kubernetes fails fast naming the keys to set. Requests round-robin across nodes, skipping unreachable, starting, closing, or standby nodes within the same attempt. Records refresh every 30s (or immediately if all connections fail); failed or >5s lookups keep cached records and coalesce concurrent refreshes, logging no-record, resolver-timeout, and outage failures separately. Nodes that accept a request without answering in time are bypassed until they recover or DNS refreshes ([A peer node that stops answering](../operate/kubernetes#a-peer-node-that-stops-answering)). Use `wow.peer.discovery: static` for explicit `url`s, `wow.peer.discovery: spring-cloud` for Spring Cloud registries ([Spring Cloud Discovery](../operate/spring-cloud)), or a custom `PeerDiscovery` bean. Saga calls use the exact same discovery without extra config.
- **Timeouts & retries:** `wow.peer.timeout` (default `35s`, excluding DNS lookups) bounds non-wait requests (queries and state reads). Commands and saga calls propagate `Wow-Wait-Timeout` and wait that duration plus a grace window so the peer can return `504`. A saga call waits for `wow.wait.default-timeout` or the remaining upstream wait if longer (capped at `wow.peer.timeout`/context timeout), so upstream waiters can extend but never shorten saga work. Unresponsive connect attempts fail over within at most one extra second ([A peer node that stops answering](../operate/kubernetes#a-peer-node-that-stops-answering)). Transient transport failures retry per `wow.peer.retry.*`. See [Close the internal port](../operate/security#close-the-internal-port) for peer admission policy.

## Call a command by name

Consoles, gateways, and generic tools can call peers without depending on their `*-api` jar. Configure `wow.peers.<context>.contract: manifest` and send a `NamedCommand` (`context.aggregate.Command` + JSON body). The client fetches `GET /wow/manifest` (always enabled on the internal port in `service` mode; requires `wow.http.manifest.enabled: true` on the public port in `user` mode) and rejects undeclared commands before sending anything.

## Outside a Wow host

Non-Wow JVM applications construct clients directly via `WowClient.service(name, endpoints, options)` or `WowClient.user(credential, endpoints, options)` with `endpoints` and optional `WowClientOptions` (timeouts/retries). `client.commands` exposes the same `CommandClient` using peer `*-api` `contract` artifacts on the class path. See [Call Wow from Other Services](./calling-from-other-services) for ports, identities, and headers.
