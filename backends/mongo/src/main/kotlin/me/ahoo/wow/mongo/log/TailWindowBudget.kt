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

package me.ahoo.wow.mongo.log

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.log.LogEntry
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Per-partition adaptive tail-window sizing, cursor `batchSize` slow-start, and oversized-document alerting for
 * [MongoTailReads] (#11613).
 *
 * Each partition starts with a conservative cold-start cursor `batchSize` (`min(initialCursorBatch, maxWindow)`, 16 by
 * default: ~4.8 MiB wire batch for 300 KiB documents) while keeping the full configured sequence window (`maxWindow`)
 * so cold-start reads across idle heads or sealed blocks need no extra `beyond` probes or extra passes. Combined with
 * mid-window byte-budget trimming ([byteBudget], 4 MiB UTF-8 by default), a cold-start read hitting ~300 KiB documents
 * transfers at most one small wire batch, stops immediately at 4 MiB with zero `getMore`, and shrinks the partition's
 * sequence window and cursor `batchSize` to match (~13 documents).
 *
 * After each window read:
 * - Empty or placeholder-only reads (`entryCount == 0`) widen the sequence window back to `maxWindow` so idle head
 *   polls send zero `beyond` probes and sealed blocks finish in one pass, while preserving the adapted small
 *   `cursorBatch` and decaying maximum document size (`recentMaxBytes`) against the next burst of large documents.
 * - Partial non-cut reads at the head (`!cutByBudget && !reachedEnd`) keep the full sequence window (`maxWindow`)
 *   while still shrinking `cursorBatch` from `recentMaxBytes`.
 * - Full or budget-cut reads size `window` from the average bytes a sequence brought (`byteBudget / avgSequenceBytes`,
 *   shrinking immediately or doubling back toward `maxWindow`): the average entry size where each sequence is an entry,
 *   and less for a filtered tail that passes most of them. They size `cursorBatch` from the decaying maximum entry
 *   size (`byteBudget / recentMaxBytes`), never raising it on a budget cut. On steady small streams `cursorBatch`
 *   ramps `16 -> 32 -> 64 -> 128 -> 256 -> maxWindow` so small-event catch-up returns to one `find` with zero `getMore`.
 *
 * A tail of some aggregates adapts apart from the partition's unfiltered one, and from one of other aggregates (#11619):
 * it transfers other documents, so what the one learns of their size says nothing of the other's.
 *
 * Also emits a rate-limited `WARN` (at most once per collection per [warnRepeat], logging no business values) when an
 * individual event stream document exceeds [largeDocumentBytes] in estimated UTF-8 bytes.
 */
internal class TailWindowBudget(
    private val maxWindow: Int,
    private val context: String,
    val byteBudget: Long = DEFAULT_BYTE_BUDGET,
    private val initialCursorBatch: Int = DEFAULT_INITIAL_CURSOR_BATCH,
    val largeDocumentBytes: Long = DEFAULT_LARGE_DOCUMENT_BYTES,
    private val warnRepeat: Duration = LARGE_DOCUMENT_WARN_REPEAT,
    private val time: TimeSource = TimeSource.Monotonic,
    private val onLargeDocument: (String) -> Unit = { message -> logger.warn { message } },
) {
    init {
        require(maxWindow >= 1) { "The maximum tail window is at least one." }
        require(byteBudget > 0L) { "The tail window byte budget is positive." }
        require(initialCursorBatch >= 1) { "The initial cursor batch size is at least one." }
        require(largeDocumentBytes > 0L) { "The large-document warning threshold is positive." }
        require(!warnRepeat.isNegative()) { "The large-document warning repeat interval is never negative." }
    }

    /** Adapted sequence window limit, wire cursor `batchSize`, and decaying max document size for one partition. */
    internal data class Limits(
        val window: Int,
        val cursorBatch: Int,
        val recentMaxBytes: Long = 0L,
    )

    /** A partition as a tail of [aggregates] reads it. */
    private data class FilteredKey(val partition: Int, val aggregates: Set<String>)

    /** Current adapted limits per partition; bounded by the context's partition count (at most 4,096). */
    private val limits = ConcurrentHashMap<Int, Limits>()

    /**
     * Those of the filtered tails, about [MAX_FILTERED_KEYS] of them at most: past it a new one keeps its cold limits,
     * which the byte budget still bounds, so sets of aggregates made up as a node runs never hold more memory.
     */
    private val filteredLimits = ConcurrentHashMap<FilteredKey, Limits>()

    /** When this log last warned of an oversized stream document in each aggregate log collection. */
    private val largeDocumentWarned = ConcurrentHashMap<String, TimeMark>()

    private val coldLimits: Limits = Limits(
        window = maxWindow,
        cursorBatch = initialCursorBatch.coerceIn(1, maxWindow),
    )

    /** The window and wire cursor `batchSize` of [partition]'s next read by a tail of [aggregates]; of all when empty. */
    fun limitsFor(partition: Int, aggregates: Set<String> = emptySet()): Limits {
        val adapted = if (aggregates.isEmpty()) {
            limits[partition]
        } else {
            filteredLimits[FilteredKey(partition, aggregates)]
        }
        return adapted ?: coldLimits
    }

    /** The sequence window size of [limitsFor]. */
    fun windowFor(partition: Int, aggregates: Set<String> = emptySet()): Int = limitsFor(partition, aggregates).window

    /** The wire cursor `batchSize` of [limitsFor]. */
    fun cursorBatchFor(partition: Int, aggregates: Set<String> = emptySet()): Int =
        limitsFor(partition, aggregates).cursorBatch

    /** How many filtered tails' limits are kept: for the tests. */
    internal val filteredKeys: Int get() = filteredLimits.size

    /** Keeps [adapted] for the next read of [partition] by a tail of [aggregates], and returns it. */
    private fun adapt(partition: Int, aggregates: Set<String>, adapted: Limits): Limits {
        if (aggregates.isEmpty()) {
            limits[partition] = adapted
            return adapted
        }
        val known = filteredLimits.replace(FilteredKey(partition, aggregates), adapted) != null
        if (!known && filteredLimits.size < MAX_FILTERED_KEYS) {
            // A copy of the set: a key must not change under the map.
            filteredLimits[FilteredKey(partition, aggregates.toSet())] = adapted
        }
        return adapted
    }

    /**
     * Records a completed window read of [partition] by a tail of [aggregates] holding [entryCount] stream entries
     * totaling [totalBytes] estimated UTF-8 bytes (with largest entry [maxEntryBytes]), returning the updated limits
     * for that tail's next read. Streams read by position alone are not counted among them, but the read went through
     * them: [sequencesCovered] counts every sequence it did, at least its entries, and sizes the window, a number of
     * sequences. The cursor batch, a number of entries, stays sized by the largest entry whatever they are spread over.
     */
    fun record(
        partition: Int,
        entryCount: Int,
        totalBytes: Long,
        maxEntryBytes: Long = if (entryCount > 0) (totalBytes / entryCount).coerceAtLeast(1L) else 0L,
        cutByBudget: Boolean = false,
        reachedEnd: Boolean = true,
        aggregates: Set<String> = emptySet(),
        sequencesCovered: Long = entryCount.toLong(),
    ): Limits {
        val current = limitsFor(partition, aggregates)
        if (entryCount <= 0) {
            if (current.window < maxWindow) {
                return adapt(partition, aggregates, current.copy(window = maxWindow))
            }
            return current
        }
        val avgEntryBytes = (totalBytes / entryCount).coerceAtLeast(1L)
        val avgSequenceBytes = (totalBytes / sequencesCovered.coerceAtLeast(entryCount.toLong())).coerceAtLeast(1L)
        val peakBytes = maxEntryBytes.coerceAtLeast(avgEntryBytes)
        val nextRecentMax = if (peakBytes >= current.recentMaxBytes) {
            peakBytes
        } else {
            maxOf(peakBytes, current.recentMaxBytes / 2L)
        }
        val targetWindow = (byteBudget / avgSequenceBytes).coerceIn(1L, maxWindow.toLong()).toInt()
        val nextWindow = when {
            !cutByBudget && !reachedEnd -> maxWindow
            targetWindow < current.window -> targetWindow
            else -> minOf((current.window.toLong() * 2L).coerceAtMost(maxWindow.toLong()).toInt(), targetWindow)
        }
        val targetCursor = (byteBudget / nextRecentMax).coerceIn(1L, maxWindow.toLong()).toInt()
            .coerceAtMost(minOf(nextWindow, targetWindow))
        val nextCursor = when {
            cutByBudget -> minOf(current.cursorBatch, targetCursor)
            targetCursor < current.cursorBatch -> targetCursor
            else -> minOf((current.cursorBatch.toLong() * 2L).coerceAtMost(maxWindow.toLong()).toInt(), targetCursor)
        }
        return adapt(partition, aggregates, Limits(nextWindow, nextCursor, nextRecentMax))
    }

    /**
     * Warns at most once per [warnRepeat] per [collectionName] when an individual stream document exceeds
     * [largeDocumentBytes], naming only structural metadata (never business values).
     */
    fun checkLargeDocument(
        collectionName: String,
        partition: Int,
        sequence: Long,
        eventCount: Int,
        estimatedBytes: Long,
    ) {
        if (estimatedBytes <= largeDocumentBytes) {
            return
        }
        var shouldWarn = false
        largeDocumentWarned.compute(collectionName) { _, last ->
            if (last == null || last.elapsedNow() >= warnRepeat) {
                shouldWarn = true
                time.markNow()
            } else {
                last
            }
        }
        if (shouldWarn) {
            onLargeDocument(
                "A stream document in log collection $collectionName of $context (partition $partition, " +
                    "sequence $sequence, $eventCount events) is approximately $estimatedBytes bytes, exceeding the " +
                    "$largeDocumentBytes-byte large-document warning threshold; tail windows adapt to stay within " +
                    "the $byteBudget-byte budget.",
            )
        }
    }

    internal companion object {
        /** Target decoded UTF-8 byte budget per tail window across all collections (4 MiB). */
        const val DEFAULT_BYTE_BUDGET: Long = 4L * 1024 * 1024

        /** Cold-start cursor `batchSize` before a partition observes event sizes (~4.8 MiB for 300 KiB docs). */
        const val DEFAULT_INITIAL_CURSOR_BATCH: Int = 16

        /** Individual stream document threshold above which a rate-limited WARN is emitted (256 KiB). */
        const val DEFAULT_LARGE_DOCUMENT_BYTES: Long = 256L * 1024

        /** The most filtered tails whose limits are kept: two a partition at the most partitions a log has. */
        const val MAX_FILTERED_KEYS: Int = 8_192

        /** How often a log warns again of oversized stream documents in one collection. */
        val LARGE_DOCUMENT_WARN_REPEAT: Duration = 1.minutes

        /** Fixed metadata/framing overhead estimate per stream document. */
        private const val ENTRY_BASE_BYTES: Long = 512L

        /** Fixed metadata/framing overhead estimate per event within a stream document. */
        private const val EVENT_BASE_BYTES: Long = 64L

        /** Scalar access-attribute byte estimate (numbers, booleans, or nulls). */
        private const val ACCESS_SCALAR_BYTES: Long = 8L

        /** Upper code-point boundary for 1-byte UTF-8 characters. */
        private const val UTF8_ONE_BYTE_LIMIT: Int = 0x80

        /** Upper code-point boundary for 2-byte UTF-8 characters. */
        private const val UTF8_TWO_BYTE_LIMIT: Int = 0x800

        /**
         * Fast, allocation-free UTF-8 byte estimate of [entry] from its decoded fields (events, transport, headers,
         * key changes, and access attributes), used to bound tail-window memory and detect oversized event streams
         * without re-encoding BSON.
         */
        fun estimatedEntryBytes(entry: LogEntry): Long {
            val stream = entry.stream
            var bytes = ENTRY_BASE_BYTES
            for (event in stream.events) {
                bytes += EVENT_BASE_BYTES + utf8Bytes(event.name) + utf8Bytes(event.body)
            }
            entry.transport?.let { bytes += it.size }
            for ((key, value) in stream.headers) {
                bytes += utf8Bytes(key) + utf8Bytes(value)
            }
            stream.keyChanges?.let { bytes += utf8Bytes(it.text) }
            stream.access?.let { access ->
                for ((key, value) in access) {
                    bytes += utf8Bytes(key) + accessValueBytes(value)
                }
            }
            return bytes
        }

        /** Allocation-free UTF-8 encoded byte length of [text]. */
        fun utf8Bytes(text: String): Long {
            var bytes = 0L
            var index = 0
            val length = text.length
            while (index < length) {
                val ch = text[index]
                val code = ch.code
                when {
                    code < UTF8_ONE_BYTE_LIMIT -> bytes += 1L
                    code < UTF8_TWO_BYTE_LIMIT -> bytes += 2L
                    Character.isHighSurrogate(ch) &&
                        index + 1 < length &&
                        Character.isLowSurrogate(text[index + 1]) -> {
                        bytes += 4L
                        index++
                    }
                    else -> bytes += 3L
                }
                index++
            }
            return bytes
        }

        private fun accessValueBytes(value: Any?): Long = when (value) {
            null -> ACCESS_SCALAR_BYTES
            is String -> utf8Bytes(value)
            is Collection<*> -> {
                var total = 0L
                for (item in value) {
                    total += accessValueBytes(item)
                }
                total
            }
            is Map<*, *> -> {
                var total = 0L
                for ((k, v) in value) {
                    total += accessValueBytes(k) + accessValueBytes(v)
                }
                total
            }
            else -> ACCESS_SCALAR_BYTES
        }
    }
}

private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)
