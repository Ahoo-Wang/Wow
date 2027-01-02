---
title: HTTP and TypeScript Clients
description: Every breaking change across HTTP routes, headers, RFC 9457 error bodies, and TypeScript packages—plus the exact steps to migrate front ends alongside their services.
---

# HTTP and TypeScript Clients

V10 replaces 9.x's routes, headers, error bodies, and client packages with a single Manifest-driven HTTP contract and zero runtime compatibility shim—so every caller moves with its service in the same cut-over window. Follow a fixed order: stabilize the service's V10 Manifest first, regenerate the TypeScript clients from that Manifest, then fix every compiler and behavioral change below. The `wow-migrate` Skill automates this workflow from its `http-and-clients.md` reference.

## Routes

| 9.x | V10 |
| --- | --- |
| `POST /<context>/[tenant/{tenantId}/][owner/{ownerId}/]<aggregate>/{id}/<action>` (plus `PUT`, `PATCH`, and custom actions) | `POST /<context>/<aggregate>/{id}/<command>` (kebab-case). Creation commands and owner-addressed aggregates (9.x `OwnerPolicy.AGGREGATE_ID`) also accept routes without `{id}`; commands whose body names the aggregate (`@AggregateId`) exist **only** without `{id}`. Tenant and owner come exclusively from the caller. |
| `DELETE …/{id}`, `PUT …/{id}/recover` | `DELETE /<context>/<aggregate>/{id}`, `POST …/{id}/wow.lifecycle.restore-aggregate` |
| `PUT …/{id}/tags` | The route of the aggregate's own domain command that sets its `@Access` attributes ([Tags and attribute-based access](./source#tags-and-attribute-based-access)) |
| `…/snapshot/{single,list,paged,cursor,count,aggregation}`, `/state` variants, `…/event/…` | `POST /<context>/<aggregate>/snapshot/query` and `…/events/query`, with the query operation in the body's `kind` |
| `GET …/snapshot/schema` | `GET` on the same query route: returns the capability descriptor with `ETag` |
| `GET …/{id}/state/{version}`, `…/state/tracing` | `GET /<context>/<aggregate>/{id}/state` with `?version=`, `?at=`, or `?minVersion=`, and `…/state/trace` |
| `PUT …/{id}/snapshot` (regenerate) | `POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot` with `{"ids": [...]}` |
| State-event resend, per-version re-dispatch | Not in 10.0 (planned for 10.x); retry failed versions as parked entries under `/wow/ops/parked` |
| `/wow/command/send`, `/wow/command/wait` | Per-command routes |
| `/dataset/…` | `GET /wow/dataset`, `POST /wow/dataset/<context>/<dataset>/query` |

Audit existing 9.x paths from your service's generated 9.x OpenAPI rather than reading annotations alone. Update every API gateway route, CoSec policy, and external API doc that references a 9.x path. See [HTTP API](../reference/http) for the complete V10 route reference.

## Headers

| 9.x | V10 |
| --- | --- |
| `Command-Wait-Stage`, `-Context`, `-Processor`, `-Function`, `Command-Wait-Tail-*` | `Wow-Wait`: hop plan of `accepted`, `committed`, `snapshot`, `handled([context/]Processor.function)` joined with `>` (`snapshot` by default) |
| `Command-Wait-Timeout` | `Wow-Wait-Timeout`: `500ms`, `10s`, or ISO-8601 duration |
| `Command-Request-Id` | `Wow-Request-Id` |
| `Command-Aggregate-Version` | `If-Match: "<version>"`; reads return `ETag` |
| `Command-Tenant-Id`, `Command-Owner-Id`, `Command-Aggregate-Id` | Resolved from caller and route; callers permitted to act across scopes send `Wow-Scope`. Space selection uses `Wow-Space` (or `CoSec-Space-Id` on a CoSec host, which lists `CoSec-Space-Id` in OpenAPI and refuses `Wow-Space`) |
| `Command-Local-First`, `Command-Type`, `Command-Header-*` | Removed; headers retained as request facts are allow-listed in `wow.http.request-facts` |
| `CoSec-Request-Id`, `CoSec-Space-Id` read as aliases | Active only on a CoSec host: `CoSec-Request-Id` acts as fallback when `Wow-Request-Id` is absent, and `CoSec-Space-Id` replaces `Wow-Space` (`Wow-Space` returns 400 on CoSec hosts). Without CoSec, use `Wow-Request-Id` and `Wow-Space` |

