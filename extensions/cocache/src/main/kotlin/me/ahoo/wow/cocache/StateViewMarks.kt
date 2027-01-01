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
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.core.CacheAdmin
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.sink.CommitMark
import tools.jackson.databind.JsonNode
import java.time.Duration

/** The key of the mark of a log [partition] in a state view cache. */
internal data class MarkKey(val partition: Int) : MetadataKey {
    override val text: String get() = "commit:$partition"
    override val role: String get() = "names the last commit written to it"
}

/**
 * The commits the owner's writes name in a type's shared cache (#10449): for each partition of the log, the last one
 * written there, as `{"ref","version","appendId","commandId"}` at the commit's sequence in the partition. `appendId` is
 * what the log is asked for ([me.ahoo.wow.spi.log.EventStreamRecord.appendId]); `commandId` names the commit to an
 * operator.
 *
 * - **It never goes back**: CoCache writes a mark only over one of an earlier sequence, atomically.
 * - **It has no end**, though a Redis short of memory may evict it before a state it stands for. One that lived as long
 *   as the states would expire before its state, since the mark is written first.
 * - **It lies under the type's key prefix**, in the cache of the states itself, so clearing the type clears it too.
 *
 * Beside them lies what the owners that write the cache now declare sensitive ([hasForeignSensitivity]).
 */
internal class StateViewMarks(
    cache: SuspendingVersionedCache<MetadataKey, JsonNode>,
    private val admin: CacheAdmin,
) {
    private val entries = MetadataEntries(cache, admin)
    private val sensitivities = StateViewSensitivities(entries)

    /** What clears the type, in Redis and in the nodes that read it; and what keeps two logs apart on one Redis. */
    val remedy: String
        get() = "After a restore, $clearing. Where another deployment with a log of its own writes under the same " +
            "keys, give each deployment and its readers a cocache.key-prefix of its own."

    /** What clears the type: its keys in Redis, then what the nodes that read it hold of them. */
    private val clearing: String
        get() = "delete the keys ${admin.keyspace.storagePrefix}* in Redis, then clear the local copies on every " +
            "node that reads the cache: restart it, or call DELETE /actuator/cocache/${admin.name} on it"

    /** Names [mark] as the last commit of its partition, unless a later one is named. */
    suspend fun put(mark: CommitMark) {
        entries.put(MarkKey(mark.position.partition), treeOf(mark), mark.position.sequence, NO_END)
    }

    /**
     * The mark of [partition], null when it has none: never because the shared cache cannot be reached, or because it
     * holds one this version does not read, such as one without its `appendId`.
     */
    suspend fun of(partition: Int): CommitMark? {
        val key = MarkKey(partition)
        val held = entries.held(key) ?: return null
        return markOf(key, held) ?: throw entries.unavailable(key, "read", "$UNKNOWN_FORM; $clearing")
    }

    /**
     * Announces that an owner whose states have the sensitivity fingerprint [own] writes the cache at [now], and answers
     * whether one of another fingerprint does, or cannot be told not to ([StateViewSensitivities.hasForeign]).
     */
    suspend fun hasForeignSensitivity(own: String, now: Long): Boolean = sensitivities.hasForeign(own, now)

    override fun toString(): String = "StateViewMarks(${admin.name})"

    companion object {
        /** CoCache's longest lifetime, a hundred years: its writes at a version take no lifetime without an end. */
        private val NO_END: Duration = Duration.ofDays(36_500)

        /** Why a mark is not read: every one this version writes names its append. */
        private const val UNKNOWN_FORM =
            "this version does not know its form, which names the appendId of its commit as a text"

        fun treeOf(mark: CommitMark): JsonNode = WowJson.mapper.createObjectNode()
            .put("ref", mark.ref.toString())
            .put("version", mark.version)
            .put("appendId", mark.appendId)
            .put("commandId", mark.commandId)

        /** The mark [held] is; null when it is none this version reads. */
        fun markOf(key: MarkKey, held: Versioned<JsonNode>): CommitMark? {
            val tree = held.value
            val ref = tree.path("ref").asString("").let(AggregateRef::parse) ?: return null
            val version = tree.path("version").takeIf { it.isInt } ?: return null
            val appendId = tree.path("appendId").takeIf { it.isString && it.stringValue().isNotBlank() } ?: return null
            val commandId = tree.path("commandId").takeIf { it.isString } ?: return null
            return CommitMark(
                ref,
                version.intValue(),
                appendId.stringValue(),
                LogPosition(key.partition, held.version),
                commandId.stringValue(),
            )
        }
    }
}
