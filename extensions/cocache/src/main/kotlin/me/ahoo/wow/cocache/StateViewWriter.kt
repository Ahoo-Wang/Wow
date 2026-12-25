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

package me.ahoo.wow.cocache

import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.VersionedPut
import me.ahoo.wow.cocache.api.StateKey
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * Writes the states of one aggregate type into its cache at their versions, the owner's writes after each commit:
 * CoCache writes each only over an older version ([SuspendingVersionedCache.putIfNewer]), atomically, so a commit delivered
 * again or an old owner beside the new one does not take an entry back while it lives: one written here for [ttl], a
 * reader's fill or what an eviction leaves for [StateViewCaches.FILL_TTL] at most. Commits that reach [StateViewSink]
 * at or past [StateViewSink.LATE] evict the key rather than writing an older state over an expired fill (#10621). A deleted
 * aggregate is a tombstone at its version ([SuspendingVersionedCache.invalidateIfNewer]), which reads as absent and
 * which no older state undoes. A reader's fill in flight holds the key's lease, which the write takes over: the fill
 * is refused.
 *
 * Each write lives for [ttl], the tombstone too: the cache's own lifetime is that of a reader's fill
 * ([StateViewCaches.FILL_TTL]).
 */
class StateViewWriter<V : Any> internal constructor(
    private val cache: SuspendingVersionedCache<StateKey, JsonNode>,
    private val codec: StateViewCodec<V>,
    private val ttl: Duration,
    /** The marks of the commits these writes come from. */
    internal val marks: StateViewMarks,
) {
    /** Writes [view] under [key] at [version]: true when written, false when the cache holds that version or a later. */
    suspend fun write(key: StateKey, view: V, version: Int): Boolean = writeRaw(key, codec.treeOf(view), version)

    /**
     * Writes the already-masked JSON [state] directly under [key] at [version] without round-tripping through [V]:
     * true when written, false when the cache holds that version or a later.
     */
    internal suspend fun writeRaw(key: StateKey, state: JsonNode, version: Int): Boolean =
        cache.putIfNewer(key, state, version.toLong(), ttl) == VersionedPut.Written

    /** Writes the tombstone of [key], deleted at [version]: true when written, false when the cache holds a later one. */
    suspend fun delete(key: StateKey, version: Int): Boolean =
        cache.invalidateIfNewer(key, version.toLong(), ttl) == VersionedPut.Written

    /**
     * Evicts [key]: it reads as a miss, which the owner's read fills, and the cache keeps its version for as long as a
     * fill lives ([StateViewCaches.FILL_TTL]), so no older state is written over it meanwhile
     * ([SuspendingVersionedCache.evict]). A commit delivered again after that is followed by the one evicted here, which
     * evicts again.
     */
    internal suspend fun evict(key: StateKey) = cache.evict(key)

    override fun toString(): String = "StateViewWriter(${cache.name})"
}
