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

package me.ahoo.wow.elasticsearch.snapshot

import co.elastic.clients.elasticsearch._types.Refresh
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable

/**
 * Snapshot table registry operations (`table`, `claim`, `renew`, `markBackfilled`, `mark`) over
 * [ElasticsearchNames.snapshotTables], guarded by optimistic concurrency ([ElasticsearchGuardedDocuments]).
 */
internal class ElasticsearchSnapshotRegistry(
    private val names: ElasticsearchNames,
    private val context: String,
    private val store: String,
    private val indexes: ElasticsearchSnapshotIndexes,
    private val documents: ElasticsearchGuardedDocuments,
) {
    suspend fun table(type: AggregateType): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        val stored = documents.read(index, id) ?: return null
        val table = ElasticsearchSnapshotTables.tableOf(stored.source, id, index, store)
        // A record says removed whatever is behind the alias now: an index put back is not served.
        if (table.removed) {
            indexes.removed(type.name)
            return table
        }
        // Renewed, by this node or another: served again.
        indexes.served(type.name)
        // Its index is made sure of once it has a record: one found missing records it removed.
        val asked = !indexes.ensured(type.name)
        if (indexes.of(type.name) == null) return table.copyWith(removed = true)
        // The alias asked, a removal mark that lost to a renewal meanwhile leaves the renewed record: read again.
        return if (asked) table(type) else table
    }

    suspend fun claim(type: AggregateType, revision: Int, fill: SnapshotFill, lower: Boolean): SnapshotTable {
        require(type.context == context) { "$type is not in context $context." }
        require(revision >= 1) { "A state revision starts at 1." }
        // The index before the record: an index missing under a record was removed, not yet created.
        indexes.of(type.name)
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            when {
                stored == null -> {
                    val created = SnapshotTable(revision, rebuilding = revision != 1, backfilled = false, fill = fill)
                    Decision.Write(ElasticsearchSnapshotTables.document(stored, created), true)
                }
                else -> {
                    val claimed = ElasticsearchSnapshotTables.tableOf(stored.source, id, index, store)
                    val changes = if (lower) claimed.revision != revision else claimed.revision < revision
                    if (changes) {
                        val raised = claimed.copyWith(revision = revision, rebuilding = true)
                        Decision.Write(ElasticsearchSnapshotTables.document(stored, raised), true)
                    } else {
                        Decision.Keep(true)
                    }
                }
            }
        }
        return ElasticsearchSnapshotTables.tableOf(checkNotNull(documents.read(index, id)).source, id, index, store)
    }

    suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        val recorded = documents.read(index, id)?.source?.let {
            ElasticsearchSnapshotTables.tableOf(it, id, index, store)
        } ?: return null
        if (recorded.generation >= generation) {
            return recorded
        }
        // The index before the record, as at a first claim: a reset record never stands over a missing index.
        indexes.make(type.name)
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            val table = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
            if (table == null || table.generation >= generation) {
                Decision.Keep(true)
            } else {
                val renewed = table.copyWith(
                    backfilled = false,
                    fill = SnapshotFill.BACKFILL,
                    removed = false,
                    generation = generation,
                )
                Decision.Write(ElasticsearchSnapshotTables.document(stored, renewed), true)
            }
        }
        indexes.served(type.name)
        return ElasticsearchSnapshotTables.tableOf(checkNotNull(documents.read(index, id)).source, id, index, store)
    }

    suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        var marked: SnapshotTable? = null
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            val claimed = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
            val changed = claimed?.takeIf { it.revision == revision && it.generation == generation }
                ?.copyWith(backfilled = true)
            marked = changed
            when {
                changed == null -> Decision.Keep(false)
                changed == claimed -> Decision.Keep(true)
                else -> Decision.Write(ElasticsearchSnapshotTables.document(stored, changed), true)
            }
        }
        return marked
    }

    suspend fun mark(
        type: AggregateType,
        revision: Int,
        rebuilding: Boolean?,
        backfilled: Boolean?,
    ): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        var marked: SnapshotTable? = null
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            val claimed = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
            if (claimed == null || claimed.revision != revision) {
                marked = null
                Decision.Keep(false)
            } else {
                val changed = claimed.copyWith(
                    rebuilding = rebuilding ?: claimed.rebuilding,
                    backfilled = backfilled ?: claimed.backfilled,
                )
                marked = changed
                if (changed == claimed) {
                    Decision.Keep(true)
                } else {
                    Decision.Write(ElasticsearchSnapshotTables.document(stored, changed), true)
                }
            }
        }
        return marked
    }
}
