---
title: Serve and Call the HTTP API
description: The routes a service serves from its Manifest, who the caller is, sending a command and choosing how long to wait, retries, streamed results, and errors.
outline: deep
---

# Serve and Call the HTTP API

A service serves an HTTP API derived from its Manifest: a route per command, the state of every aggregate, the snapshot and event queries, the service's datasets, and the Manifest and its OpenAPI document. There is no controller to write. This page covers what a client does with it: authenticate, send a command, wait for the outcome, retry safely, and read errors. [HTTP API](../reference/http) lists every route, header and field.

## The routes

| Route | Serves |
| --- | --- |
| `POST /<context>/<aggregate>/{id}/<command>` | A command to an aggregate |
| `POST /<context>/<aggregate>/<command>` | A creating command whose aggregate id the server gives; of an aggregate whose id is its owner's, any command to the caller's own |
| `DELETE /<context>/<aggregate>/{id}`, `POST …/{id}/wow.lifecycle.<command>` | The lifecycle commands; of an aggregate whose id is its owner's, also `DELETE /<context>/<aggregate>` and `POST /<context>/<aggregate>/wow.lifecycle.<command>` |
| `GET /<context>/<aggregate>/{id}/state`, `…/state/trace` | An aggregate's state and history ([Read State](./reading-state)); of an aggregate whose id is its owner's, also `GET /<context>/<aggregate>/state` |
| `POST /<context>/<aggregate>/snapshot/query`, `…/events/query` | The query models ([Query Snapshots](./queries), [Query Event Streams](./event-queries)) |
| `POST /wow/dataset/<context>/<dataset>/query` | A dataset of the service |
| `<METHOD> /<context>/<path>` | A service route (`@ServiceRoute`, [Service Routes](./service-routes)): its function's answer as JSON; `204 No Content` for a function that returns `Unit`, and for one that returns a nullable value when it is `null`, which the Manifest marks `responseOptional` and the OpenAPI document lists beside `200` |
| `GET /wow/manifest`, `GET /wow/openapi` | The Manifest (with `wow.http.manifest.enabled: true`, off by default) and the OpenAPI 3.1 document of these routes |

An aggregate whose id is its owner's, such as the eShop's basket, has one per owner: its routes without an id mean the caller's own aggregate, and no route generates its id ([One aggregate per owner](./ownership#one-aggregate-per-owner)). The routes are on the public port. The internal port serves the cluster and other services, never a client. An internal command (`@InternalCommand`, [Keep a command internal](./aggregates#keep-a-command-internal)) has its routes on the internal port alone: the public port answers them as unknown paths, and its OpenAPI document and generated clients leave the command out.

## Who the caller is

Every route authenticates its request through the application's `CallerResolver` bean, which turns the request's credentials into a caller: its tenant, its owner and space, its subject and attributes. In a development profile (a profile of `wow.dev-profiles`), with CoSec off and no resolver of the application's, the host reads the caller from headers, standing in for an identity provider: `Wow-User` names the subject, `Wow-Owner` the owner of its scope, `Wow-Roles` its roles (comma-separated), `Wow-Tenant` its tenant (`wow.tenant.default` without it) and `Wow-App` the application it calls in (the request fact `app_id`). Any client sets them, so a node outside such a profile without a resolver refuses to start, whatever address it binds: a loopback `wow.internal.host` states no development:

```bash
BUYER=(-H 'Wow-User: alice' -H 'Wow-Owner: alice')
EMPLOYEE=(-H 'Wow-User: erin' -H 'Wow-Roles: employee')
curl localhost:8083/eshop-ordering/order/order-1/state "${BUYER[@]}"
```

- A buyer is an **owner-level** caller: its scope has an owner, so it reaches only its own aggregates.
- An employee is a **tenant-level** caller: no owner, so it reaches every aggregate of its tenant, and action-level authorization decides what it may do.
- A request without `Wow-User` is the anonymous caller of the default tenant. A resolver that returns `null` answers `401 wow.auth.unauthenticated`. A service that is anonymous on purpose declares a resolver bean returning `CallerResolver.ANONYMOUS`.

With `wow-cosec`, CoSec's resolver does this from the authenticated principal and its roles ([Secure a Deployment](../operate/security#authenticate-callers)). The eShop's services run that way behind the CoSec gateway: their `cosec` profile reads the identity the gateway forwards (`wow.cosec.mode: gateway`), the development headers above step aside, and an employee is a principal with the role `employee` (`wow.cosec.tenant-level.roles`). The tenant, owner and space come from the caller, never from the path or the body (on a CoSec host the space is the one CoSec accepted from `CoSec-Space-Id`), but for an aggregate whose id is its owner's, whose owner a caller with no owner names by the id in the path ([Who names the id](./ownership#who-names-the-id)); a caller allowed to act across scopes names another in `Wow-Scope`.

