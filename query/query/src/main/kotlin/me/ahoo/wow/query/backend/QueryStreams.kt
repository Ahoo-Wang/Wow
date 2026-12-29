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

@file:JvmName("QueryStreams")

package me.ahoo.wow.query.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.cursorUniqueKey
import tools.jackson.databind.node.ObjectNode

/**
 * One record of a resumable stream and its [position]: the cursor token of the record's place in the
 * stream's effective sort, the same kind of token a `cursor` query's `nextCursor` is (the record's value of each field of
 * that sort, readable by whoever holds it, with the model and sort's fingerprint). A stream resumed after [position] continues strictly
 * after this record.
 */
@WowSpi
class PositionedRecord(val record: ObjectNode, val position: String) {
    // The cursor token's length alone: the token encodes the record's sort values (#8124).
    override fun toString(): String = "PositionedRecord(positionLength=${position.length})"
}

/**
 * The records of [query] as a resumable stream: keyset pages of [CursorQuery.size] records (admitted, never `null`), each its
 * own [QueryBackend.page] call within the admitted timeout, one after the other from after the query's cursor token,
 * until no row follows or [limit] records were emitted (`null`: no limit). Each record carries the token of its
 * position. Each page asks for one row more, the look-ahead that says whether another follows; it is never emitted.
 *
 * Two records of a page, the look-ahead among them, that share a position fail the stream with a
 * [QueryExecutionException][me.ahoo.wow.query.error.QueryExecutionException] before any record of that page is emitted:
 * the page after them would skip one ([keysetRows]).
 *
 * A backend under a bulkhead takes a permit for each page and gives it back before the page's records are emitted, so
 * a stream holds no permit while its consumer reads, and a lowered limit applies to it from its next page. Pages are
 * read one after the other, not in one snapshot: a record written between two pages is seen when it sorts after the
 * last position read, and a record that moves across that position may be seen twice or not at all, as with `cursor`
 * queries.
 */
@WowSpi
fun QueryBackend.chunks(query: AdmittedQuery<CursorQuery>, limit: Int? = null): Flow<PositionedRecord> {
    require(limit == null || limit >= 1) { "limit must be at least 1." }
    return flow {
        val cursor = query.query
        val sort = cursor.sort.map { Sort(query.field(it.field).logicalField, it.direction) }
        val tokens = CursorTokens.of(ref, query.schema, sort, cursorPositions)
        var after = cursor.cursor?.let(tokens::decode)
        val chunkSize = cursor.admittedSize()
        var remaining = limit ?: 0
        while (true) {
            val size = if (limit == null) chunkSize else minOf(chunkSize, remaining)
            val page = keysetRows(query, after, size)
            page.rows.forEachIndexed { index, row ->
                emit(PositionedRecord(row.requireStandardRecord(), tokens.encode(page.positions[index])))
            }
            if (limit != null) remaining -= page.rows.size
            if (!page.more || limit != null && remaining == 0) return@flow
            after = page.positions[page.rows.lastIndex]
        }
    }
}

/**
 * Whether a list sorted by [sort] streams as keyset chunks: the storage pages by keyset, and the sort
 * with the model's unique key appended orders a cursor (every field cursor-sortable, none twice, at most
 * [Sort.MAX_FIELDS]). A field the schema does not know counts as cursor-sortable, so admission rejects it as it
 * rejects it in a list. A sort that cannot order a cursor (a protected, nested or array-valued field, whose position
 * a token would expose or cannot hold) streams without positions, and its `end` events are not resumable.
 */
internal fun QueryModelSchema.streamsByKeyset(sort: List<Sort>): Boolean {
    if (storage.paging.keyset == SupportMode.NONE) return false
    val uniqueKey = try {
        cursorUniqueKey()
    } catch (_: QuerySchemaValidationException) {
        return false
    }
    val effective = sort.map { it.copy(field = definition.canonical(it.field)) }.withUniqueSort(uniqueKey)
    if (effective.size > Sort.MAX_FIELDS || effective.distinctBy { it.field }.size != effective.size) return false
    return effective.all { field(it.field)?.effective?.cursorSortable ?: true }
}
