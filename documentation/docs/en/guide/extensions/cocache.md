---
title: Share State through CoCache
description: Read another context's aggregates from a shared CoCache cache as their generated views, kept by the context that owns them, with nothing to declare.
outline: deep
---

# Share State through CoCache

Reading another context's aggregate repeatedly from a saga, name lookup, or internal computation either hammers internal HTTP routes or forces you to maintain fragile manual caches with custom invalidation topics. `wow-cocache` eliminates that hand-rolled cache invalidation by keeping generated state views in a shared two-tier [CoCache](https://cocache.ahoo.me/) cache (Redis L1 + local L2 in each service):

- The context that **owns** the aggregate writes each state into the cache after its own commit, in version order.
- Every **reader** injects `StateViewCache<V>` of the generated view and reads it—no cache declarations, no custom subscriptions, and no hand-maintained copy per reader.

A service that cannot reach the shared Redis reads the same views with the [typed peer read](../reading-state), `queries.snapshots<V>()`: the cache is an acceleration of that read. Where the owner publishes its states, an answer lags by the delivery of its commits, just like a projection; where it does not, by ten seconds at most. [Lifetimes and local copies](#lifetimes-and-local-copies) names the two cases that lag longer.

## Add the modules

<!-- sample: fragment -->

```kotlin
dependencies {
    // The domain: the cache's interface, with no dependency of its own.
    implementation("me.ahoo.wow:wow-cocache-api")
}
```

<!-- sample: fragment -->

```kotlin
dependencies {
    // The server: the caches through CoCache, CoCache's starter and its Redis backend.
    implementation("me.ahoo.wow:wow-cocache")
    implementation("me.ahoo.cocache:cocache-spring-boot-starter")
    implementation("me.ahoo.cocache:cocache-redis")
}
```

`wow-cocache-api` holds `StateKey` and `StateViewCache` and nothing else, so a domain module that uses them pulls in neither CoCache nor Redis. `wow-cocache` turns itself on when the application runs CoCache, that is, when CoCache's starter has a backend (`cocache.backend: redis`, with Spring's `spring.data.redis.*`; `memory` for one JVM). It runs on CoCache 8 (`cocache-core`; its suspending views are in the core, so there is no `cocache-coroutines`). Declare CoCache's starter and `cocache-redis` at 8.2.0 or later: on Spring Boot 4.2, the Redis backend of 8.1.0 and earlier rejects its first command to each primary of a Redis Cluster.

## Read a state

The reader injects the cache of the view the owner's api module generates, `<State>View`, and reads it by the aggregate's tenant and id:

<!-- sample: fragment -->

```kotlin
@Saga
class PaymentGatewaySaga(
    private val gateway: PaymentGateway,
    private val orders: StateViewCache<OrderStateView>,
) {
    @OnEvent
    suspend fun onPaymentRequested(event: StateTypedEvent<PaymentState, PaymentRequested>): CommandRequest<*> {
        val order = orders.get(event.ref.tenantId, event.ref.id)
        // ...
    }
}
```

A state the cache does not hold, whose owner cannot be read now (unreachable, no route to it from this node, a timeout) or whose cache backend fails, is a `StateViewUnavailableException`, naming the keys. Nothing else is: a defect in the reading code, or an owner's state that does not decode as the reader's view, is thrown as it is. A state in the cache that does not decode as the reader's view is read from the owner instead, and the cache keeps the owner's state at its version.

Whether to fall back on it is the reader's call. A read for the reader's own use, a name or a description, may fall back. A read a decision rests on must not: it fails, and the handler retries and then parks as any failure does. The eShop's payment reads the order it charges to say what the charge is for, its own use, so a payment never waits on the ordering for it. It catches exactly the unavailable state, which the cache logs once per outage, and charges by the order's id:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGatewaySaga.kt#read-order -->

