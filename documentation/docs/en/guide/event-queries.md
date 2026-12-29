---
title: Query Event Streams
description: Query an aggregate type's committed event streams, one row per commit, filter by the events they hold, and analyze them per event; visibility and unpinned queries.
outline: deep
---

# Query Event Streams

Answer audit timelines, "who changed what and when," and per-event analytics directly from your event log—with zero custom ETL pipelines or read-model projections. Alongside `snapshot` queries over current state ([Query Snapshots](./queries)) and point state/trace reads ([Read State](./reading-state)), every aggregate type exposes an `events` query model speaking the same unified [Query Language](../reference/query-language) while enforcing current caller visibility and `@Sensitive` masking.

## One row per commit

Query committed streams at `POST /<context>/<aggregate>/events/query` (or in Kotlin via `QueryApi.of(caller).events(type)`). Each row represents one committed event stream:

| Field | Holds |
| --- | --- |
| `aggregateId`, `tenantId`, `version` | The aggregate identity and its version after the commit |
| `commitTime` | Commit timestamp in epoch milliseconds |
| `commandId`, `requestId`, `commandType` | The command that produced the commit |
| `ownerId`, `spaceId`, `access`, `operator` | Commit-time scope, current stamped access attributes (including owner/space; `null` if unstamped), and the operator who issued the command |
| `events` | Ordered list of events in the commit, each with `name`, `revision`, and `body` |

For example, the eShop catalog fetches a product's timeline, counts commits containing `ProductPublished`, and aggregates event counts by name:

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#events -->

```kotlin
val events = catalog.post(PRODUCT_EVENTS, """{"kind":"list","filter":{"op":"id","value":"$product"}}""", BUYER)
    .assertOk().json["list"]
events.values().map { it["version"].asInt() }.assert().containsExactly(1, 2)
events.values().map { it["events"][0]["name"].asString() }.assert()
    .containsExactly("eshop-catalog.product.ProductCreated", "eshop-catalog.product.ProductPublished")
// On the unified engine: an event condition is an element match; per-event analytics expand.
val published = """{"op":"element-match","field":"events","predicate":""" +
    """{"op":"eq","field":"name","value":"eshop-catalog.product.ProductPublished"}}"""
catalog.post(
    PRODUCT_EVENTS,
    """{"kind":"count","filter":{"op":"and","operands":[{"op":"id","value":"$product"},$published]}}""",
    BUYER,
).assertOk().json["count"].asLong().assert().isEqualTo(1)
val perEvent = catalog.post(
    PRODUCT_EVENTS,
    """{"kind":"aggregate","filter":{"op":"id","value":"$product"},"elements":[{"path":"events"}],""" +
        """"groupBy":[{"type":"terms","field":"name","alias":"event"}],"metrics":[{"type":"count","alias":"n"}]}""",
    BUYER,
).assertOk().json["rows"]
perEvent.values().map { it["event"].asString() to it["n"].asLong() }.assert().containsExactly(
    "eshop-catalog.product.ProductCreated" to 1L,
    "eshop-catalog.product.ProductPublished" to 1L,
)
```

Core query patterns:

- **Timeline:** `list` filtered by `id` (`aggregateId`) and sorted by `version`.
- **Event predicate:** `element-match` over `events`—a commit matches when any of its events satisfies the predicate (written relative to the event, e.g. `name` or a body field).
- **Per-event analytics:** Expand events first via `"elements":[{"path":"events"}]` so each event becomes its own row for `groupBy` and `metrics`. Aggregating an event field without expanding is refused because one commit can hold multiple events.

How event evolution and field masking apply to `events` queries:

