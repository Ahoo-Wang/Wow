# Reads, routes and the contract

The job: serve and read the read side of a V10 service, and keep its contract (the Manifest) honest. The snapshot is the default read model: every aggregate's state, queryable without writing a projection. Verify every member and route below against the target's version.

## Which read

| Need | Use |
| --- | --- |
| One aggregate's state, now, at a version or a time | The state read (`GET …/{id}/state`, `QueryApi` `state(id)`) |
| Read your own write right after a command | `state(id, minVersion = <the command result's version>)`, or `?minVersion=` over HTTP; 409 `wow.query.min-version-not-reached` (with the current version) when it does not commit within `wow.query.state.min-version-wait` |
| Many aggregates by their state: filter, sort, page, count, aggregate | Snapshot queries |
| An aggregate's history | The `events` model (one record per commit) |
| Across aggregates or contexts, analytics | A dataset (a wide table the service, or an analytics catalog, publishes) |
| A shape the snapshot cannot serve (a denormalized view, a search engine) | A projection writing its own read model (`processes.md`) |

## Reading in Kotlin: `QueryApi`

`NodeQueryApi` (`me.ahoo.wow.api.read`, a bean of the host; its `QueryApi` part is what a client has) runs the same admission, visibility, bulkhead and budget as the public port:

- `queries.of(caller)` reads within that caller's scope; `queries.trusted()`, on `NodeQueryApi` alone, reads every tenant (trusted code only); `trusted().unbounded()` drops the budget, under `wow.query.unbounded-timeout`.
- From a command function: a `QueryApi` or `NodeQueryApi` service of the model, read as the command's recorded caller (`scope.command.recordedCaller`), or `trusted()` filtered by the command's tenant ([model.md](model.md), "A decide function that queries").
- A subscription handler reads through its context's `queries`: the whole tenant of the commit it handles, as trusted code pinned to that tenant.
- `snapshots<S>()` (or `snapshots(type)`), `events(type)`, `datasets<R>(name)`; each has `single`, `list` (a `Flow`), `stream`, `paged`, `cursor`, `count`, `aggregate`. A typed snapshot row reads the whole record; a query with a projection goes through `dynamic<T>()`.
- A dataset another service hosts (the analytics catalog, say): list it under that peer's `wow.peers.<context>.datasets` (`*`, `<context>.*` or `<context>.<dataset>`); `of(caller)` and a handler's `queries` then read it there, `trusted()` does not. A node without a dataset backend reads so: with the catalog subscription on, it refuses to start.
- A `list` that names no `limit` reads the default list size (100) and fails as `wow.query.invalid` (`size-out-of-range`) before its first row when it matches more: name a `limit` for a part, `stream` for every match. A handler that must reach every match (a saga releasing what an order reserved) streams.
- An `aggregate` that names a `sort` and a `limit` answers the first groups in that order; any other with more groups than its limit, 100 when it names none, fails as `wow.query.too-many-groups` before its first one.
- Failures: `wow.query.invalid` (refused), `wow.query.timeout`, `wow.query.busy` (back off), `MinVersionNotReachedException`.

Queries are built with the DSL of `wow-query-api` (`me.ahoo.wow.api.query.dsl`: `singleQuery`, `listQuery`, `pagedQuery`, `cursorQuery`, `countQuery`, `aggregationQuery`, `filter`), which builds the same objects the JSON reads as. With `wow-query-api` on the domain's compile class path (`wow-api` brings it), the compiler writes `<State>Properties` (`QueryField` constants of every queryable path) beside each state: use them instead of string paths, so a renamed field is a compile error.

## Declaring the read side on the state

Annotations of `wow-query-api` (`me.ahoo.wow.api.query.annotation`) on state fields, written into the Manifest:

