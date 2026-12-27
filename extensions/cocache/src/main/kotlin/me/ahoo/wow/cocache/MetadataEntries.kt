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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.VersionedPut
import me.ahoo.cocache.core.CacheAdmin
import me.ahoo.cocache.core.KeyInspection.RemoteState
import me.ahoo.wow.spi.StorageUnavailableException
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * The key of an entry a state view cache holds beside the states, stored as [text]. A state's key holds exactly one
 * `/`, between its tenant and its id, whose own are escaped ([StateViewCaches.textOf]), and this one none, so no
 * aggregate's key is one of these.
 */
internal sealed interface MetadataKey {
    val text: String

    /** What the entry is for, as a failure to use it says. */
    val role: String
}

/** The entries of [cache] kept beside its states, by their [MetadataKey]; [admin] asks the shared cache itself. */
internal class MetadataEntries(
    private val cache: SuspendingVersionedCache<MetadataKey, JsonNode>,
    private val admin: CacheAdmin,
) {
    /**
     * What is held under [key], null when nothing is. Whether something is, is asked of the shared cache itself, never
     * of a read through the cache: that one takes a shared cache it cannot reach for one that holds nothing, and asks
     * the loader. What it holds is read through the cache, whose local copy may lag another node's write by a moment.
     */
    suspend fun held(key: MetadataKey): Versioned<JsonNode>? {
        val held = withContext(Dispatchers.IO) { admin.inspect(key.text) }.remote
        return when (held.state) {
            RemoteState.VALUE -> read(key)
            RemoteState.MISS, RemoteState.ABSENT, RemoteState.LEASED -> null
            else -> throw unavailable(key, "read", held.error)
        }
    }

    /** What the cache holds under [key], which it held a moment ago. */
    private suspend fun read(key: MetadataKey): Versioned<JsonNode> = try {
        cache.getVersioned(key) ?: throw unavailable(key, "read", "it is gone")
    } catch (failed: CacheReadException) {
        throw unavailable(key, "read", failed.message, failed)
    }

    /** Writes [value] under [key] for [ttl], over an earlier version than [version] alone: whether it was written. */
    suspend fun put(key: MetadataKey, value: JsonNode, version: Long, ttl: Duration): Boolean =
        cache.putIfNewer(key, value, version, ttl) == VersionedPut.Written

    /** The failure of an entry that cannot be [used] ("read", "written"), for the subscription to wait out. */
    fun unavailable(key: MetadataKey, used: String, reason: String?, cause: Throwable? = null) =
        StorageUnavailableException(
            "The entry ${key.text} of the cache ${admin.name}, which ${key.role}, cannot be $used: $reason.",
            cause,
        )

    override fun toString(): String = admin.name
}