- **Upgraded reads vs. stored-body filters:** Events are returned upcast to their current revision. Because the log stores raw written bodies, any body field declared by an event past revision `1` refuses filters, sorts, groups, and metrics (`UNSUPPORTED_CAPABILITY`)—even across other events declaring the same field name. Existing clients and saved views querying those fields are refused from the release that raises the revision onward; `checkWowManifest` keeps the raise additive and warns on the first raise with the affected fields and any sharing events ([Raise the revision](./event-evolution#raise-the-revision)). To keep filtering, sorting, or aggregating those fields, query a [projection](./projections) or a [dataset](./datasets) instead.
- **Per-event field scoping & open shapes:** Filtering, grouping, aggregating, or array-expanding a body field reads only events whose known Manifest schema declares that field. Fields under a map, unknown-shape value, or free object (`{"type": "object"}`, `ObjectNode`) count as declared (except when the entire event body is a free object, which declares none), but open paths refuse comparison, sorting, grouping, and presence checks (`UNSUPPORTED_CAPABILITY`) even when another event types that path; list reads still return stored values. Unknown events, newer-revision events (whose `body` returns `null`), and older revisions missing the field behave as if the field is absent: `eq`/range/string operators never match them, `ne`/`not-in`/`is-null`/`not-exists` do match them, `groupBy`/`sum`/`avg` include only declaring events (`null`/`missingKey` only for declaring events with no value), and multi-field `search` checks each field only on events that declare it. Counting expanded events counts every event.
- **Strictest-event masking:** Each event's `body` is masked according to its own schema (two events can even apply different masks to a same-named field). Filters and groups over a shared field enforce the strictest sensitivity among all declaring events: if any marks it `CONFIDENTIAL`, no event allows comparing it; if one marks it `DISPLAY` and another leaves it plain, comparison requires `wow.query.sensitivity.display-comparable: true` and grouping is refused on both. See [Query Language](../reference/query-language) and [Masking and Visibility](../reference/masking-and-visibility) for complete operator and masking rules.

## Who sees what

Event queries expose only commits of aggregates the caller is permitted to read **now**, filtered by each stream's stamped `access` attributes (mirroring snapshot visibility):

- **Access policy:** Shows streams only for aggregates whose policy's `read` grants the caller access ([Where a policy applies](./ownership#where-a-policy-applies)).
- **Standard scope:** Bounded by the caller's tenant and, for owner- or space-scoped callers, by the aggregate's *current* `access.owner` and `access.space`. After ownership transfer, the new owner sees the full history and the former owner sees none. Explicit query filters on `ownerId` or `spaceId` evaluate commit-time values.
- **Unstamped streams (`access == null`):** Streams imported from 9.x remain hidden under access policies, owner/space scopes, and unstated ownerless callers until `migrate-data snapshot` or the type's access walk stamps them ([Rebuild and Replay](../operate/replay#access-attributes)).
- **Restamping & freshness:** When an aggregate's access attributes change, Wow's backend logs and the Elasticsearch events store restamp earlier streams automatically (typically within seconds while `wow.access` is running, with no upper time bound while the subscription is stopped, lagging, or has parked the aggregate; Elasticsearch reflects changes after the next index refresh, [Event search](../operate/elasticsearch#event-search), [When ownership or attribute changes reach reads](./ownership#when-ownership-or-attribute-changes-reach-reads)). Startup fails if a store would serve an events model without restamping support. Custom `EventQueryBackend` beans bypass host checks and are responsible for keeping stamped attributes current. History reads (`?version=`, `?at=`) and traces always authorize against the latest state caught up with the log, while latest state reads (`GET …/state`) use the stored snapshot when present ([Who sees a state](./reading-state#who-sees-a-state)).
- **Read authorizers & masking:** Read authorizers reject unauthorized callers before scanning any data ([Authorize reads](../operate/security#authorize-reads)), and `@Sensitive` fields are masked consistently ([Masking and Visibility](../reference/masking-and-visibility)).

## Unpinned queries

Queries pinned to specific aggregate ids are inexpensive direct key lookups. On PostgreSQL and MongoDB, logs also index access attributes (owner, space, and declared attributes) so access-policy queries hit indexes. Any other unpinned query scans the aggregate type's write-side event log (bounded by query budgets and the store's bulkhead). To protect write stores from log scans, disable unpinned queries at any scope ([Configuration Keys](../reference/configuration#wow-query-events)):

| Key | Applies to |
| --- | --- |
| `wow.query.events.unpinned: refuse` | All event queries |
| `wow.stores.<name>.query.events.unpinned` | Aggregate types on one store |
| `wow.aggregates.[<context>.<aggregate>].query.events.unpinned` | One aggregate type |

Refused unpinned queries return `400 wow.query.invalid` (`storage-unsupported` on `aggregateId`), and the model descriptor advertises `aggregate-required` so clients know to pin queries. On MongoDB, set [`wow.mongo.query-read-preference`](../reference/configuration#wow-mongo) to route event queries to secondaries.
