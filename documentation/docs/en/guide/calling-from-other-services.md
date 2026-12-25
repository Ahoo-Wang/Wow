---
title: Call Wow from Other Services
description: How an application that is not a Wow service calls one, from outside through the gateway, from the JVM with WowClient, from other languages with OpenAPI clients, or asynchronously from the published streams; the headers to send, the error codes, and why to consume streams rather than write command topics.
outline: deep
---

# Call Wow from Other Services

An application does not need to adopt the Wow runtime to integrate cleanly with a Wow service. Whether you are building a BFF, migrating a legacy backend, running a polyglot job, or integrating a partner system, you can choose from four clear entry paths—each bound to a single port and a single trust model. (For one Wow service calling another, use the host's `CommandClient`: [Call Other Services](./calling-services).)

## Choose the way in

| Caller | Entry path | Identity |
| --- | --- | --- |
| External client (browser, mobile app, partner) | API gateway → public routes | End user authenticated by the gateway; service maps the asserted identity to a `Caller` |
| Platform JVM application | `WowClient` (`user` mode → public routes; `service` mode → internal port) | `user` mode: end user via forwarded credential. `service` mode: named service acting for its caller |
| Non-JVM application | Client generated from `GET /wow/openapi` (or TypeScript `wow-generator`), via gateway | End user or gateway-authenticated service account |
| Reactive / downstream consumer | Context's published Kafka streams | None—reads as an independent consumer group without sending commands |

Keep the trust boundaries strict: the public port accepts traffic from the gateway (unless CoSec enforces authentication in-service), while the internal port is isolated to trusted platform services ([Secure a Deployment](../operate/security)). Because the internal port trusts the caller's declared service name, reserve `service` mode strictly for reviewed platform applications; everything else routes through the gateway as the end user.

## From the JVM

`WowClient` provides the same typed `CommandClient` and `QueryApi` experience outside a Wow host. Depend on each peer's `*-api` `contract` feature—in Gradle, `implementation("com.example:ordering-api:1.0.0") { capabilities { requireFeature("contract") } }`, or in Maven, the companion `contract` classifier JAR—then construct the client in either mode:

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import java.net.URI

// In user mode, through the gateway, as the end user whose credential it forwards.
val asUser = WowClient.user(
    credential,
    EndpointResolver.of(mapOf("eshop-catalog" to URI.create("https://gateway.internal"))),
)

// In service mode, at the internal port, as the service it names.
val asService = WowClient.service(
    "storefront-app",
    EndpointResolver.of(emptyMap(), mapOf("eshop-catalog" to URI.create("http://catalog.internal:9092"))),
)
```

- **`client.commands` and `client.queries`:** Identical API to a Wow service's own beans. In `service` mode, each request carries `Wow-Service`, subject to the peer's `wow.callers.<service>` allow-list.
- **Dynamic service discovery:** On Spring Cloud, pass `lb://<service>` endpoints resolved via Spring Cloud LoadBalancer ([Resolve `lb://`](../operate/spring-cloud#load-balancer)). If you implement a custom `EndpointResolver` (registry, DNS, or sidecar), also override `reaches` to declare the contexts it serves: an empty lookup then fails as retryable `wow.peer.unavailable` instead of an unretryable missing-URL configuration error.

## From other languages

`GET /wow/openapi` exposes the OpenAPI 3.1 specification for all public routes (internal commands omitted; see [OpenAPI and springdoc](./openapi)). Generate a client in your target language and point it at the gateway. For TypeScript, prefer `wow-generator` from the Manifest—it preserves typed wait plans and query fields that OpenAPI cannot express ([Generated clients](./http#generated-clients)).

## Send the headers

Commands are JSON `POST` requests to `/<context>/<aggregate>/{id}/<command>`. Include these headers for idempotency, wait control, and optimistic concurrency:

| Header | When to send | Purpose |
| --- | --- | --- |
| `Wow-Request-Id` | Every command (new UUID per logical command; same UUID on retry) | Guarantees idempotency: retries return the original result as `duplicate`, never deciding twice |
| `Wow-Wait` | When default `snapshot` does not fit | Sets the wait target: `accepted`, `committed`, `snapshot`, `queryable`, or `handled(<processor>.<function>)` |
| `Wow-Wait-Timeout` | When default `10s` does not fit | Caps wait duration (up to `wow.wait.max-timeout`) |
| `If-Match` | When enforcing optimistic concurrency | Rejects with `412` if the aggregate version differs |
| `Authorization` | Per gateway authentication scheme | Gateway verifies credentials and forwards caller identity |

<!-- sample: fragment -->

```bash
curl -X POST https://gateway.example.com/bank/account/alice/deposit \
  -H 'Authorization: Bearer <token>' \
  -H 'Content-Type: application/json' \
  -H 'Wow-Request-Id: 01937c2e-7b1a-7c4e-9f0e-2d1b8a6c5e3f' \
  -H 'Wow-Wait: committed' \
  -H 'Wow-Wait-Timeout: 5s' \
  -d '{"amount": 100}'
```

Reuse the same `Wow-Request-Id` after any lost response, and always generate a new id when changing a command's body (the server matches reused ids by command type without comparing bodies). See [HTTP API](../reference/http#request-headers) for all headers and [Retry and Idempotency](../reference/retry-and-idempotency) for full idempotency rules; `WowClient` manages these automatically.

## Read the answer

A succeeded command returns `200` with its result (`202` when waiting only for `accepted`). Every other response is an `application/problem+json` problem carrying `code` and `retry`:

| `retry` | Action |
| --- | --- |
| `none` | Do not resend as-is. Before fixing and resending under a new id, verify the refusal occurred before commit: `wow.subscription.parked` carries `none` even though the command already committed (`HANDLED`) or is queued behind an earlier command (`COMMITTED`) ([what failed came after the command](./calling-services#when-what-failed-came-after-the-command)) |
| `same-request` | Retry with the same `Wow-Request-Id` after `Retry-After` |
| `new-request` | Retry as a new request after `Retry-After` |

After a lost response, keep reusing the original `Wow-Request-Id` until an answer settles from command handling (`result` at `committed` with `retry != same-request`, or `wow.command.request-voided`)—never switch to a new id while the first attempt may have committed (check aggregate state first, and watch for `wow.subscription.parked` or `commandId != correlationId`). See [Retry and Idempotency](../reference/retry-and-idempotency) for the full settlement rules.

Most common status and error codes:

| Code | Status | Meaning |
| --- | --- | --- |
| `wow.command.invalid` | 400 | Command failed validation; see `violations` per field |
| `wow.auth.unauthenticated`, `wow.auth.forbidden` | 401, 403 | Missing/invalid identity, or caller lacks permission |
| `wow.aggregate.not-found` | 404 | Aggregate does not exist (or is hidden by scope/access policy) |
| Domain code (e.g., `bank.account.insufficient-balance`) | 422 (default) | Business rejection declared by the domain contract |
| `wow.aggregate.version-mismatch` | 409 (`412` with `If-Match`) | Aggregate version did not match expected version |
| `wow.command.busy` | 429 | Backpressure; retry after `Retry-After` with the same `Wow-Request-Id` |
| `wow.node.closing`, `wow.storage.unavailable` | 503 | Node shutting down or store unreachable; retry with the same `Wow-Request-Id` |
| `wow.wait.timeout` | 504 | Wait timed out; command may have committed—retry with the same `Wow-Request-Id` |

See [Error Codes](../reference/error-codes) for all framework codes and [Rejections and Error Codes](./rejections) for domain codes.

## Consume the published streams

Downstream applications reacting to domain changes consume the context's published Kafka streams: `wow.<context>.<aggregate>.state` emits one record per commit with its events and resulting state ([External consumers](./published-streams#external-consumers)). Published streams are contract-governed and protected by Manifest compatibility checks just like commands.

To mutate state in a Wow context, always call its HTTP API—never write directly to its command topic (`wow.<context>.commands`):

- **No caller authentication:** The service does not authenticate records on the command topic; anyone who can write to it can spoof any operator, tenant, and scope. Keep the topic restricted to platform services ([Restrict the command topics](../operate/security#restrict-the-command-topics)).
- **No feedback loop:** Topic writes receive no result, rejection code, or wait signal.
- **Internal transport only:** The command topic is an internal Wow service-to-service mechanism, not an external integration contract.
