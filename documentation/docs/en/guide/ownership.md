---
title: Ownership and Access
description: Choose aggregate ownership, create one aggregate per owner, declare @Access attributes, write and test AccessPolicy rules enforced uniformly across writes, queries, datasets, and AI tools.
outline: deep
---

# Ownership and Access

::: tip Declare access once — enforced everywhere, default deny
In traditional systems, row-level authorization gets re-implemented (and accidentally missed) across controllers, JPA queries, search endpoints, BI views, and AI integrations. In Wow, **you declare ownership, `@Access` attributes, and one `AccessPolicy` bean** — and the platform enforces them uniformly on every command, state read, snapshot query, event query, ClickHouse dataset, and AI tool (**Isolation** & **Use**). Missing a policy for an aggregate with `@Access` attributes refuses to start the node.
:::

Every aggregate belongs to a **tenant**, and by default to an **owner** and a **space** (its two built-in access attributes). This page chooses ownership, creates one-per-owner aggregates, transfers scopes, declares `@Access` attributes, writes and tests an `AccessPolicy`, and explains fixed tenants and cross-scope actions. [Identity, Tenancy and Access](../concepts/identity) explains the underlying model.

## Choose who an aggregate belongs to

Declare ownership with `@AggregateRoot(ownership = ...)`:

| `Ownership` | Belongs to | Examples |
| --- | --- | --- |
| `OWNER` *(default)* | Tenant + creator's owner and space | Orders, baskets, saved views |
| `TENANT` | Tenant + optional space (no owner recorded) | Catalog products, brands, shared inventory |

A catalog product is readable by every shopper in the tenant and mutated by staff, so it belongs to its tenant:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Product.kt#root -->

```kotlin
/**
 * A product of the catalog: a draft until it is published on the storefront, which takes a brand and a category; it
 * can be delisted and published again. Its name, description, brand, category and price change at any time.
 *
 * Every shopper of the tenant reads the products, and an employee changes them: a product belongs to its tenant
 * (`Ownership.TENANT`), so neither its reads nor its writes are restricted by an owner. The catalog
 * server's action-level authorization lets only an employee send its commands.
 */
@AggregateRoot(ownership = Ownership.TENANT)
@Description("A product of the catalog")
class Product(private val state: ProductState) {
```

Ownership is part of the Manifest (`"ownership": "tenant"`; `OWNER` is omitted as default). Changing it later is a breaking change in `checkWowManifest`.

## What the kernel checks

Without an `AccessPolicy`, the kernel applies the **default rule** (owner + space):