Wait-stage mapping by meaning: `SENT` → `accepted`, `PROCESSED` → `committed`, `SNAPSHOT` → `snapshot`, and `PROJECTED` / `EVENT_HANDLED` / `SAGA_HANDLED` → a `handled(...)` hop naming the target subscription.

## Errors

V10 replaces 9.x's `ErrorInfo` (`errorCode`, `errorMsg`, `bindingErrors`) with RFC 9457 problem responses (`application/problem+json`):

- **Payload shape:** `type` (`urn:wow:error:<code>`), `title`, `status`, `detail`, `code`, `violations`, plus the full command `result` once the command reached its aggregate.
- **Renamed codes:** Framework errors use `wow.*` (`wow.aggregate.not-found`, `wow.aggregate.version-mismatch`, `wow.command.busy`). Domain rejections use `<context>.<aggregate>.<code>` and return HTTP 422 unless the service declares another status.
- **Duplicate creation:** Custom messages rewritten by a 9.x `@OnError` handler over framework errors are gone; creating an aggregate that already exists answers `wow.aggregate.exists` (409) before decide runs.

Search every client codebase for hardcoded 9.x error codes and map each using [Error Codes](../reference/error-codes).

## TypeScript packages

| 9.x | V10 |
| --- | --- |
| `@ahoo-wang/fetcher-wow`, or 9.x `@ahoo-wang/wow-client` | V10 `@ahoo-wang/wow-client`, with peer dependencies `@ahoo-wang/fetcher` and `@ahoo-wang/fetcher-eventstream` |
| `@ahoo-wang/fetcher-generator`, or 9.x `wow-generator` reading `/v3/api-docs` | V10 `@ahoo-wang/wow-generator`, reading `GET /wow/manifest` or a committed `manifest/baseline.json`. OpenAPI-to-Wow generation, the `fetcher-generator` CLI, and `fetcher-generator.config.json` are removed |
| `@ahoo-wang/fetcher-react` Wow hooks, or 9.x `wow-react` | V10 `@ahoo-wang/wow-react` |
| `@ahoo-wang/fetcher-viewer` (frozen at 5.x) and `fetcher-react` data monitor | `@ahoo-wang/wow-view-engine`, rebuilt around a declarative view definition and host |
| 9.x view store routes | `@ahoo-wang/wow-view-store`'s `WowViewStore` against the V10 view store service |

Keep all `@ahoo-wang/wow-*` packages aligned on the same V10 minor ([Compatibility and Versions](../typescript/compatibility)). The former fetcher Skills (`fetcher-wow-cqrs`, `fetcher-openapi-generator`) are consolidated into Wow's `wow-client` Skill. Core `@ahoo-wang/fetcher` packages remain in their own repository as peer dependencies and never depend on Wow packages.

## Client code

| 9.x | V10 |
| --- | --- |
| `CommandClient.send(…)` with `commandHeaders` and `waitStrategy({ stage: CommandStage.SNAPSHOT })` | Generated `<Aggregate>CommandClient.<command>(id, body, { wait: WaitPlan.SNAPSHOT })`, or `<command>(body, { id, wait })` for creation commands |
| `sendAndWaitStream` | Generated `…Stream` methods |
| `QueryClientFactory`, `<aggregate>QueryClientFactory` | Generated `<Aggregate>SnapshotQueryClient`, `<Aggregate>EventQueryClient`, and `<Aggregate>StateClient` |
| `pagedState`, `listState`, `singleState` | `paged`, `list`, `single` returning full records: read `record.state`, or project with a literal `include` |
| `getStateById(id)` | `<Aggregate>StateClient.get(id)` (pass `minVersion` for read-your-writes after a command) |
| `EventStreamQueryClient` (`body[]` with `bodyType`) | `EventQueryClient`: commits with `events[]` of `{ name, revision, body }`, where `name` is `<context>.<aggregate>.<Event>` |
| `@ahoo-wang/wow-client/legacy` (`Condition`) | Removed: use `filter.*` from `@ahoo-wang/wow-client/dsl` |
| `urlParams.path.{ tenantId, ownerId }`, `contextAlias` | Removed (identity comes from the caller); use `basePath` for gateway prefixes |
| `toWowError`, `ErrorCodes`, `errorCode`, `bindingErrors` | `error instanceof WowProblemError` (`code`, `status`, `violations`, `retry`); `FrameworkErrorCodes` and generated `<Context>Contract.<Aggregate>.Errors` |
| Failed command resolving with an error code | Every non-succeeding command rejects: aggregate rejections throw `CommandRejectedError` (`code`, `error`, `violations`, `result`); all other failures throw `WowProblemError` |

