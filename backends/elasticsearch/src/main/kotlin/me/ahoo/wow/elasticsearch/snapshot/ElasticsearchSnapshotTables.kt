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

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch.core.GetRequest
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The records of an [ElasticsearchSnapshotStore]'s tables, one document each in the snapshot table index
 * ([me.ahoo.wow.elasticsearch.ElasticsearchNames.snapshotTables]), keyed by the snapshot index: how a [SnapshotTable] is
 * written and read, and the index's mapping.
 */
internal object ElasticsearchSnapshotTables {
    const val TABLE_KIND = "snapshot_table"
    const val TABLE_FORMAT = 1
    private const val REVISION = "revision"
    private const val ACCESS_SCHEMA = "access_schema"
    private const val EPOCH = "epoch"
    private const val REBUILDING = "rebuilding"
    private const val BACKFILLED = "backfilled"
    private const val FILL = "fill"
    private const val REMOVED = "removed"
    private const val GENERATION = "generation"
    private const val MARKS = "marks"

    val TABLE_DEFINITION: String = """
        {
          "mappings": {
            "_meta": { "wow_index": "$TABLE_KIND", "wow_format": $TABLE_FORMAT },
            "dynamic": false,
            "properties": {
              "$REVISION": { "type": "integer" },
              "$ACCESS_SCHEMA": { "type": "keyword" },
              "$EPOCH": { "type": "integer" },
              "$REBUILDING": { "type": "boolean" },
              "$BACKFILLED": { "type": "boolean" },
              "$FILL": { "type": "keyword" },
              "$REMOVED": { "type": "boolean" },
              "$GENERATION": { "type": "integer" },
              "$MARKS": { "type": "long" }
            }
          }
        }
    """.trimIndent()