- **Owner-level callers** (carrying an `ownerId`) reach only their own `OWNER` aggregates. Commands to another owner's aggregate answer `404 wow.aggregate.not-found` (disclosing nothing about existence, deletion, or version; creating commands answer `403 wow.aggregate.forbidden`).
- **A caller with no `ownerId`** reaches only the aggregates that record no owner, unless its resolver states that it is tenant-level.
- **Tenant-level callers** (no `ownerId`, and `tenantLevel = true` from their resolver, e.g. staff) reach every aggregate of their tenant within their space. A service acting as itself, and a cross-scope caller acting with no owner, count as stated; action-level authorization (`CommandAuthorizer` / CoSec) decides what they may run ([Authorize commands](../operate/security#authorize-commands)).
- **`TENANT` aggregates** record no owner (only space is checked); action-level authorization decides who may modify them.

Note on `Wow-Request-Id` within a tenant: duplicate replies are returned only to callers who could reach the aggregate before that commit, and only for that aggregate (`409 wow.command.request-id-reused` on another, unless a `CommandTransformer` chose the aggregate for the same request and the authorizer allows the caller that committed command on that aggregate; [Reject in a transformer](./rejections#reject-in-a-transformer)); another owner reusing the ID gets `404`. If even request-ID existence must not be inferable within a tenant, generate IDs from `SecureRandom` ([Retry and Idempotency](../reference/retry-and-idempotency#wow-request-id-deduplication-and-idempotency)).

## Who reads it

Reads follow the same default rule across snapshot queries, event queries, state reads, and traces:

- `OWNER` aggregates are filtered by caller tenant, owner, and space (owner-level callers see their own; tenant-level callers see the whole tenant; any other caller with no owner sees those that record no owner).
- `TENANT` aggregates are filtered by caller tenant and space (every caller in the tenant reads them).

To restrict reads of a `TENANT` aggregate by role (such as operator consoles), register a `ReadAuthorizer` bean ([Authorize reads](../operate/security#authorize-reads)). To restrict which specific aggregates a caller sees, write an `AccessPolicy` ([Write an access policy](#write-an-access-policy)).

## One aggregate per owner

For singleton-per-user aggregates (a shopping basket, user preferences), set `@AggregateRoot(idSource = AggregateIdSource.OWNER)` so the aggregate's ID is always its owner's ID:

<!-- sample: fragment -->

```kotlin
@AggregateRoot(idSource = AggregateIdSource.OWNER)
class Basket(private val state: BasketState) {
    fun onCommand(command: AddBasketItem): BasketItemAdded =
        BasketItemAdded(command.productId, command.unitPrice, command.quantity)
}
```

Requires `ownership = Ownership.OWNER` (default) and never allows `TransferOwner`.

### Its routes

| Route | Targets |
| --- | --- |
| `POST /<context>/<aggregate>/<command>` | Caller's own aggregate (`POST /eshop-basket/basket/add-basket-item`) |
| `POST /<context>/<aggregate>/wow.lifecycle.<command>`, `DELETE /<context>/<aggregate>` | Caller's own aggregate's lifecycle commands |
| `GET /<context>/<aggregate>/state`, `…/state/trace` | Caller's own aggregate's state and trace |
| `…/{id}/<command>`, `GET …/{id}/state` | Explicit aggregate ID (for callers without an owner) |

No route generates a random ID: creating commands create the owner's aggregate directly.

### Who names the id

- **Owner-level caller:** always targets its own owner ID (or its `Wow-Scope` owner); naming another owner's ID answers `403` on creation and `404` otherwise.
- **Caller with no owner** (staff, service, saga without an owner): must use the `/{id}/…` routes; calling ID-less routes answers `400 wow.command.malformed` / `400 wow.query.malformed` (unauthenticated callers get `401`).
- **Sagas & schedules:** inherit the owner of the commit's scope; if missing, rejected with `wow.command.malformed`. Cross-service calls validate the same rules on the sender side using the peer's contract.
- Owner IDs used as aggregate IDs must obey the [aggregate ID rule](../reference/http#aggregate-ids).

## Check the caller in a command

When scope and access policies are not enough, take `Command<X>` in `onCommand` and inspect `command.scope` ([Read the admitted command](./aggregates#read-the-admitted-command)).

## Commands a saga sends

Derived commands, compensations, and scheduled commands inherit the scope and operator of their source commit, so an order created by a checkout saga automatically belongs to the basket's buyer. Sagas are trusted internal processes and bypass `AccessPolicy` ([What is trusted](#what-is-trusted)).

## Transfer an owner or a space

By default every aggregate handles two scope-transfer lifecycle commands (unless narrowed via `@AggregateRoot(lifecycle = [...])`):

| Command | Route | Body |
| --- | --- | --- |
| `TransferOwner` | `POST /<context>/<aggregate>/{id}/wow.lifecycle.transfer-owner` | `{"ownerId": "…"}` |
| `TransferSpace` | `POST /<context>/<aggregate>/{id}/wow.lifecycle.transfer-space` | `{"spaceId": "…"}` |

`TENANT` and `AggregateIdSource.OWNER` aggregates exclude `TransferOwner` (explicitly listing it or producing `OwnerTransferred` fails compilation / fails with `wow.command.undeclared-event`). Every commit stamps the updated scope, and the built-in `wow.access` subscription updates earlier event streams so history follows the new owner (see [When ownership or attribute changes reach reads](#when-ownership-or-attribute-changes-reach-reads)).

## Declare access attributes

Mark state properties or zero-arg methods with `@Access` to expose domain facts (department, shared users, application ID) to your `AccessPolicy`:

<!-- sample: platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/view/ViewState.kt#access -->

```kotlin
/**
 * The application it was created under: its creation's request fact `app_id`. An access attribute: each caller
 * reads the views of its own application.
 */
@Access
var appId: String = ""
    private set
```

- **Pure & typed:** non-private, non-`suspend`, non-`@Blocking`; returns `String`, `Int`, `Long`, `Boolean`, enum, scalar `value class`, or a non-null `List`/`Set`/`Collection` of non-null elements (strings max 2,048 UTF-8 bytes).
- **Never `@Sensitive` or `writeOnly`:** attributes are readable and queryable as `access.<name>`, so the compiler and Manifest generator refuse `@Access` on sensitive or write-only members ([Masking and Visibility](../reference/masking-and-visibility#access-attribute-validation-rules)).
- **Generated constants:** the compiler generates `<State>Access` (`ViewStateAccess.APP_ID`, plus built-in `OWNER` and `SPACE`).
- **Evolution:** adding a new `@Access` attribute is additive (the background access walk stamps existing history automatically). Removing, renaming, or retyping an attribute is breaking. If you change the *derivation logic* of an existing attribute without changing its signature, bump `@AggregateRoot(accessRevision = n)` so existing streams and snapshots are re-stamped ([Rebuild and Replay](../operate/replay#access-attributes)).

## Write an access policy

Register one `AccessPolicy<S>` Spring bean per aggregate using `accessPolicy { … }`:

<!-- sample: platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/ViewStoreConfiguration.kt#access -->

```kotlin
@Bean
fun viewAccess(): AccessPolicy<ViewState> = accessPolicy {
    readWrite { caller -> allOf(ViewStateAccess.APP_ID eq ViewApps.appOf(caller), ownerAndSpace(caller)) }
}

/** Preferences are one per space: a caller sees one stream of a definition, the one whose id it derives. */
@Bean
fun preferencesAccess(): AccessPolicy<ViewPreferencesState> = accessPolicy {
    readWrite { caller ->
        allOf(
            ViewPreferencesStateAccess.APP_ID eq ViewApps.appOf(caller),
            ownerAndSpace(caller),
            exactSpace(ViewPreferencesStateAccess.SPACE, caller),
        )
    }
}

/** A wording is one per space, as preferences are: a caller sees one stream of a dataset. */
@Bean
fun wordingAccess(): AccessPolicy<DatasetWordingState> = accessPolicy {
    readWrite { caller ->
        allOf(
            DatasetWordingStateAccess.APP_ID eq ViewApps.appOf(caller),
            ownerAndSpace(caller),
            exactSpace(DatasetWordingStateAccess.SPACE, caller),
        )
    }
}

/** The aggregates of [caller]'s exact space, or of none when it names none (the default rule then compares none). */
private fun <S : Any> AccessScope<S>.exactSpace(space: AccessAttribute.Single<S, String>, caller: Caller) =
    caller.scope.spaceId?.let { space eq it } ?: space.isNull()
```

- **Both `read` and `write` are required** (or use `readWrite { … }`; use `write { denyAll() }` for read-only aggregates). An `AccessPolicy` **replaces** the default rule — call `ownerAndSpace(caller)` explicitly when you want to keep it. When multiple aggregates share one state class, pass `accessPolicy(aggregate = …)`.

| Predicate | Matches when |
| --- | --- |
| `A eq value`, `A isIn values` | Single attribute equals value or is in collection |
| `A startsWith prefix` | Single string attribute matches materialized-path prefix (end both with separator, e.g. `/acme/sales/`) |
| `A.isNull()` | Single attribute was stamped as `null` (streams stamped before `A` existed match neither `isNull()` nor `not(...)`) |
| `M contains value`, `M containsAny values`, `M.isEmpty()` | Multi-valued attribute membership or emptiness |
| `allOf(…)`, `anyOf(…)`, `not(p)` | Boolean combinators (`not` matches only when the aggregate holds a value) |
| `allowIf(condition)`, `allowAll()`, `denyAll()` | Three-valued caller condition (`Boolean?`: `true` allows, `false` denies, `null` yields `Unknown` — pass `caller.hasRole("auditor")` directly and negate via `not(allowIf(caller.hasRole("suspended")))` rather than `== true`), explicit public access, or deny |

**Fail-closed missing values:** comparing against a missing caller claim (`caller.claim("org")`, `caller.claims("departments")`), an unstamped attribute, or unknown caller roles (`caller.roles == null`, where `caller.hasRole(...)` returns `null`) never grants access, even inside `not(...)`. `"roles"` is refused as a claim name — use `callerHasRole(role)` or `allowIf(caller.hasRole(role))`. For large amounts of public data on PostgreSQL/MongoDB, prefer an indexed attribute (`visibility eq "public"`) over `isNull()` (which cannot use an index).

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/AccessPolicySpecTest.kt#policy -->

```kotlin
private val documentAccess = accessPolicy<Document> {
    read { caller ->
        anyOf(
            DocumentAccess.DEPARTMENT isIn caller.claims("departments"),
            DocumentAccess.SHARED_WITH contains caller.subject,
            DocumentAccess.OWNER eq caller.subject,
            allowIf(caller.hasRole("auditor")),
        )
    }
    write { caller -> DocumentAccess.DEPARTMENT isIn caller.claims("departments") }
}
```

### Declarative rules (`read(rule)`) {#declarative-rules}

You can also write a policy as a declarative rule instead of a Kotlin lambda — using `read(rule)`, `write(rule)`, or `readWrite(rule)` with `AccessPolicyBuilder`'s caller values (`callerClaim(name)`, `callerClaims(name)`, `callerHasRole(role)`, `callerSubject()`, `callerOwner()`, `callerSpace()`, `callerApp()`, `callerTenant()`) and `ownerAndSpace()` (plus `allOf(…)`, `anyOf(…)`, `not(…)`, `allowAll()`, `denyAll()`, and the same attribute predicates):

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/AccessPolicySpecTest.kt#rulePolicy -->

```kotlin
private val documentRuleAccess = accessPolicy<Document> {
    read(
        anyOf(
            DocumentAccess.DEPARTMENT isIn callerClaims("departments"),
            DocumentAccess.SHARED_WITH contains callerSubject(),
            DocumentAccess.OWNER eq callerSubject(),
            callerHasRole("auditor"),
        ),
    )
    write(DocumentAccess.DEPARTMENT isIn callerClaims("departments"))
}
```

- **When to choose the rule form:** Prefer `read(rule)` whenever the read check compares only access attributes, literals, and caller claims, scope, or roles. The ClickHouse sink writes a declarative read rule into `wow_catalog`, so the analytics catalog and every subscribed service node evaluates it locally without calling the owning service. Use the code form (`read { caller -> … }`) only when evaluation requires arbitrary Kotlin code or external lookups — for datasets, reading nodes must then ask the owning service at query time and refuse the whole query (usually with `wow.peer.unavailable`, even on a `LEFT` join) whenever no owning node answers ([Datasets and the Analytics Catalog](../data/datasets#define-a-dataset)).
- **Only `read` counts for datasets:** A policy that pairs a declarative `read(rule)` with a `write { caller -> … }` lambda in Kotlin code still travels with the table in `wow_catalog`.

### Default deny and the startup checks

A node **refuses to start** if:
- any hosted aggregate declares `@Access` attributes without registering an `AccessPolicy`;
- a policy targets a state with no matching aggregate, an ambiguous shared state without `aggregate = …`, or two policies target the same aggregate.

## Where a policy applies

One `AccessPolicy` governs every read and write path uniformly:

- **Snapshot queries:** `read` is pushed directly into the database query filter against the stored snapshot written asynchronously by `wow.snapshot` (and `wow.snapshot:<store>` for additional stores).
- **State reads, history, and traces:** evaluated against the aggregate's attributes (hidden aggregates answer `404 wow.aggregate.not-found`); latest state reads read the stored snapshot when present, while history and trace reads catch up to the log head ([Who sees a state](./reading-state#who-sees-a-state)).
- **Event queries:** evaluated against stamped `access` attributes on each stream, updated asynchronously by `wow.access` after transfers or attribute changes (normally within seconds while running).
- **Datasets:** bound datasets evaluate `read` against the aggregate's current attributes in ClickHouse ([Publish Datasets](./datasets#rows-of-an-aggregate-with-an-access-policy)).
- **Commands:** evaluated **before** deciding (`404` if caller cannot read, `403` if caller can read or on creation) and **after** deciding on creations or attribute changes (`403` without appending if the decision would move the aggregate out of the caller's write reach; `TransferOwner`/`TransferSpace` are checked before deciding only).

`ReadAuthorizer` / `CommandAuthorizer` run before policies; `@Sensitive` masks run after reads.

### When ownership or attribute changes reach reads {#when-ownership-or-attribute-changes-reach-reads}

Commands, history reads (`?version=`, `?at=`), and traces always evaluate against the live head immediately. Snapshot reads, snapshot queries, event queries, and bound datasets follow asynchronous subscriptions (`wow.snapshot` / `wow.snapshot:<store>` for snapshots, `wow.access` for re-stamping earlier event streams, and the ClickHouse sink's `_state` table for datasets):

- **Normally within seconds, with no upper bound when stopped or parked:** While the subscriptions are running normally, changes typically reach reads within seconds (and public commands using the default `snapshot` wait finish only after the primary snapshot is written). There is **no upper time bound** while `wow.snapshot` (or `wow.snapshot:<store>`), `wow.access`, or the ClickHouse sink is stopped, lagging, or has parked the aggregate. Until the subscription catches up or the parked entry is retried, snapshot reads and snapshot queries continue to return the **last snapshot written before the change** (never newer commits), event queries continue to evaluate against the previously stamped attributes on earlier streams, and datasets continue to evaluate against the previously written `_state` attributes (for policy-change cache and polling windows on datasets, see [When a changed rule applies](#when-a-changed-rule-applies)).
- **Cutting access immediately:** Do not wait for asynchronous snapshot writing, event re-stamping, or ClickHouse sink updates when a caller must lose access right away. Revoke the caller's session or token at your identity provider or gateway, block the caller in `ReadAuthorizer` / `CommandAuthorizer` (which run before any query or policy), or enforce a caller-side rule (claims or roles) in `AccessPolicy` that evaluates directly against the incoming caller rather than waiting for stored aggregate attributes to re-stamp.

### When a changed rule applies {#when-a-changed-rule-applies}

On datasets served by the analytics catalog or by another subscribed service, a changed access policy takes effect after the polling and cache windows below:

| The policy is | What passes before the new rule holds | Set by |
| --- | --- | --- |
| Code (`read { … }`) | The answer a reading node caches for a caller's identity — **20 s** by default, never more than **30 s** — from when the last node running the old code stops, or from when external data the policy consults changes | No configuration key (20 s default TTL, 30 s client cap) |
| A rule (`read(rule)`) | The owning service's ClickHouse sink writes its updated `wow_catalog` row when it starts (or refreshes); the catalog watcher looks for changed rows, runs `SyncSource`, and recompiles and republishes affected datasets; catalog nodes reload publications and subscribed services poll the feed. Counted from the new row's `written_at` (excluding sink startup, failed writes or polls, and `SyncSource` backoff), recompiling and republishing one dataset takes under **1 s** (measured 66–145 ms across three ClickHouse runs with default intervals), so the **old rule stops being applied** within **about 36 s** on a catalog node (`30 s` + `5 s` + compile/publish) and **about 61 s** on a subscribed service (`30 s` + `30 s` + compile/publish). When changing an existing rule, datasets answer `409 wow.query.dataset-unavailable` while the previous release's last `wow_catalog` row remains within the 45-minute liveness window, and the **new rule starts answering** once that older row ages out (up to about 60 minutes after the old release stops, because running sinks refresh every 15 minutes) | `wow.analytics.catalog.refresh-interval` (30 s); then `wow.analytics.catalog.datasets.refresh-interval` (5 s) on catalog nodes, or `wow.query.dataset.catalog.poll-interval` (30 s) in a subscribed service |

- **Catalog away or watcher disabled:** While the analytics catalog is unavailable, or with `wow.analytics.catalog.watch.enabled: false`, a changed rule does not reach readers at all, since they continue serving the published definition they hold.
- **Sync failure backoff:** A table whose `SyncSource` fails is retried after ever longer pauses, up to **30 minutes**, for as long as its warehouse listing does not change (retrying immediately if the listing changes).
- **Source approval required:** With `wow.analytics.catalog.require-source-approval: true`, adopting a changed access rule resets the source's `ApproveSource` approval, so affected datasets stay unavailable (`409 wow.query.dataset-unavailable`) with no time bound until an approver approves the source again.
- **Differing rules within the 45-minute liveness window:** Because the catalog judges liveness from `wow_catalog.written_at` rather than process liveness, any two trusted rows with differing access rules written within 45 minutes of the newest row stop affected datasets from serving (`409 wow.query.dataset-unavailable`) until the older row ages out — on stop-then-start deployments as well as rolling upgrades (up to about an hour after the older release stops; see [Datasets and the Analytics Catalog](../data/datasets#sources)).

## What is trusted

Internal platform channels bypass `AccessPolicy`:
- **Derived commands** (sagas, timers, compensations) carry the root command's causation and scope.
- **Service identities** (`Caller.ofService("<wow.service>")`) call internal ports bounded by the peer's `wow.callers.<service>` allowlist ([Close the internal port](../operate/security#close-the-internal-port)). Note: in-process `CommandClient` defaults to anonymous (refused by policies) unless given `of(Caller.ofService(...))`.
- **Trusted reads** (`NodeQueryApi.trusted()`) and subscription handlers' `context.queries` (pinned to the commit's tenant).

## Test a policy

Test policies directly with `accessPolicySpec(model, policy)` — zero Spring context, identical to kernel and query evaluation:

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/AccessPolicySpecTest.kt#spec -->

```kotlin
@Test
fun `a caller reads and changes what the policy grants on the aggregate its events leave`() =
    accessPolicySpec(model, documentAccess) {
        given(Created("sales"), Shared("bob"))
        whenCaller(subject = "bob", claims = mapOf("departments" to listOf("hr"))) {
            expectRead()
            expectNoWrite()
        }
        whenCaller(subject = "carol", claims = mapOf("departments" to listOf("sales"))) {
            expectRead()
            expectWrite()
        }
        whenCaller(subject = "dave") {
            expectNoRead()
            expectNoWrite()
        }
        whenCaller(subject = "erin", roles = listOf("auditor")) { expectRead() }
    }
```

In `aggregateSpec`, pass `policy = documentAccess` and assert derived attributes with `expectAccess(mapOf(…))` ([Test Domain Code](./testing)).

## A fixed tenant

Pin an aggregate type whose instances all live in one tenant via `wow.aggregates.[<context>.<aggregate>].tenant`:

- **Default landing:** commands naming no explicit cross-tenant target (including saga/timer commands acting in their source event's tenant) land in the fixed tenant.
- **Explicit mismatch refused:** naming a different tenant via `Wow-Scope` (or a reserved target) fails with `400 wow.command.malformed` (never silently rewritten).
- **Target service decides across services:** callers and relaying nodes send their tenant and optional target; the target service applies its own fixed-tenant config at intake and authorizes the vouched caller ([Authorize commands](../operate/security#authorize-commands); rolling-upgrade notes in [Upgrades](../operate/upgrades#a-fixed-tenant-across-services)).
- **Owner IDs share one namespace:** under a fixed tenant, `owner = "u1"` from tenant A and tenant B are treated as the same owner — never fix the tenant of an `OWNER` aggregate unless owner IDs are globally unique across tenants.
- **Existing commits checked at start:** a node refuses to start, or to activate from standby, while the type's log holds commits in other tenants: its commands and reads would no longer find those aggregates, and a create could begin a second one of the same ID. The refusal names the type, the store, the fixed tenant and an aggregate it found. Fix the type to the tenant its aggregates are in, or take the key out. When that data is left there on purpose, set `wow.aggregates.[<context>.<aggregate>].allow-other-tenants: true` beside the `tenant`: the node starts and warns of it at every start (and also starts with a warning if the probe cannot finish, such as a MongoDB log where another tenant holds only a large number of voided requests on `request_key`).

The check sees the registered log as it is at that moment, so three cases are yours to watch:

- **Taking `tenant` out again:** what was committed in the fixed tenant stays there, out of its callers' reach, and no start says so.
- **A log whose registry record is missing:** a store whose `wow_log_aggregate` record for the type was lost (for example, an incomplete restore) is not seen to hold commits until a node registers the type again.
- **A rolling update that adds `tenant`:** a node still on the earlier configuration may commit in a caller's tenant after a new node was checked. The next start refuses it.

## Act in another scope

Authorized callers (such as support tools with cross-scope permission) target another tenant or scope using the `Wow-Scope` HTTP header or `CommandRequest.targetScope` ([Wow-Scope](../reference/http#wow-scope)). Naming only a tenant keeps the caller's own owner and space (pass `owner=?0, space=?0` / `Scope.NONE` to clear them). The commit records that the operator acted elsewhere, and any `AccessPolicy` still applies there (grant support roles explicitly via `allowIf(caller.hasRole("support"))`).
