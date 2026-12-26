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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import me.ahoo.wow.spi.json.WowJson
import java.io.OutputStream

/**
 * Byte-bounded `_bulk` batching for Elasticsearch (#10754): measures each operation's UTF-8 serialized JSON size
 * without allocating a byte array, and splits large batches into chunks that stay safely below Elasticsearch's default
 * 100 MB `http.max_content_length`.
 */
internal object ElasticsearchBulk {
    /**
     * Target UTF-8 byte ceiling of one `_bulk` request: 16 MiB, matching ClickHouse's sink batch byte ceiling and
     * staying safely below Elasticsearch's default 100 MB `http.max_content_length`.
     */
    const val DEFAULT_MAX_BYTES: Int = 16 * 1024 * 1024

    /**
     * Conservative fixed byte allowance for a `_bulk` item's NDJSON action line (operation kind, optional `_index` key,
     * `_id` key, optional `if_seq_no` and `if_primary_term`, braces, quotes, and both trailing newlines), excluding the
     * JSON-encoded `_index`, `_id`, and document body themselves.
     */
    internal const val ACTION_OVERHEAD: Long = 128L

    /**
     * Conservative UTF-8 byte size of one `_bulk` NDJSON entry for [document], optional [id], and optional [index],
     * measured directly via [WowJson.mapper] into a zero-copy counting stream without allocating a byte array.
     */
    fun entryBytes(document: Any?, id: String? = null, index: String? = null): Long {
        val counter = CountingOutputStream()
        if (index != null) {
            WowJson.mapper.writeValue(counter, index)
        }
        if (id != null) {
            WowJson.mapper.writeValue(counter, id)
        }
        if (document != null) {
            WowJson.mapper.writeValue(counter, document)
        }
        return ACTION_OVERHEAD + counter.count
    }

    /** Conservative UTF-8 byte size of one [BulkOperation] NDJSON entry. */
    fun operationBytes(operation: BulkOperation): Long = when {
        operation.isCreate -> operation.create<Any>().let { entryBytes(it.document(), it.id()) }
        operation.isIndex -> operation.index<Any>().let { entryBytes(it.document(), it.id()) }
        operation.isUpdate -> operation.update<Any, Any>().let { entryBytes(it.action()?.doc(), it.id()) }
        operation.isDelete -> entryBytes(null, operation.delete().id())
        else -> ACTION_OVERHEAD
    }

    /**
     * Splits [items] into non-empty chunks whose combined byte size ([sizeOf]) does not exceed [maxBulkBytes].
     *
     * Buffered items are flushed before any item that would push the current chunk over [maxBulkBytes]. A single item
     * larger than [maxBulkBytes] flushes any buffered items first and runs alone in a one-item chunk so an individually
     * oversized document can be rejected on its own without blocking the rest of the batch.
     *
     * When [items] is empty, [action] is not invoked. When [items] has a single element, [action] is invoked directly
     * without measuring its size.
     */
    suspend fun <T> forEachBatch(
        items: List<T>,
        maxBulkBytes: Int = DEFAULT_MAX_BYTES,
        sizeOf: (T) -> Long,
        action: suspend (List<T>) -> Unit,
    ) {
        require(maxBulkBytes >= 1) { "maxBulkBytes must be at least 1, was $maxBulkBytes." }
        if (items.isEmpty()) return
        if (items.size == 1) {
            action(items)
            return
        }
        val limit = maxBulkBytes.toLong()
        var chunk = ArrayList<T>()
        var chunkBytes = 0L
        for (item in items) {
            val itemBytes = sizeOf(item)
            if (chunk.isNotEmpty() && chunkBytes + itemBytes > limit) {
                action(chunk)
                chunk = ArrayList()
                chunkBytes = 0L
            }
            chunk.add(item)
            chunkBytes += itemBytes
        }
        if (chunk.isNotEmpty()) {
            action(chunk)
        }
    }

    /** Zero-allocation [OutputStream] that counts written bytes. */
    private class CountingOutputStream : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
        }
    }
}
