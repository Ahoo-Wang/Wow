---
title: Serve and Call the HTTP API
description: The routes a service serves from its Manifest, who the caller is, sending a command and choosing how long to wait, retries, streamed results, and errors.
outline: deep
---

# Serve and Call the HTTP API

You write zero controllers, DTO mappers, or OpenAPI specs: Wow derives a complete HTTP API directly from your service's Manifest—command endpoints, state reads, snapshot and event queries, datasets, service routes, and an OpenAPI 3.1 document—complete with caller authentication, multi-hop causal waits, idempotent retries, SSE streaming, and RFC 9457 error responses. This page covers wire-level HTTP behavior; for typed Kotlin service-to-service calls, see [Call Other Services](./calling-services), and for every route, header, and wire field, see the [HTTP API Reference](../reference/http).

## The routes

| Route | Serves |
| --- | --- |
| `POST /<context>/<aggregate>/{id}/<command>` | A command to an aggregate |
| `POST /<context>/<aggregate>/<command>` | A creating command whose aggregate id the server assigns; for an owner-id aggregate, any command to the caller's own aggregate |
| `DELETE /<context>/<aggregate>/{id}`, `POST …/{id}/wow.lifecycle.<command>` | Lifecycle commands; for an owner-id aggregate, also `DELETE /<context>/<aggregate>` and `POST /<context>/<aggregate>/wow.lifecycle.<command>` |
| `GET /<context>/<aggregate>/{id}/state`, `…/state/trace` | An aggregate's state and commit history ([Read State](./reading-state)); for an owner-id aggregate, also `GET /<context>/<aggregate>/state` |
| `POST /<context>/<aggregate>/snapshot/query`, `…/events/query` | Snapshot and event query models ([Query Snapshots](./queries), [Query Event Streams](./event-queries)) |
| `POST /wow/dataset/<context>/<dataset>/query` | A dataset published by the service ([Publish Datasets](./datasets)) |
| `<METHOD> /<context>/<path>` | A service route (`@ServiceRoute`, [Service Routes](./service-routes)): returns JSON (`200`), or `204 No Content` for `Unit` or a `null` nullable return (`responseOptional` in the Manifest and `204` beside `200` in OpenAPI) |
| `GET /wow/manifest`, `GET /wow/openapi` | The Manifest (`wow.http.manifest.enabled: true`, off by default) and the OpenAPI 3.1 document |