See [TypeScript](../typescript/) for full client documentation.

## What changes without a type error

Audit these seven behavioral shifts manually—TypeScript compilation will not catch them:

- **Error codes.** String comparisons against 9.x codes still compile; grep every hardcoded code across UI and gateway logic.
- **Exact numbers as strings.** `Long`, `UInt`, `BigInteger`, `ULong`, `BigDecimal`, and `Number` fields serialize as `string` in V10 to preserve precision. Arithmetic like `a + b` will silently concatenate strings unless converted explicitly.
- **Relative-time filters.** The 12 fixed calendar wire operators (`today`, `yesterday`, `tomorrow`, `this-week`, `last-week`, `next-week`, `this-month`, `last-month`, `next-month`, `this-year`, `last-year`, `next-year`) collapse into `{ "op": "period", "field": ..., "unit": "day"|"week"|"month"|"year", "offset": -1000..1000, "timeZone"?: ... }` (Kotlin and TypeScript DSL helpers such as `today()` and `thisWeek()` stay and emit `period`). Relative-time filters also rename `zoneId` to `timeZone` (`zoneId` is rejected as an unknown property), and omitted `timeZone` evaluates in UTC rather than the server's local zone—pass `timeZone` explicitly whenever local dates are intended.
- **Commands whose body names the aggregate.** These commands have no `/{id}/` route; any manual `fetch` sending to a path with `{id}` now receives 404.
- **Event names.** 9.x `bodyType` class names become `<context>.<aggregate>.<Event>` `name` values—update saved filters and event-timeline screens keyed on them.
- **Another caller's aggregate.** Acting on another owner's or space's aggregate now returns `404 wow.aggregate.not-found` (matching reads and missing aggregates) rather than leaking existence via 403. Only a creation command targeting another caller's aggregate returns `403 wow.aggregate.forbidden` ([What the kernel checks](../guide/ownership#what-the-kernel-checks)).
- **Snapshot metadata fields.** 9.x `eventId` and `snapshotTime` are removed; `firstEventTime`, `lastEventTime`, `operator`, and `firstOperator` remain, and `tags` becomes `access` (access attributes).

## Steps

1. **Wait for stable service contracts.** Develop front-end changes against the V10 Manifests and release them inside the estate cut-over window, after services pass verification and before traffic opens ([Front ends](./cutover#front-ends)).
2. **Verify the V10 Manifest** exists and passes its compatibility baseline check.
3. **Swap packages and regenerate clients** into the same output directory, commit `.wow-generator.json`, and remove 9.x generator configs and scripts ([Generate a Client](../typescript/generate)).
4. **Fix every `tsc` error** using the tables above without casts or `any`, then run lint and application tests.
5. **Audit silent changes:** grep for 9.x error codes, `bodyType`, raw 9.x paths in `fetch` calls, gateway rules, CoSec policies, `zoneId` / missing `timeZone`, and arithmetic on exact-number strings.
6. **Smoke-test against the V10 service** in dev or staging: send a command with wait, read state, run a query, and verify user-facing rejection rendering.

**JVM callers:** Kotlin callers using `wow-apiclient` or `CommandGateway` move to V10's `CommandClient` and `QueryApi` ([Calling Other Services](../guide/calling-services)). Java callers should be rewritten in Kotlin on top of those clients.