    /**
     * Whether [aggregate]'s table in [context] was removed under its record, read only: its record says so, or it has a
     * record and its index is missing. The record is read first, then the index: a first claim makes the index before
     * it writes the record, so an index still missing once its record was read was removed, not yet to be made by a
     * claim running meanwhile. The queries ask it of every store; the store's own writes and loads ask it, and record
     * what it finds, only where the store manages its structures ([ElasticsearchSnapshotStore.removedUnder]). A
     * registry of another layout is refused before a record is read from it: what it says is not known here.
     */
    suspend fun removedUnder(
        client: ElasticsearchAsyncClient,
        names: ElasticsearchNames,
        context: String,
        aggregate: String,
    ): Boolean {
        val alias = names.snapshots(context, aggregate)
        val indices = ElasticsearchIndices(client)
        if (!indices.checkExistingLayout(names.snapshotTables, TABLE_KIND, TABLE_FORMAT)) return false
        val request = GetRequest.of { it.index(names.snapshotTables).id(alias).realtime(true) }
        val record = try {
            client.get(request, ObjectNode::class.java).awaitElasticsearch()
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) return false
            throw failure
        }
        val source = record.source()?.takeIf { record.found() } ?: return false
        return tableOf(source, alias, names.snapshotTables).removed || !indices.exists(alias)
    }

    /**
     * The table [source] of [index] records for [id], of the store named [store] (null where the caller does not know
     * it): every field this version writes is read strictly as it is stored and refused, naming the record and the
     * field, when missing or of another type (#7956).
     */
    fun tableOf(source: ObjectNode, id: String, index: String, store: String? = null): SnapshotTable {
        val fill = source.requiredString(FILL, id, index, store)
        return SnapshotTable(
            revision = source.requiredInt(REVISION, id, index, store),
            accessSchema = source.requiredString(ACCESS_SCHEMA, id, index, store),
            epoch = source.requiredInt(EPOCH, id, index, store),
            rebuilding = source.requiredBoolean(REBUILDING, id, index, store),
            backfilled = source.requiredBoolean(BACKFILLED, id, index, store),
            fill = checkNotNull(WireNames.entryOf<SnapshotFill>(fill)) {
                // By its wire name; no case is added within 10.x (SnapshotFill), so one this version does not know is
                // refused, naming it.
                "${subject(id, index, store)} holds the fill $fill, which is not one this version of Wow reads."
            },
            removed = source.requiredBoolean(REMOVED, id, index, store),
            generation = source.requiredInt(GENERATION, id, index, store),
            marks = source.requiredLong(MARKS, id, index, store),
        )
    }

    private fun ObjectNode.requiredInt(field: String, id: String, index: String, store: String?): Int {
        val node = get(field)
        if (node == null || node.isNull || node.isMissingNode) {
            throw IllegalStateException(unreadable(this, field, "Int", id, index, store, "has no"))
        }
        if (!node.isIntegralNumber || !node.canConvertToInt()) {
            throw IllegalStateException(unreadable(this, field, "Int", id, index, store, "holds another"))
        }
        return node.intValue()
    }

    private fun ObjectNode.requiredLong(field: String, id: String, index: String, store: String?): Long {
        val node = get(field)
        if (node == null || node.isNull || node.isMissingNode) {
            throw IllegalStateException(unreadable(this, field, "Long", id, index, store, "has no"))
        }
        if (!node.isIntegralNumber || !node.canConvertToLong()) {
            throw IllegalStateException(unreadable(this, field, "Long", id, index, store, "holds another"))
        }
        return node.longValue()
    }

    private fun ObjectNode.requiredBoolean(field: String, id: String, index: String, store: String?): Boolean {
        val node = get(field)
        if (node == null || node.isNull || node.isMissingNode) {
            throw IllegalStateException(unreadable(this, field, "Boolean", id, index, store, "has no"))
        }
        if (!node.isBoolean) {
            throw IllegalStateException(unreadable(this, field, "Boolean", id, index, store, "holds another"))
        }
        return node.booleanValue()
    }

    private fun ObjectNode.requiredString(field: String, id: String, index: String, store: String?): String {
        val node = get(field)
        if (node == null || node.isNull || node.isMissingNode) {
            throw IllegalStateException(unreadable(this, field, "String", id, index, store, "has no"))
        }
        if (!node.isString) {
            throw IllegalStateException(unreadable(this, field, "String", id, index, store, "holds another"))
        }
        return node.stringValue()
    }

    private fun unreadable(
        source: ObjectNode,
        field: String,
        type: String,
        id: String,
        index: String,
        store: String?,
        has: String,
    ): String = "${subject(id, index, store)} $has $field of the type this version of Wow writes ($type): it " +
        "holds $source, not a record this version wrote."

    private fun subject(id: String, index: String, store: String?): String =
        "The record [$id] in [$index]" + (store?.let { " of the store $it" } ?: "")

    /**
     * The record to write for [table] in place of [stored], the record as read (null when there is none): [stored]'s
     * source with [table]'s fields written over it. A field this version does not know, one a later version added, is
     * so kept, as PostgreSQL and MongoDB keep a column or a field their writes do not name; the write is guarded by the
     * read [stored] comes from, so what it keeps is the record as it stands.
     */
    fun document(stored: Stored?, table: SnapshotTable): ObjectNode =
        (stored?.source?.deepCopy() ?: JsonNodeFactory.instance.objectNode()).setAll(fieldsOf(table))

    private fun fieldsOf(table: SnapshotTable): ObjectNode = JsonNodeFactory.instance.objectNode()
        .put(REVISION, table.revision)
        .put(ACCESS_SCHEMA, table.accessSchema)
        .put(EPOCH, table.epoch)
        .put(REBUILDING, table.rebuilding)
        .put(BACKFILLED, table.backfilled)
        .put(FILL, WireNames.of(table.fill))
        .put(REMOVED, table.removed)
        .put(GENERATION, table.generation)
        .put(MARKS, table.marks)
}