```kotlin
/**
 * The order [orderId] as the ordering's shared cache gives it; null when the cache cannot serve it now (the
 * ordering does not share its orders here, or a miss cannot reach the ordering service). The charge's description
 * is the saga's own use of the order, so a payment never waits on the ordering for it. Only an unavailable order
 * falls back, which the cache itself logs: an order that does not decode, or a defect, fails the handling as any
 * error does.
 */
private suspend fun orderOf(tenantId: String, orderId: String): OrderStateView? = try {
    orders.get(tenantId, orderId)
} catch (_: StateViewUnavailableException) {
    null
}
```

- `get(key)` and `get(tenantId, id)` answer the view, or `null` when the aggregate does not exist or is deleted.
- `getAll(keys)` answers the views of the aggregates that exist: one read of the cache, and one query of the owner per tenant for those it misses, their ids in one `IN`.

Everything about the cache is derived automatically from the view, so the owner and every reader agree with zero configuration:

- **Cache name, key, and value:** Named `wow.<context>.<aggregate>` from `@StateView`; keyed by `<tenantId>/<id>` with `%` and `/` escaped as `%25` and `%2F` (matching aggregate refs, so tenant `a/b` + id `c` and tenant `a` + id `b/c` never collide); valued as the view's JSON.
- **Isolating separate logs on one Redis:** One key prefix belongs to one log. Two deployments of the owner with separate logs sharing a Redis (for example per region, or a developer's local database) each need their own `cocache.key-prefix` shared with their readers; under one prefix each refuses to start on the other's commits ([below](#after-a-restore)).
- **Spring vs standalone creation:** Every view listed by contract jars on the class path (`META-INF/wow/state-views.txt`, generated beside the contract) receives a `StateViewCache<V>` bean automatically. Outside Spring, `StateViewCaches.of<V>()` creates the same cache through CoCache's `CoCacheFactory`:

<!-- sample: fragment -->

```kotlin
val caches = StateViewCaches(CoCacheFactory(runtime)) { queryApi }
val orders: StateViewCache<OrderStateView> = caches.of()
```

In a Spring application the caches are created by the `CoCacheFactory` bean of CoCache's starter, so CoCache's settings apply to them; a factory on the runtime alone, as above, applies none.

A view the cache does not hold is read from the owner through the node's typed queries: in process when the node serves the aggregate, else over HTTP on the owner's internal port as this service ([Call Other Services](../calling-services)). An aggregate that was never created is cached as absent (CoCache's negative cache), for no longer than a state read this way.

## Write the states: the owner

The owning service lists the aggregate types whose states it shares:

```yaml
wow:
  cocache:
    publish:
      - eshop-ordering.order
```

Each listed type is written by a sink subscription of its own, `wow.cocache-sink.<aggregate>`, on the owner's state stream. It checkpoints, retries and parks like any subscription ([Handle Failures](../failures)):

- A commit writes the aggregate's state after it, at the commit's version, and only over an older version, when the sink reaches it within five seconds of when it was written. A commit reached five seconds or more from when it was written evicts the key instead of writing an older state ([a sink that is behind](#lifetimes-and-local-copies)). While an entry lives, a commit delivered again or an old owner beside the new one does not take it back. An entry the owner wrote lives for `wow.cocache.ttl`; what a reader filled, or an eviction left, for ten seconds at most.
- A deleting commit within five seconds of when it was written writes a tombstone at its version, which reads as absent and which no older state undoes; a late deleting commit evicts the key instead.
- A reader's load of a missing state holds CoCache's lease on the key, and the owner's write takes it over: a load that read an older state never puts it back.
- The state is written as a read of the owner returns it: every [`@Sensitive`](../queries#describe-what-types-cannot) value, `DISPLAY` and `CONFIDENTIAL` alike, is replaced by its mask using the application's custom mask strategies, and anything the state's schema does not describe (undeclared properties on a closed object, or values of another JSON kind than the schema admits) is omitted ([Masking and Visibility](../../reference/masking-and-visibility), [Where masking stops](../queries#where-masking-stops)). So an entry the owner writes matches what a reader's miss loads under the same masks, and neither Redis nor any local copy holds a raw phone number or secret. An entry keeps the masks of the time it was written until the aggregate's next commit writes it again or its lifetime ends: after a release that masks more, a miss loads the state as the owner masks it now, while an entry written before answers what the earlier masks left.
- A state the view no longer reads once masked, where the stored state reads into it, holds a value the mask left out that the view requires: Wow's JSON writes it otherwise than the schema describes. The sink tells it apart by putting back what the mask left out, the masked values still masked: only when that reads into the view does it hold the value left out for the cause. A read of the owner leaves it out too, so the sink evicts the key instead of caching the stored value or parking: every read of the key loads from the owner and fails as that read does, never answered by the state cached before, which the eviction's version keeps out for the ten seconds a reader's fill lives, and after them the commit that evicted it does, delivered again right behind it and evicting again; the type's other states are written as ever. One WARN line names the view, once; the masks' own WARN line names the path. Any other state the view does not read fails the write as before, one holding a masked value the view cannot read among them.

A state no one reads pays no write: an aggregate type that is not listed is not written. A listed type must be one of the service's own, with a view in its api's contract; otherwise the service does not start, and the error names `wow.cocache.publish`. The sinks mask the states by the node's state masks (`StateMasks`), which Wow's Spring Boot host declares with the query side; a node that lists types and has none does not start, whatever their schemas, and the error names `wow.cocache.publish`.

## Lifetimes and local copies

- **How long a state lives in Redis:** `wow.cocache.ttl` on the owner, for the states and tombstones it writes, one hour when it is not set. CoCache's own `ttl` of the cache does not reach them.
- **What a reader fills:** a state a reader loads on a miss, a deleted or a never created aggregate too, lives for ten seconds at most, and every local copy of it ends with it. A reader cannot tell whether the owner writes the type: where it does not, no commit replaces the fill, and this bound is how far an answer may lag. CoCache's `ttl`, `absent-ttl` and `tombstone-ttl` of the cache can shorten it; a longer one is cut down, and the service says so in one WARN line at start. So once an owner's entry has expired, an aggregate in use costs the owner one read every ten seconds until its next commit. The same holds for a published type when a reader fills a version before the owner's sink writes it: the sink's write of the same version is refused, so that entry ends after ten seconds, whatever `wow.cocache.ttl` says.
- **A sink that is behind:** a commit the sink reaches five seconds or more from when it was written (behind or ahead) is not written. The sink evicts the key (turning even a newer cached entry into a ten-second version marker), and the next read loads the state the owner's queries answer. A type listed for the first time, a replay, commits that waited while no node ran, and a sink whose node clock differs by five seconds or more from the committing node's clock therefore write no state: once the backlog clears, readers fill those aggregates ten seconds at a time until their next commit. An older state can still be put back when node clock skew and a stall on the way to Redis together exceed five seconds. A reader's `ttl` or `tombstone-ttl` below ten seconds shortens this margin, and five seconds or less leaves no margin. The older state lasts until the aggregate's next commit, or the end of `wow.cocache.ttl`.
- **A lost invalidation:** a write tells every local copy to go. A copy that misses it, its node cut off from Redis, answers the earlier state until its `local-max-age` ends, five minutes by default.
- **A type taken off `wow.cocache.publish`:** what the owner wrote before lives out the owner's lifetime, and nothing replaces it meanwhile. [Clear the type](#after-a-restore) when that is too long.
- **Local copies** are each reader's own: `cocache.caches.[wow.<context>.<aggregate>].*` (`local-maximum-size`, `local-max-age`), as CoCache documents them. CoCache's `cocache.defaults.cache.*` fills what neither the cache's own settings nor Wow's declaration set, and `cocache.overrides.cache.*` only tightens. Every duration has its unit (`30m`, `10s`).
- **No early refresh by default:** the caches declare `refresh-window: off`. The owner writes every fresh commit's state after it commits, so a refresh would only read the owner again, over HTTP on a reader; CoCache's global `cocache.defaults.cache.refresh-window` does not reach these caches. `cocache.caches.[wow.<context>.<aggregate>].refresh-window` turns refresh-ahead on for one cache, which then reads the owner before a copy expires; a window of ten seconds or more is off, as no fill lives that long.

```yaml
cocache:
  backend: redis
  caches:
    "[wow.eshop-ordering.order]":
      local-maximum-size: 50000
      local-max-age: 1m
```

## Drop a state from the cache

A state the cache must give up before it expires is dropped with CoCache's actuator endpoint on a node of any service that runs the cache, its key the aggregate's tenant and id as the cache stores them (a `%` or a `/` in either escaped, `%25` and `%2F`, and that `%` encoded again in the URL). The endpoint is exposed only where `management.endpoints.web.exposure.include` lists `cocache`; keep it to operators.

```bash
curl -X DELETE "http://<node>/actuator/cocache/wow.eshop-ordering.order/<tenantId>/<id>"
```

- **The default is CoCache's `evict`, which keeps the version.** Every copy is dropped and the next read loads the state from the owner, and for ten seconds no state older than the dropped one is written back. After that the state the read loaded keeps older ones out for as long as it lives, ten seconds more, unless the owner has committed since.
- **`?purge=true` drops the version too**, so any version may be written again, an older one included. It needs `management.endpoint.cocache.allow-purge: true` and is meant for content that must go entirely, such as a key the owner no longer writes. Prefer `evict`.

The owner's next commit of the aggregate writes the state again either way. A state view is derived: the cache rebuilds from the owner, and nothing is lost by dropping it.

### After a restore {#after-a-restore}

Restoring the owner's database to an earlier point in time ([Restore a database](../../operate/backup#restore-a-database)) rolls the log back, while Redis and readers' local L2 copies may still hold entries written by the lost history. Because `StateViewWriter` (`putIfNewer` / `invalidateIfNewer`) and `StateViewLoader` write each state and each deletion tombstone only over an older aggregate version:

- An entry written by the lost history stays ahead of the restored log: new commits on the restored log at versions up to and including the cached version are ignored instead of replacing it, so readers keep seeing the lost state until the entry's lifetime (`wow.cocache.ttl`) ends or it is dropped.
- A deletion committed in the lost history leaves a tombstone at that higher version, which makes a live aggregate in the restored log read as absent (`null`) until the tombstone expires or is dropped.
- Plain `evict` (`DELETE /actuator/cocache/<cache>/<key>`) keeps the lost version in Redis for ten seconds more, and refuses the restored log's commits at or below it meanwhile; clearing an entry after a restore drops its version at once.

**The service refuses to start on such a cache.** Beside the states, the cache of a published type holds one small entry for each partition of the log, `commit:<partition>`, which names the last commit written there, plus a `sensitivity` entry (living 30 seconds and renewed while an owner writes) that records the sensitivity fingerprints of live owner releases so overlapping releases with different `@Sensitive` rules evict instead of writing. The owner writes `commit:<partition>` before the state it stands for, it never goes back to an earlier commit, and it does not expire. A node looks these commits up in its log before it starts. When the log does not hold one, the node logs an `ERROR` that names the subscription `wow.cocache-sink.<aggregate>`, the partition, the commit and the keys to delete, and stops. It cannot tell a restored log from another one: a log that was emptied, a log in memory after a restart, and a second deployment under the same key prefix are refused alike. Clearing helps the first two; the third needs a prefix of its own. The cases it says less of, or nothing:

- **No entry in a partition** means that nothing is known, not that all is in order: nothing was written there, or only by a version that kept no entry, as during an upgrade until every node of the owner is upgraded, or a Redis that evicts under memory pressure dropped the entry before the states. When a type has no entry at all, an `INFO` line says so.
- **A partition whose entry cannot be read at the start** does not stop the node, which names it at `WARN`, unless another partition's entry shows a lost history. While the destination stays away, the sink asks for one partition at a time at the backoff of `wow.subscription.read-retry`, logging the outage once when it starts and once at `INFO` when the destination answers again (`wow.subscription.read-retry.error-after-attempts` raises no repeated `ERROR` here; alert on the `subscriptions` health instead). The subscription takes nothing of an unread partition before it has an answer, and the `subscriptions` health lists every unread partition under `failing` until then. When the answer is a lost history, only that partition stays so—logged once at `ERROR` and once at `INFO` when cleared—with what to clear under `remedy`, and readers get the lost states until you clear them; it goes on by itself once the keys are gone.
- **What a reader filled** is not covered; it lives for ten seconds at most.
- **Commits lost while the nodes run**, by an [asynchronous failover](../../operate/postgresql#failover), are not looked for: a node checks each partition once. Stop the nodes and clear the caches as after a restore, before new commits replace the entries of the lost ones.
- **A MongoDB log restored to a moment of a hand-over** may hold a partition's last commit and lack an earlier one, since two nodes wrote the partition at once. The entry names the last, so the state of the lost one passes unseen until its lifetime ends.

Clear the affected caches as part of the restore:

- **A few known aggregates:** drop each key with `?purge=true` on CoCache's actuator endpoint (`DELETE /actuator/cocache/wow.<context>.<aggregate>/<tenantId>/<id>?purge=true`, with `management.endpoint.cocache.allow-purge: true`), which removes both the entry and its version from Redis and invalidates every node's local L2 copy. The service still refuses to start, as the entry of the lost commit stays: it cannot tell which aggregates were dropped. Clear the whole type.
- **A full-database point-in-time restore:** CoCache's actuator endpoint removes Redis entries one key at a time (`DELETE /actuator/cocache/<cache>` clears only that node's local L2 tier and leaves Redis untouched). For every aggregate type the restored service lists in `wow.cocache.publish` (and any other of its aggregate types readers cache via `StateViewCache`):
  1. Delete the cache's keys in Redis **before** starting the restored service's nodes, under `<keyPrefix>wow.<context>.<aggregate>:*` (by default `cocache:wow.<context>.<aggregate>:*`, or the prefix set by `cocache.key-prefix` / per-cache `key-prefix`). Removing those keys while the restored service is stopped drops the cached views, tombstones and versions together, so the service's sink does not drop new commits against stale version barriers and its own local L2 tier does not load stale entries.
  2. Clear local L2 copies on every node that reads the cache, because deleting keys directly in Redis does not broadcast invalidations: restart each running reader node or call `DELETE /actuator/cocache/wow.<context>.<aggregate>` on it. If any node — including the restored service's own nodes — was already running when the Redis keys were deleted, restart it or call `DELETE /actuator/cocache/wow.<context>.<aggregate>` on it as well.

Once cleared, misses load the restored state from the owner, and the owner's sink (`wow.cocache-sink.<aggregate>`) writes new commits as usual.

## A trusted read

The cache holds the full view as the service's identity sees it, for every tenant and owner, its `@Sensitive` fields masked as in every read. It is a read for trusted code: a Saga, a name in a message, an internal computation. Never return it to an end user as it is: a user reads the owner's routes, which apply the user's scope.

A handler that needs a sensitive value raw does not get it from the cache, which holds only its mask.

The cache is not where a decision is made. A command decides on its own aggregate's state; a check that must be consistent with another aggregate belongs to that aggregate, which rejects the command it cannot accept ([Rejections](../rejections)).

## What it costs

- The owner and its readers share one Redis. The cache's name, its keys and its value, the view's JSON, are a contract between services. The view's compatibility is the contract's: a field the owner adds breaks no reader, and the compatibility gate checks the rest ([The Manifest and Compatibility](../manifest)).
- Each shared state costs the owner two Redis writes per commit (one of them the small entry that names the commit; a late commit evicts the key instead of writing the state). CoCache announces written and evicted keys to every node that reads the cache. An entry refused because a later commit of the partition was named first counts in `cocache.versioned.stale`, though nothing is wrong.
- CoCache's own meters and health report the caches ([Observability](../../operate/observability)).