Custom Spring WebFlux `@RestController` methods can declare a `Caller` parameter directly (`caller: Caller`, `caller: Caller?`, or `Optional<Caller>`): the host resolves it through the same `CallerResolver` bean and enforces the same public-port identity guardrails, answering `401 wow.auth.unauthenticated` when a required `Caller` is absent and passing `null` (or `Optional.empty()`) for optional parameters. The other checks of the public port do not reach a controller: its `POST` is taken without a JSON type, and the internal port's headers are not refused ([Cross-site requests](../operate/security#cross-site-requests)). Custom `WebFilter`s and WebFlux integrations can call `callerResolver.resolve(exchange)` directly without wrapping the `ServerWebExchange` into a `ServerRequest` by hand.

## Send a command

```bash
curl -X POST localhost:8083/eshop-ordering/order/order-1/cancel-order \
  -H 'Content-Type: application/json' -H 'Wow-User: alice' -H 'Wow-Owner: alice' \
  -H 'Wow-Request-Id: 01JB2T6Q0Z' \
  -d '{"reason":"Ordered twice"}'
```

The body is the command's JSON. A success answers `200` with the command's result: its `status` (`succeeded`), the aggregate's `ref` and `version` after the commit, and the `results` the decision added. `If-Match: "n"` sends the command only if the aggregate is at version `n`, else `412`.

## Choose how long to wait

By default a command answers once its snapshot holds the commit, so a read right after sees it. `Wow-Wait` asks for another point, as a chain of hops:

| `Wow-Wait` | Answers when |
| --- | --- |
| `accepted` | The command passed admission (`202`) |
| `committed` | Its events are appended |
| `snapshot` | Its snapshot holds the commit (the default) |
| `committed > handled(OrderProcessSaga.onOrderAwaitingValidation) > committed(eshop-inventory)` | The saga derived its commands and the inventory committed them |

A wait follows sagas across services: after a saga's `handled` hop, the next hops apply to the commands it derived. `Wow-Wait-Timeout` bounds the wait (`10s` by default, at most `wow.wait.max-timeout`). [Waiting for Outcomes](../concepts/waits) explains the model.

## Retry safely

Give every command a `Wow-Request-Id`. A retry with the same id is answered as already done, with `duplicate: true` and the original version, and is never decided twice. So:

