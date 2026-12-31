/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.cocache.api

/**
 * The shared cache of another context's aggregate states, each read as its generated view [V] (the `<State>View` of
 * the context's api module): what a Saga, a name lookup or an internal computation reads instead of querying the
 * context on every call.
 *
 * - **Kept by the context that owns the aggregate.** An owner that publishes the type (`wow.cocache.publish`) writes
 *   each state into the cache after its own commit, in version order, so the cache follows the aggregate; a deleted
 *   aggregate reads as `null`. A state the cache does not hold is read from the owner (its typed query, in process or
 *   over HTTP as this service) and cached, an absent one too, for ten seconds at most.
 * - **How far a read may lag.** Nothing here tells whether the owner publishes the type. Where it does, a hit on an
 *   entry the owner wrote lags only by the delivery of its commits (a commit the owner's sink reaches five seconds or
 *   more from when it was written evicts the key instead of writing an older state, so readers load the state the
 *   owner's queries answer). Any miss is filled by a load of the owner, on a published type too: before the owner
 *   writes the state, after `wow.cocache.ttl` ends, or after an eviction. The age of what a load filled adds up how far
 *   the owner's own read lagged, how long the load took, and up to ten seconds in the cache. The owner's state read
 *   answers its committed snapshot, and replays its log when there is no snapshot, when an older node wrote the
 *   snapshot without an event field the owner reads, or, for a type that declares `@Access` attributes, when the
 *   snapshot is of another state revision or schema. For any other type, a snapshot of an earlier state revision is
 *   answered as stored until it is rebuilt. The list query of a batch ([getAll]) is trusted while the owner reports it
 *   `current`: by default a lag window of one minute that the owner judges by periodic samples, each valid for a short
 *   while, so the actual lag can exceed one minute. So a load does not promise the head of the owner's log, and reads
 *   are not strictly monotonic across an expiry or an eviction: a miss on a `current` list may fill an older version
 *   than was read before. The ten seconds bound how long that one entry stays cached, unless the aggregate's next
 *   commit is written first. They do not promise a newer version afterwards: while the owner still reports `current`,
 *   the next miss may fill the same one again. No lifetime the application's settings give the cache makes those ten
 *   seconds longer. Two cases lag longer: a local copy that missed the invalidation of a write, until its
 *   `local-max-age` ends; and a write whose clock skew and write latency together exceed the five-second margin
 *   (shortened when a reader's `ttl` or `tombstone-ttl` is below ten seconds, with no margin at five seconds or less),
 *   until the aggregate's next commit or `wow.cocache.ttl` ends.
 * - **Declared by no one.** A service injects `StateViewCache<OrderStateView>`: everything else (the cache's name,
 *   its keys, the view's JSON) follows from the view, on the owner and on every reader alike.
 * - **When it cannot serve.** A state the cache does not hold, whose owner cannot be read now, is a
 *   [StateViewUnavailableException]. So is a cached state that cannot be decoded as [V], such as one with an enum
 *   constant a newer owner added: it stays in the cache at its version, for the readers that can decode it, and the
 *   owner is not read again for it. A read for the reader's own use (a name, a description) may fall back on it; a
 *   read a decision rests on must not, and fails as the owner's read fails. The cache logs the first such failure at
 *   WARN, and the next ones at DEBUG until it serves a read again, so a reader that falls back logs nothing itself.
 *   The owner's refusal of a state read that no retry gets past, such as a 403, is no such failure: it is thrown as it
 *   is.
 * - **A trusted read.** The cache holds the full view as this service's identity sees it, for every tenant and owner:
 *   never return it to an end user as it is, nor decide by it what the owner alone decides. A command's decision rests
 *   on its own aggregate's state; a check that must be consistent is the owner's, which rejects the command.
 */
interface StateViewCache<V : Any> {
    /** The cache's name, as the cache metrics and the cache settings name it. */
    val name: String

    /**
     * The state of the aggregate [key] names, `null` when it does not exist or is deleted.
     *
     * The key names the aggregate's own tenant: a type whose tenant its owner fixes is read under that fixed tenant,
     * and a key that names another tenant reads as absent.
     *
     * @throws StateViewUnavailableException when the cache does not hold it and its owner cannot be read now, the
     *   cache's backend fails, or the cached state cannot be decoded as [V] (it stays in the cache at its version, and
     *   the owner is not read again for it): a read that may fall back catches exactly this.
     */
    suspend fun get(key: StateKey): V?

    /**
     * The state of the aggregate [id] of [tenantId], `null` when it does not exist or is deleted.
     *
     * @throws StateViewUnavailableException as [get] of a key does.
     */
    suspend fun get(tenantId: String, id: String): V? = get(StateKey(tenantId, id))

    /**
     * The states of the aggregates [keys] name, those that exist: one read of the cache, then the owner for what it
     * misses. One list query per tenant and thousand ids reads those, and its rows count only while the owner reports
     * them `current`, which can be more than a minute behind (see the class). An id it does not return, or returns more
     * than once, and every id when it is not `current` or the owner refuses it, is read as [get] reads it. So an
     * aggregate is never absent only because a query has not seen it yet.
     *
     * All state reads this cache makes of the owner on a node share one cap of eight at a time: those of a [get], those
     * of every batch, and those of a key read again because it was evicted while a batch was loading it.
     *
     * What the owner's failure means depends on the read it fails:
     * - a refusal of the list query that no retry gets past (such as a 400, 403, 404 or 409) leaves its ids to state
     *   reads, each checked by itself against the owner's authorization and visibility rules for a state read;
     * - such a refusal of a state read is thrown as it is, as [get] throws it;
     * - an owner that is unreachable, has no route from this node or is overloaded (an I/O failure, a 429, a 5xx, or
     *   any problem a retry may get past) makes the batch unavailable at once, with no read for each key.
     *
     * Split a batch of several thousand keys: against an owner that is rebuilding its snapshots or reads a replica,
     * each key the cache misses costs one read of the owner. Three bounds apply to what one call loads:
     * - a list answer past the HTTP client's size limit (16 MiB by default) makes the batch unavailable;
     * - a load that outlasts CoCache's lease (10 seconds by default) is answered, but not written to the shared cache;
     * - CoCache's `load-timeout` (30 seconds by default) bounds one load, not the whole call. It limits how long a read
     *   waits for a load of the owner, after which the read is unavailable. Each load, of a batch or of a single key,
     *   holds itself to the same duration, counted from when it starts, and starts no new read after that. When the
     *   coroutine dispatcher is busy, the caller may time out before the load starts: the load then still runs, stops
     *   at its own timeout, and shares the cap of eight state reads.
     *
     * So one call may outlast `load-timeout`: a key evicted while the batch was loading it is read again in a load of
     * its own, with its own timeout. Within one load, the HTTP client may send the same query more than once, when a
     * retry may get past the failure.
     *
     * @throws StateViewUnavailableException when the cache does not hold some of them and their owner cannot be
     *   read now, the cache's backend fails, or a cached state cannot be decoded as [V] (it stays in the cache at its
     *   version, and the owner is not read again for it). It names all the [keys] asked for.
     */
    suspend fun getAll(keys: Collection<StateKey>): Map<StateKey, V>
}
