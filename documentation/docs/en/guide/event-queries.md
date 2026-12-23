---
title: Query Event Streams
description: Query an aggregate type's committed event streams, one row per commit, filter by the events they hold, and analyze them per event; visibility and unpinned queries.
outline: deep
---

# Query Event Streams

Beside its snapshots, every aggregate type serves its log as a second query model, `events`: one row per committed stream, with its events. It answers what the state alone cannot, such as an aggregate's timeline, who changed what and when, or how often an event happens. This page queries it. The query language is the snapshots' ([Query Snapshots](./queries)); only the fields differ.

## One row per commit

Each aggregate type serves its event streams at `POST /<context>/<aggregate>/events/query`, and in Kotlin through `QueryApi`'s `events(type)`. A row is one commit:

| Field | Holds |
| --- | --- |
| `aggregateId`, `tenantId`, `version` | The aggregate and its version after the commit |
| `commitTime` | When it committed, in epoch milliseconds |
| `commandId`, `requestId`, `commandType` | The command that produced it |
| `ownerId`, `spaceId`, `access`, `operator` | The aggregate's scope, its current access attributes (owner and space among them; `null` when not stamped), and in whose name the commit is recorded |
| `events` | Its events in order, each with its `name`, `revision` and `body` |

The catalog reads a product's timeline, counts its commits that hold a given event, and counts its events by name:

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

- **A timeline** is a `list` filtered by the aggregate's id (`id`), sorted by version.
- **A condition on the events** is an `element-match` on `events`: a commit matches when one of its events matches the predicate, written relative to the event (`name`, a field of its body).
- **Analytics per event** expand the events first: `"elements":[{"path":"events"}]` turns each event into a row of its own for the groups and metrics. A metric over an event field without the expansion is refused, since a commit may hold several events.

Events are read at their current revision, upgraded as the aggregate reads them. The log keeps each body as it was written, so a body field that an event past revision 1 declares takes no condition, sort, group or metric (`UNSUPPORTED_CAPABILITY`), for the other events that declare it too.

A field of an event's body means that field in the events whose schema declares it, at a revision this node knows: a condition on it, a group by it, a metric of it and the expansion of an array in it read those events only. An event declares every field below a map, a value of unknown shape or a free object (`{"type": "object"}`, an `ObjectNode`) of its body, which may hold any name a read then shows; one whose whole body is a free object, as an undescribed event's is, declares none. A path below a free object or a value of unknown shape leaves its type open, so no store compares, sorts, groups or checks presence on it (`UNSUPPORTED_CAPABILITY`), even when another event types that path; reads still return the stored values as they are. Any other event is read as if it had no such field, as a masked read shows it: an event this node's Manifest does not know or at a newer revision than it lists (its body `null`), and an older revision of an event that no longer declares the field. So `eq`, a range or a string operator never matches such an event, while `ne`, `not-in`, `is-null` and `not-exists` do; a group by a body field holds only the events that declare it, its `null` group (or `missingKey`) those of them without a value; a sum or an average of a body field reads only them; a `search` of several body fields reads each of them only in the events that declare it, so an event that declares one of them is not matched by a word in another. Counting the expanded events counts every event, as a list shows each.

Each event's body is masked by its own event's schema. Two events may mask a field of one name by different rules, a prefix kept in one and a suffix in the other, and each event's value is answered by its own. A condition on such a field and a group by it are held to the most protective of the events that declare it: a field one of them marks `CONFIDENTIAL` is compared in none of them, and one that an event marks `DISPLAY` and another leaves plain is compared in both only when `wow.query.sensitivity.display-comparable` is enabled and grouped in neither.

## Who sees what

An events query shows only the commits of aggregates the caller may see now. Each stream records its aggregate's current access attributes, `access`, its owner and space among them, and the node filters the streams on them as it filters the snapshots:

- An aggregate with an access policy shows its streams to the callers its policy's `read` lets read it ([Where a policy applies](./ownership#where-a-policy-applies)).
- Any other aggregate shows them within the caller's tenant and, to a caller acting as an owner or in a space, by the aggregate's owner and space of now (`access.owner`, `access.space`). After a transfer, the new owner sees the whole history and the former owner sees none. A filter of the query's own on `ownerId` or `spaceId` reads the values recorded at the commit.
- A stream not yet stamped has `access` null: one an import from 9.x appended, until `migrate-data snapshot`, or else the access walk of its type, stamps it. It shows neither under an access policy nor to a caller acting as an owner or in a space ([Rebuild and Replay](../operate/replay#access-attributes)).

When an aggregate's attributes change, its earlier streams are stamped again, normally within seconds, by the store that serves its events model: every log of Wow's backends does, and so does the Elasticsearch events store; a node whose events model a store would serve without stamping refuses to start, naming the type, the store and what it lacks. Until then, an events query reads them by the attributes they were stamped with; on the Elasticsearch events store, until the index's next refresh after the stamp, within its refresh interval ([Event search](../operate/elasticsearch#event-search)). An application that gives its own `EventQueryBackend` bean reads stores the host does not know, so the host does not check them: keeping their histories' attributes current is then the application's. A state read is checked on the aggregate's latest state, and a version, a time and a trace on that state caught up with the log, so they are never behind ([Read State](./reading-state#who-sees-a-state)).

A read authorizer that refuses a caller refuses its events queries too, before anything is read ([Authorize reads](../operate/security#authorize-reads)). Fields the state schema masks are masked in the events too.

## Unpinned queries

A query that names its aggregates by id is cheap: it reads each aggregate's streams by their key. On PostgreSQL and MongoDB, a log also indexes the access attributes, the owner and the space and each one the aggregate declares, so a query under an access policy reads its attributes' indexes. Any other query that names none scans the aggregate type's log, on the store the appends write to. Such queries run by default, bounded by the budget and the store's query bulkhead. A deployment that wants none of them on its write store refuses them:

| Key | Applies to |
| --- | --- |
| `wow.query.events.unpinned: refuse` | Every events query |
| `wow.stores.<name>.query.events.unpinned` | The aggregate types on one store |
| `wow.aggregates.[<context>.<aggregate>].query.events.unpinned` | One aggregate type |

A refused query answers `400 wow.query.invalid` (`storage-unsupported` on `aggregateId`), and the model's descriptor lists the constraint `aggregate-required`, so clients know to pin their queries. On MongoDB, `wow.mongo.query-read-preference` sends events queries to a secondary instead ([Configuration Keys](../reference/configuration#wow-query-events)).
