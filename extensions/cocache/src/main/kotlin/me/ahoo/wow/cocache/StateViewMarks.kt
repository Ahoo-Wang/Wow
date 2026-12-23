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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.core.CacheAdmin
import me.ahoo.cocache.core.KeyInspection.RemoteState
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.sink.CommitMark
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * The key of the mark of a log [partition] in a state view cache, stored as [text]. A state's key holds exactly one
 * `/`, between its tenant and its id, whose own are escaped ([StateViewCaches.textOf]), and this one none, so no
 * aggregate's key is a mark's.
 */
internal data class MarkKey(val partition: Int) {
    val text: String get() = "commit:$partition"
}

/**
 * The commits the owner's writes name in a type's shared cache (#10449): for each partition of the log, the last one
 * written there, as `{"ref","version","commitTime","commandId"}` at the commit's sequence in the partition.
 *
 * - **It never goes back**: CoCache writes a mark only over one of an earlier sequence, atomically.
 * - **It outlives every state it stands for**: it has no end. One that lived as long as the states would end before a
 *   state a replay writes of an earlier commit, whose own mark is refused as the older one.
 * - **It lies under the type's key prefix**, in the cache of the states itself, so clearing the type clears it too.
 */
internal class StateViewMarks(
    private val cache: SuspendingVersionedCache<MarkKey, JsonNode>,
    private val admin: CacheAdmin,
) {
    /** What clears the type, in Redis and in the nodes that read it; and what keeps two logs apart on one Redis. */
    val remedy: String
        get() = "After a restore, delete the keys ${admin.keyspace.storagePrefix}* in Redis, then clear the local " +
            "copies on every node that reads the cache: restart it, or call DELETE /actuator/cocache/${admin.name} " +
            "on it. Where another deployment with a log of its own writes under the same keys, give each deployment " +
            "and its readers a cocache.key-prefix of its own."

    /** Names [mark] as the last commit of its partition, unless a later one is named. */
    suspend fun put(mark: CommitMark) {
        cache.putIfNewer(MarkKey(mark.position.partition), treeOf(mark), mark.position.sequence, NO_END)
    }

    /** The marks of [partitions], those that have one, as the shared cache holds them. */
    suspend fun of(partitions: Collection<Int>): Map<Int, CommitMark> =
        coroutineScope { partitions.map { partition -> async { markOf(MarkKey(partition)) } }.awaitAll() }
            .filterNotNull().associateBy { it.position.partition }

    /**
     * The mark under [key]. Whether there is one is asked of the shared cache itself, never of a read through the
     * cache: that one takes a shared cache it cannot reach for one that holds nothing, and asks the loader.
     */
    private suspend fun markOf(key: MarkKey): CommitMark? {
        val held = withContext(Dispatchers.IO) { admin.inspect(key.text) }.remote
        return when (held.state) {
            RemoteState.VALUE -> markOf(key, read(key)) ?: throw unreadable(key, "this version does not know its form")
            RemoteState.MISS, RemoteState.ABSENT, RemoteState.LEASED -> null
            else -> throw unreadable(key, held.error)
        }
    }

    /** What the cache holds under [key], which it held a moment ago. */
    private suspend fun read(key: MarkKey): Versioned<JsonNode> = try {
        cache.getVersioned(key) ?: throw unreadable(key, "it is gone")
    } catch (failed: CacheReadException) {
        throw unreadable(key, failed.message, failed)
    }

    override fun toString(): String = "StateViewMarks(${admin.name})"

    private fun unreadable(key: MarkKey, reason: String?, cause: Throwable? = null) = StorageUnavailableException(
        "The entry ${key.text} of the cache ${admin.name}, which names the last commit written to it, cannot be " +
            "read: $reason.",
        cause,
    )

    companion object {
        /** CoCache's longest lifetime, a hundred years: its writes at a version take no lifetime without an end. */
        private val NO_END: Duration = Duration.ofDays(36_500)

        fun treeOf(mark: CommitMark): JsonNode = WowJson.mapper.createObjectNode()
            .put("ref", mark.ref.toString())
            .put("version", mark.version)
            .put("commitTime", mark.commitTime)
            .put("commandId", mark.commandId)

        /** The mark [held] is; null when it is none this version reads. */
        fun markOf(key: MarkKey, held: Versioned<JsonNode>): CommitMark? {
            val tree = held.value
            val ref = tree.path("ref").asString("").let(AggregateRef::parse) ?: return null
            val version = tree.path("version").takeIf { it.isInt } ?: return null
            val commitTime = tree.path("commitTime").takeIf { it.isIntegralNumber } ?: return null
            val commandId = tree.path("commandId").takeIf { it.isString } ?: return null
            return CommitMark(
                ref,
                version.intValue(),
                commitTime.longValue(),
                commandId.stringValue(),
                LogPosition(key.partition, held.version),
            )
        }
    }
}