- **Owner-id aggregates:** Aggregates whose id is their owner's (such as the eShop basket) have one instance per owner. Their id-less routes target the caller's own aggregate, and no route generates an id ([One aggregate per owner](./ownership#one-aggregate-per-owner)).
- **Public vs. internal ports:** Client traffic hits the public port. The internal port serves cluster coordination and peer services only. An `@InternalCommand` ([Keep a command internal](./aggregates#keep-a-command-internal)) is mounted solely on the internal port—the public port returns `404`, and OpenAPI and generated clients omit it.

## Who the caller is

Every route authenticates incoming requests through the application's `CallerResolver` bean, turning credentials into a `Caller` (tenant, owner, space, subject, and attributes).

- **Development headers (dev profiles only):** When a profile listed in `wow.dev-profiles` is active, CoSec is off, and no custom `CallerResolver` bean is declared, the host reads caller identity from headers: `Wow-User` (subject), `Wow-Owner` (scope owner), `Wow-Roles` (comma-separated roles), `Wow-Tenant` (tenant, defaulting to `wow.tenant.default`), and `Wow-App` (application fact `app_id`). Because any client can forge these headers, a node outside `wow.dev-profiles` without a resolver refuses to start—even on a loopback `wow.internal.host`—and unless CoSec decides the requests, it also requires the service to state who authorizes commands, reads and `@ServiceRoute` routes ([Say who authorizes](../operate/security#say-who-authorizes)):

```bash
BUYER=(-H 'Wow-User: alice' -H 'Wow-Owner: alice')
EMPLOYEE=(-H 'Wow-User: erin' -H 'Wow-Roles: employee')
curl localhost:8083/eshop-ordering/order/order-1/state "${BUYER[@]}"
```

- **Caller levels:**
  - **Owner-level** (e.g., a buyer): carries an owner in its scope, so it reaches only its own aggregates.
  - **Tenant-level** (e.g., an employee): has no owner, and its resolver states `tenantLevel = true`, so it reaches all aggregates in its tenant subject to action-level authorization. The development headers state it for a named user without `Wow-Owner`.
  - **Neither** (e.g., the anonymous caller): has no owner and no such statement, so it reaches only the aggregates that record no owner.
  - **Anonymous:** a request without `Wow-User` maps to the anonymous caller of the default tenant. A resolver that returns `null` triggers `401 wow.auth.unauthenticated`; intentionally public services declare a resolver returning `CallerResolver.ANONYMOUS`.
- **Production with CoSec:** With `wow-cosec`, CoSec's resolver maps the authenticated principal and roles ([Secure a Deployment](../operate/security#authenticate-callers)). In the eShop's `cosec` profile (`wow.cosec.mode: gateway`), services read the gateway-forwarded identity, dev headers are disabled, and principals holding `employee` (`wow.cosec.tenant-level.roles`) become tenant-level callers. Tenant, owner, and space always come from the caller (space from `CoSec-Space-Id` under CoSec)—never from the path or body—except for an owner-id aggregate where a tenant-level caller names the owner via the path id ([Who names the id](./ownership#who-names-the-id)), or a caller permitted to act across scopes via `Wow-Scope`.
- **Custom WebFlux controllers, filters & routers:** Custom `@RestController` methods can inject `caller: Caller`, `caller: Caller?`, or `Optional<Caller>` directly; custom `WebFilter`s and functional routers (`coRouter`) inject the host's `PublicCallers` bean and call `publicCallers.callerOf(exchange)` / `publicCallers.callerOrNull(exchange)` or `publicCallers.callerOf(request)`. All three delegate to the host's `CallerResolver` (including decorators) and enforce the same public-port identity guardrails as Wow's own routes (`401 wow.auth.unauthenticated` when credentials are absent, or `null` / `Optional.empty()` for optional parameters and `callerOrNull`; `403 wow.auth.forbidden` for service identities, reserved subject prefixes, platform roles outside `(platform)`, or a mismatched space header), rendered as RFC 9457 `application/problem+json` by `GlobalErrors` (`wow.http.global-errors.enabled`, on by default). Do not call `CallerResolver.resolve` directly from application code. Other public-port checks do not apply to custom routes (`POST` without JSON is accepted, and internal-port headers are not rejected; see [Cross-site requests](../operate/security#cross-site-requests)).

## Send a command

```bash
curl -X POST localhost:8083/eshop-ordering/order/order-1/cancel-order \
  -H 'Content-Type: application/json' -H 'Wow-User: alice' -H 'Wow-Owner: alice' \
  -H 'Wow-Request-Id: 01JB2T6Q0Z' \
  -d '{"reason":"Ordered twice"}'
```

Send the command payload as JSON. A successful command returns `200` with its result: `status` (`succeeded`), the aggregate's `ref` and `version` after the commit, and any `results` added by the decision. Pass `If-Match: "n"` to enforce optimistic concurrency—if the aggregate is not at version `n`, the server returns `412`.

## Choose how long to wait

By default, a command waits until its snapshot reflects the commit, giving you read-your-own-write consistency out of the box. Override the wait point with `Wow-Wait` as a chain of hops:

| `Wow-Wait` | Answers when |
| --- | --- |
| `accepted` | The command passed admission (`202`) |
| `committed` | Its events are appended to the log |
| `snapshot` | Its snapshot holds the commit (default) |
| `committed > handled(OrderProcessSaga.onOrderAwaitingValidation) > committed(eshop-inventory)` | The saga derived its commands and the inventory service committed them |

Waits follow sagas across services: after a saga's `handled` hop, subsequent hops track the commands it derived. `Wow-Wait-Timeout` bounds the total wait (`10s` by default, capped at `wow.wait.max-timeout`). See [Waiting for Outcomes](../concepts/waits) for the full wait model.

## Retry safely

Attach a unique `Wow-Request-Id` to every command (use printable ASCII `0x20..0x7E` with no space at either end, at most 256 characters, never starting with `wow:`). Retrying with the same id is idempotent—if the command already committed, the server returns the original outcome with `duplicate: true` and the original version, never deciding it twice.

| Response | Meaning & action |
| --- | --- |
| `504 wow.wait.timeout` | The command **may have committed**. Retry with the same `Wow-Request-Id`. (Wow's Kotlin client leaves this retry to the caller.) |
| `504 wow.command.decide-timeout` | The decision timed out and **committed nothing**. Retry with the same `Wow-Request-Id` (left to the caller in Kotlin). |
| `503 wow.command.unknown`, `wow.storage.unavailable`, `wow.node.closing` | Transient failure. Retry with the same `Wow-Request-Id` (retried automatically by the Kotlin client). |
| `429 wow.command.busy` | Node backpressure. Retry after `Retry-After` with the same `Wow-Request-Id` (retried automatically by the Kotlin client). |
| Gateway 5xx / CoSec 5xx or 429 (no `retry` / no `urn:wow:error:`) | Outcome unknown (including non-Wow 500/502/504/524 pages and CoSec responses under default [`wow.cosec.problems: cosec`](../operate/security)). Safe to retry with the same `Wow-Request-Id` (Kotlin client auto-retries 503 only). |
| `4xx` with a domain code | Business rejection—do not retry as-is. If the wait extended past commit, inspect `result` first: [the refusal may have come from a downstream step](./calling-services#when-what-failed-came-after-the-command). |

Key idempotency rules to remember:

- **Keep the same `Wow-Request-Id` until the outcome settles:** Admission-stage refusals (`result` at `accepted`, or responses without a `result` like `401` or gateway `4xx`), retryable errors (`429`/`503`/`504`), unknown `wow.` codes, and unreadable or newer-format JSON object `result` payloads (which leave `mayHaveCommitted` true) do not settle an earlier unknown attempt. Keep reusing the original `Wow-Request-Id` until an answer arrives from command handling (`result` at `committed` without asking for `same-request`, or `409 wow.command.request-voided`, which settles even beside an unreadable `result`). Never resend under a new id for `wow.subscription.parked` or a downstream failure (`commandId != correlationId`). In TypeScript, use [`mayHaveCommitted(error)` and `settlesCommand(error)`](../typescript/commands#when-a-command-fails). For the complete retry-settlement and admission lookup matrix (including validator lookups and access-policy `wow.aggregate.not-found` edge cases), see [Retry and Idempotency](../reference/retry-and-idempotency).
- **One request id per logical command:** Send a modified command under a new id. The server matches reused request ids by command type alone without comparing bodies—reusing an id for a different known command type or another aggregate of the same type fails with `409 wow.command.request-id-reused` (scoped to a partition on MongoDB; an unknown command name on either side when the names differ during a rolling upgrade with `@Alias` answers `503 wow.command.unknown` instead). A command handled by a `CommandTransformer` is matched by command type and the aggregate named on the request: two requests naming no aggregate share one id even if their bodies name different targets, and the second returns as a duplicate rather than `409` ([Reject in a transformer](./rejections#reject-in-a-transformer)).
- **Id-less creation retries:** A creating command sent without an aggregate id receives a server-assigned id; retrying with the same `Wow-Request-Id` returns that exact same aggregate id.

## Stream the outcome

Send `Accept: text/event-stream` to receive Server-Sent Events (one event per hop stage, carrying the hop's result as JSON) and display real-time multi-service progress without polling (`Wow-Wait: accepted > committed > …`):

- **Stream lifecycle:** The route responds `200` as soon as the command is accepted, emits `: keep-alive` comments every 15 seconds, and closes with an `end` event after the final result. A stream that drops without `end` leaves the outcome unknown—retry with the same `Wow-Request-Id` (Wow's clients surface this as `wow.command.unknown`).
- **Retry semantics on streams:** The final result of a retried stream follows the same settlement rules as a non-streamed retry ([Retry and Idempotency](../reference/retry-and-idempotency)). If the Kotlin client itself sent the earlier unknown attempt before opening the stream, its `stream` fails with that earlier problem rather than emitting an admission-only refusal (while still emitting open outcomes like `wow.wait.timeout` or `wow.command.unknown`).
- **Content negotiation:** `Accept` honors quality weights (`q`): SSE is returned only when `text/event-stream` is explicitly listed with `q > 0` and at least `application/json`'s quality. A bare `*/*` returns JSON, `q=0` rejects a media type, and rejecting every supported type returns `406`.

Snapshot `list` queries stream rows in the same SSE format and support resumption via `Last-Event-ID` ([Query Snapshots](./queries#over-http)).

## Read an error

Every error is returned as an RFC 9457 problem (`application/problem+json`):

- **Standard fields:** `type` is `urn:wow:error:<code>`, repeated in `code` and `status`; `violations` lists field-level validation failures; command problems include the full command result under `result`. Always branch on `code`, never on human-readable messages.
- **Status mapping:** Domain rejections use their `@ErrorCode(status)` ([Rejections and Error Codes](./rejections)); framework codes are listed in [Error Codes](../reference/error-codes).
- **Custom application routes:** Unreadable requests return `wow.request.malformed` (with `violations` naming the parameter, the Jackson member path such as `orderItems[0].deliveryTime.deliveryCycle.end` using `{key}` for map entries, or `body` when syntax is broken); `@Valid` / method-constraint failures return `wow.request.invalid`; unknown routes, methods, or media types return a status-only problem ([HTTP API](../reference/http#application-routes)). Application exceptions return your custom code when matched by a problem mapper ([HTTP API](../reference/http#mapped-failures)), or an opaque `500` otherwise.

## Generated clients

In practice you rarely assemble these HTTP requests by hand: generate typed TypeScript clients directly from the Manifest with `wow-generator`, and call between Kotlin services using the typed `CommandClient` ([Call Other Services](./calling-services)).