- `@QueryIndex`: an index for filters and sorts that must stay index scans; the `ddl` of their store (`wow.ddl` by default) manages them at startup.
- `@Sensitive`: masked in every result; its level decides whether a query may still compare the raw value.
- `@QueryDecimal(scale)`, `@QueryDuration(unit)`, `@QueryTemporal`, `@QueryReference(aggregate, context)`, `@QueryMoney(currency | currencyField, scale)`: how consumers format, total and link a field; never inferred.
- `@QueryAlias`: the field's earlier paths, so saved queries keep working after a rename once snapshots are rewritten (raise `@AggregateRoot(stateRevision)` for renames, types narrowed from `null`, and new non-null/computed fields, or stored snapshots keep the old shape, queries miss them, and `Wow-Freshness` reports `behind`). The rename still breaks whoever reads the state's JSON (snapshot query answers, the published stream), and `checkWowManifest` reports it as breaking, naming the `stateRevision` to bump; whenever any other state change moves `state.fingerprint` at an unchanged `stateRevision`, `checkWowManifest` and `updateWowManifestBaseline` also warn and name the next `stateRevision` without refusing the baseline update.
- `@Access` on the state (`model.md`): an access attribute, which the aggregate's access policy compares with the caller's claims (below); every record carries it as `access.<name>` (`SnapshotProperties.access(name)`).

## Who reads and changes which aggregates

Three layers, each with one job: a `ReadAuthorizer` bean decides whether a caller may read a model at all (a role, an application: 403 `wow.auth.forbidden`, before anything is read); the aggregate's access policy decides which aggregates it reads and changes; the masks (`@Sensitive`) which fields it sees. Guide: https://wow.ahoo.me/guide/ownership.

- **The default rule**, without a policy: the caller's owner and space (the owner only on an `Ownership.OWNER` aggregate; no space is not compared). A caller with no owner reads its whole tenant only when its resolver states it (`Caller.of(..., tenantLevel = true)`), or as a service acting as itself or a cross-scope caller; otherwise it reads only what records no owner. An aggregate of its tenant is read by every caller of the tenant: keep it to some roles with a `ReadAuthorizer`, not a policy.
- **An access policy** is a bean `AccessPolicy<S>` of the aggregate's state, built by `accessPolicy { … }` (`me.ahoo.wow.api.access`), and replaces the default rule for that aggregate, reads and commands alike:

<!-- sample: platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/ViewStoreConfiguration.kt#access -->

```kotlin
@Bean
fun viewAccess(): AccessPolicy<ViewState> = accessPolicy {
    read { caller -> allOf(ViewStateAccess.APP_ID eq caller.app, ownerAndSpace(caller)) }
    write { caller -> ownerAndSpace(caller) }
}

/** Preferences are one per space: a caller sees one stream of a definition, the one whose id it derives. */
@Bean
fun preferencesAccess(): AccessPolicy<ViewPreferencesState> = accessPolicy {
    read { caller ->
        allOf(
            ViewPreferencesStateAccess.APP_ID eq caller.app,
            ownerAndSpace(caller),
            exactSpace(ViewPreferencesStateAccess.SPACE, caller),
        )
    }
    write { caller -> allOf(ownerAndSpace(caller), exactSpace(ViewPreferencesStateAccess.SPACE, caller)) }
}

/** A wording is one per space, as preferences are: a caller sees one stream of a dataset. */
@Bean
fun wordingAccess(): AccessPolicy<DatasetWordingState> = accessPolicy {
    read { caller ->
        allOf(
            DatasetWordingStateAccess.APP_ID eq caller.app,
            ownerAndSpace(caller),
            exactSpace(DatasetWordingStateAccess.SPACE, caller),
        )
    }
    write { caller -> allOf(ownerAndSpace(caller), exactSpace(DatasetWordingStateAccess.SPACE, caller)) }
}

/** The aggregates of [caller]'s exact space, or of none when it names none (the default rule then compares none). */
private fun <S : Any> AccessScope<S>.exactSpace(space: AccessAttribute.Single<S, String>, caller: Caller) =
    caller.scope.spaceId?.let { space eq it } ?: space.isNull()
```