- `504 wow.wait.timeout`: the command **may have committed**. Retry with the same request id. Wow's Kotlin client leaves this retry to its caller, since only the caller knows whether to wait longer; it sends the 503s and the 429 below again by itself.
- `504 wow.command.decide-timeout`: the command's decision did not finish in time, and the command **committed nothing**. Retry with the same request id; Wow's Kotlin client leaves it to its caller, as a decision that hangs would hang again.
- `503 wow.command.unknown`, `wow.storage.unavailable`, `wow.node.closing`: retry with the same request id.
- `429 wow.command.busy`: retry after `Retry-After`.
- A gateway's own 5xx, a body that is no Wow problem (an ingress's, a load balancer's or a CDN's page), such as a 500, 502, 504 or 524, or JSON with a `code` of the gateway's own but neither the `retry` every Wow problem carries nor a `urn:wow:error:` type: the gateway does not say whether the node behind it took the command, so its outcome is unknown. Sending it again with the same `Wow-Request-Id` is safe, and answers a command that did commit as the duplicate it is. Wow's clients leave this retry to their caller, as for `wow.wait.timeout`; a 503 alone the Kotlin client sends again by itself. CoSec's own problems on a 5xx or a 429 carry no `retry` either, whether the gateway in front answers them or the service itself, as [`wow.cosec.problems: cosec`](../operate/security), the default, has it. Wow's clients read them the same way, a refusal before any route included: as one to send again with the same request id, though nothing was carried out.
- An answer to a retry that was given at admission: a refusal, its `result` at the hop `accepted`, whatever its status; or one without a `result`, such as a 401, a body that does not parse, or a gateway's own 4xx. The same goes for one that asks for the same request id again: a `429 wow.command.busy` or a `503 wow.storage.unavailable` says that this attempt committed nothing, a `504 wow.wait.timeout` or a `503 wow.command.unknown` that this one is open too. None of them says anything of the attempt before, so a command whose outcome was unknown stays unknown. A `wow.command.invalid` at `accepted` does not either, though the service looks the request id up before it answers one (except for commands relayed to a peer context and sharded schedule jobs): a command that committed and that its validators refuse by now is answered as the duplicate it is, but the attempt before may still be running. Keep its request id until an answer comes from where the command is handled, with a `result` at `committed` that does not ask for the same request id again, a 403 too, or is `409 wow.command.request-voided`. Two such results say that the command was carried out or still will be, so never send it under a new id: `wow.subscription.parked`, and one whose `commandId` is not its `correlationId` ([what failed came after the command](./calling-services#when-what-failed-came-after-the-command)). Nor does a failure by a `wow.` code you do not know settle anything, or a result of a status, a stage or a format you do not know: a newer service's. One may hide a commit: under an access policy, `wow.aggregate.not-found` to a caller whose claims have changed since, who may no longer learn of it. Wow's Kotlin client then fails with the earlier attempt's problem; in TypeScript, [`mayHaveCommitted(error)`](../typescript/commands#when-a-command-fails) says when an outcome is unknown, and `settlesCommand(error)` when its id is done with.
- A rejection (`4xx` with a domain code): do not retry; the same request is rejected again. When the wait went on past the commit, look at the `result` first: [what was refused may have come after the command](./calling-services#when-what-failed-came-after-the-command), which has then committed.

A request id identifies the request: send a changed command under a new id. The server recognises a reused request id by its command type alone and does not compare the command body, so a retry of the same command type under the same id is answered with the first outcome whatever its body; a different command type under the same id, or the same id on another aggregate of the type, is refused (`409 wow.command.request-id-reused`; on MongoDB, within a partition). A command a `CommandTransformer` takes is recognised by the command type and the aggregate its request names: two requests that name no aggregate are one request under one id, even when their bodies name different targets, and the second is answered as a duplicate, not `409` ([Reject in a transformer](./rejections#reject-in-a-transformer)).

A creating command sent without an id gets one; a retry with the same request id gets the same one.

## Stream the outcome

With `Accept: text/event-stream`, a command answers one server-sent event per hop it reaches, named after the hop's stage, its data the result at that hop, until the wait ends. A client shows progress without polling: accepted, committed, then each service the chain crosses, naming the hops it wants to see (`Wow-Wait: accepted > committed > …`). The stream answers `200` once the command is accepted, writes a `: keep-alive` comment every 15 seconds while the stream runs, and ends with an `end` event after the last result, which says the stream is whole. A stream that ends without `end` leaves the command's outcome unknown: retry it with the same request id. Wow's clients read the results until `end`, and fail such a stream as `wow.command.unknown`. The last result of a retry's stream is an answer to a retry too, judged by the rule above: rejected at `accepted`, or failed with a code to be sent again as the same request, it leaves an attempt before it unknown. Where the attempt before was the Kotlin client's own, sent before the stream began, its `stream` fails with the earlier attempt's problem in place of that result, unless the result leaves this attempt open too (`wow.wait.timeout`, `wow.command.unknown`), which it emits; of a request id your own code sent before, it cannot know. `Accept` is weighed by its quality values: the stream is answered when `text/event-stream` is named with a quality above zero and no lower than `application/json`'s, a wildcard alone answers JSON, `q=0` refuses a type, and an `Accept` that refuses every type the route answers in is answered 406.

A snapshot `list` streams its rows the same way, resumable with `Last-Event-ID` ([Query Snapshots](./queries#over-http)).

## Read an error

Every error is an RFC 9457 problem, `application/problem+json`: its `type` is `urn:wow:error:<code>`, `code` and `status` repeat it, `violations` list what a request broke field by field, and a command's problem carries its whole result under `result`. A client branches on `code`. The status of a domain code is its `@ErrorCode(status)` ([Rejections and Error Codes](./rejections)); [Error Codes](../reference/error-codes) lists the framework's. On the application's own routes, a request that cannot be read is `wow.request.malformed`, its violation naming the parameter, the body's Jackson member path (e.g. `orderItems[0].deliveryTime.deliveryCycle.end`, with `{key}` for map entries), or `body` when no usable member path is available (such as broken JSON syntax), one that fails its `@Valid` or method constraints is `wow.request.invalid`, its violations in a command's shape, and a missing route or a method or media type not served is the problem of its status alone ([HTTP API](../reference/http#application-routes)). A failure of the application's own, such as a failed call to another system, is answered with the application's code when one of its problem mappers knows it ([HTTP API](../reference/http#mapped-failures)), else as a 500 that says nothing of its cause.

## Generated clients

Clients rarely write these requests by hand: the TypeScript client is generated from the Manifest, and Kotlin services call each other through the typed command client ([Call Other Services](./calling-services)).