- `read { }` and `write { }`, or `readWrite { }` for one predicate of both (code form); or the declarative **rule form** `read(rule)`, `write(rule)`, `readWrite(rule)` using `AccessPolicyBuilder`'s caller values (`callerClaim(name)`, `callerClaims(name)`, `callerHasRole(role)`, `callerSubject()`, `callerOwner()`, `callerSpace()`, `callerApp()`, `callerTenant()`, `ownerAndSpace()`). Prefer `read(rule)` whenever the policy compares only attributes and caller claims/roles: a declarative `read(rule)` travels in `wow_catalog` so analytics-catalog and subscribed nodes evaluate it locally without calling the owning service (only `read` counts for datasets, so `read(rule)` with a `write { }` closure still travels); a `read { }` closure requires calling the owning service at query time and fails closed if unreachable. A policy without `write` is refused (`write { denyAll() }` or `write(denyAll())` for a read-only aggregate). `ownerAndSpace(caller)` (or `ownerAndSpace()` in rule form) is the default rule, to restate inside a policy where it still holds; it compares as the aggregate's ownership keeps the scope, the space alone for an aggregate of its tenant. Several aggregates of one state: `accessPolicy(aggregate = …)`.
- Predicates over `<State>Access` references: a single attribute `eq`, `isIn`, `startsWith` (a string; text is compared, so end a path and its claim with the separator, `/acme/sales/`), `isNull()`; a multiple one `contains`, `containsAny`, `isEmpty()`; `allOf`, `anyOf`, `not`; `allowIf(condition on the caller)`, `allowAll()`, `denyAll()`. The caller: `caller.subject`, `caller.app`, `caller.scope`, `caller.claim(name)` (first non-blank value or null), `caller.claims(name)` (non-blank values or none), `caller.hasRole(role)` (its `roles` claim). Claims are the principal's attributes as the `CallerResolver` resolved them (`hosting.md`).
- **What is missing denies**: a comparison with a claim the caller lacks, or of a value the aggregate lacks, holds neither way, `not` included. Public data is said explicitly (`allowAll()`, or `A.isNull()` in an `anyOf`); an `isNull` branch reads by no index on PostgreSQL or MongoDB, so much public data gets a value of its own (`visibility = public`) that `eq` reads by index.
- **Startup**: a node with an aggregate that declares access attributes and has no policy refuses to start, and so does one with a policy of no aggregate's state, of a state several aggregates share without naming one, or two policies of one aggregate. References are typed by the state; one the aggregate does not declare matches nothing (logged).
- **Where it applies**: snapshot queries (a filter pushed down to the store), state reads at a version, a time and trace (decided on the latest state: 404 `wow.aggregate.not-found` when hidden), event queries (on each stream's `access`, which the built-in `wow.access` subscription restamps over the aggregate's history when its attributes change; an unstamped stream shows to no caller under a policy), datasets bound to the aggregate (each row by the aggregate's current attributes), and commands (`model.md`).
- **Trusted**: commands a saga, timer, compensation or call derives (they carry a causation); a service acting as itself (`Caller.ofService(...)`), bounded on the internal port by `wow.callers.<service>`; trusted code reading with no caller (`trusted()`, subscription handlers). The in-process `CommandClient`'s default caller is anonymous and a policy refuses it: send as the service with `commandClient.of(Caller.ofService("<wow.service>"))`. `Wow-Scope` (cross scope) changes where a caller acts, never what a policy grants.
- **Test** with `accessPolicySpec(model, policy) { given(events…) or givenState(state, scope); whenCaller(subject, claims, roles) { expectRead(); expectNoWrite() } }`, and `expectAccess(mapOf(...))` in an aggregate spec (`testing.md`).

## The routes

- Routes, all from the Manifest:
  - commands: `POST /<ctx>/<agg>/{id}/<kebab-command>`, plus `POST /<ctx>/<agg>/<kebab-command>` for creating commands;
  - lifecycle: `DeleteAggregate` at the `DELETE` of `/<ctx>/<agg>/{id}`, the others at `POST /<ctx>/<agg>/{id}/wow.lifecycle.<kebab>`;
  - state: `GET /<ctx>/<agg>/{id}/state`;
  - state history: `GET /<ctx>/<agg>/{id}/state?version=` or `?at=`, and `GET …/{id}/state/trace`;
  - read your writes: `GET /<ctx>/<agg>/{id}/state?minVersion=<the command result's version>` (or `QueryApi` `state(id, minVersion)`): 409 `wow.query.min-version-not-reached` with the current `version` when it is not committed within the wait; paged totals are counted with their page (`wow.query.count-cache.paged-totals=false`), so they agree with the rows;
  - queries: `POST` and `GET` (the descriptor) of `/<ctx>/<agg>/{model}/query`, the model `snapshot` or `events` (one record per committed event stream); the body's `kind` is `single`, `list`, `paged`, `cursor`, `count` or `aggregate`;
  - snapshot rebuild: `POST /<ctx>/<agg>/wow.snapshot.rebuild-snapshot` with `{"ids": [...]}`, refused on the public port unless a command authorizer allows it;
  - datasets under `/wow/dataset`, the parked entries under `/wow/ops/parked` (`wow.http.ops.enabled`), the Manifest at `GET /wow/manifest` (only with `wow.http.manifest.enabled: true`; always on the internal port), the OpenAPI document at `GET /wow/openapi`.

The body of a query names its operation in `kind`; relative-time operators without `timeZone` read days in UTC, never the server's zone. Capabilities are not in the Manifest: they depend on the backend, so the `GET` descriptor (`QueryModelDescriptor`) is their authority, and the same query can be admitted on MongoDB and refused on PostgreSQL:

- **`analysis.rounding`**: lists aggregations computed in finite precision (`double` or `decimal128`) whose result and `having` comparisons can differ from exact arithmetic — backend-specific plain-field entries (`sum`, `avg`, `min`, `max`), plus `double` on every backend for offered `stddev`, `variance`, and `percentile` (per field or dynamic pattern) and model-level `expression` / `derived` (`fields: []`) when offered.
- **Upgraded event bodies (`@Revision > 1`)**: on the `events` query model, a body path declared by an event past revision 1 (or an undescribed body) has filter (including presence), sort, and aggregation capabilities stripped, because queries evaluate stored bodies while records return upgraded bodies; only the `body` object itself retains presence.

Over HTTP: lists and pages are bounded (`wow.query.budgets.http.*`), totals are `BOUNDED` (an exact total is refused unless `allow-exact-count`), and a store's query bulkhead answers 429 `wow.query.busy` with `Retry-After`. Cross-tenant queries are off unless `wow.query.allow-cross-tenant`, for a `crossScope` caller only, and audited.

## HTTP headers and problems

- Headers: `Wow-Wait` (`accepted`, `committed`, `snapshot`, `queryable` (the store the snapshot queries read holds the commit), `handled([ctx/]sub)`, chained with `>`; default `snapshot`), `Wow-Wait-Timeout`, `Wow-Request-Id`, `If-Match`, `Accept: text/event-stream`, `Wow-Scope`, `Wow-Space`.
- Response header `Wow-Freshness` (on snapshot, events, and dataset queries, descriptors, their `304`s, SSE streams, and `single` `404`): `current` (caught up within the lag window, no parked entries or older-shape snapshots), `rebuilding` (rebuilding, backfilling, cold-starting, or rewriting an Elasticsearch mapping), `behind` (lagging past the lag window, holding a parked entry in a feeding subscription/backfill/rewrite ledger, holding an Elasticsearch mapping rewrite that skipped refused documents, or holding snapshots in an older state shape checked at startup and hourly — including on Elasticsearch after a clean `_update_by_query` rewrite, see `model.md`), or `unknown` (reading from a replica, an outside table, a sink this node does not run, or before the first sample or `SnapshotAudit` completes). For browser cross-origin callers, expose `Wow-Freshness` via `Access-Control-Expose-Headers`.
- Errors are RFC 9457 problems (`application/problem+json`, `type` `urn:wow:error:<code>`), with `code`, `status`, `detail`, and `violations` for a refused query or command body. A domain rejection's status is the `@ErrorCode`'s, overridable per code with `wow.http.errors.[<code>].status`. The application's own routes answer problems too (`wow.http.global-errors.enabled`).

## The Manifest is the contract

- Each domain module writes `META-INF/wow/manifest/<context>/<module>.json`; the plugin completes its schemas (`$defs`, from Jackson's real output) and merges the service's Manifest (`build/wow/manifest.json`), served at `GET /wow/manifest`. Without completion, snapshot queries cannot filter `state.*`.
- Number fidelity: a Kotlin `Long`, `BigInteger` or `BigDecimal` is written with the schema `format` `int64`, `bigint` or `decimal`, so generated TypeScript clients keep it exact as a string; a custom serializer that writes such a value differently needs `schemaOverrides`.
- `checkWowManifest` (part of `check`) compares the Manifest with `manifest/baseline.json` (which records the compatibility line, the service's major, not its version) and fails on a break within the line (a removed command, a new required field), on a change that leaves the service's own stored history unreadable on every line and version (an event removed without being retired, an alias removed, a revision lowered, an event field retyped, made required or no longer read without a new revision, an aggregate or context renamed), on a missing baseline (without `CI` set and unless `wow { autoInitializeBaseline = false }`, `checkWowManifest` writes the missing file first and still fails, naming its full path, so it is reviewed and committed before a build passes; with `CI` set it fails without writing), and on a change the baseline does not record yet, additive ones included. Update the baseline (`updateWowManifestBaseline`) only for a reviewed change, and in the same pull request; it refuses a break unless the version's major is greater than the line, or the version is a pre-release of a major's first version (`x.0.0-…`), or `-Pwow.manifest.allowBreaking` is set; it refuses an unreadable change on any version unless `-Pwow.manifest.discardHistory` is set, which says that history is given up (neither flag stands for the other, and neither records a change to what a stored event reads: [model.md](model.md), "Changing events after release").
- OpenAPI: `GET /wow/openapi` (`wow.http.openapi.enabled`) is derived from the Manifest; `wow.http.openapi.springdoc.*` bridges it into springdoc. TypeScript clients are generated from the Manifest, not from OpenAPI (`$wow-client`).
- The peer contract: the api jar of a context carries `META-INF/wow/contract.json`, which other contexts' builds read (`cross-context.md`).

## Clients

- Over HTTP: the `QueryApi` bean reads every peer whose api jar is on the class path, with no `wow.peers` entry (in `wow.peer.mode`, `service` by default; its nodes found by `wow.peer.discovery`). The `CommandClient` bean sends a peer's commands to its Kafka command topic unless `wow.peers.<context>` lists the peer. An entry sets `url` (the internal port), `public-url` (the public routes, which `user` mode needs), `mode: service|user` and `timeout` for the reads and moves the commands to HTTP; the api jar must be on the class path. A console, gateway or tool that calls a peer without its jar says `contract: manifest` there and sends `NamedCommand("ctx.agg.Command", body)` (`me.ahoo.wow.client`, a `JsonNode` body): the peer's `GET /wow/manifest` must declare it, or the send fails before any request; a command object to such a peer is a configuration error. `WowClient.manifestOf(context, caller)` reads that Manifest (kept a minute), what the caller may be offered.
