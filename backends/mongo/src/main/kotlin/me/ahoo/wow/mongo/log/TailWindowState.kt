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

import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.spi.log.LogEntry
import org.bson.Document
import java.util.TreeMap

/**
 * Mutable accumulator for one tail window read across collections, supporting mid-window high-end trimming when
 * retained bytes reach [TailWindowBudget.byteBudget] (#11613).
 */
internal class TailWindowState(
    val partition: Int,
    val last: Long,
    initialEnd: Long,
    private val cursorBatch: Int,
) {
    var end: Long = initialEnd
        private set
    var positions: MongoWindow = MongoWindow(partition, last, initialEnd, cursorBatch)
        private set
    val entries = HashMap<Long, LogEntry>()
    val entrySizes = TreeMap<Long, Long>()
    val gaps = HashMap<Long, Long>()
    val sealed = HashSet<Long>()

    /** The sequences of the streams of aggregates not asked for, read by position alone (#11619). */
    val skipped = HashSet<Long>()
    var windowBytes: Long = 0L
        private set
    var maxEntryBytes: Long = 0L
        private set
    var cutByBudget: Boolean = false
        private set

    /** Whether a stream was found at each sequence of the window, so that no other collection holds any more of it. */
    val filled: Boolean get() = entries.size + skipped.size >= positions.size

    fun addEntry(sequence: Long, entry: LogEntry, bytes: Long) {
        entries[sequence] = entry
        val previous = entrySizes.put(sequence, bytes) ?: 0L
        windowBytes += bytes - previous
        if (bytes > maxEntryBytes) {
            maxEntryBytes = bytes
        }
    }

    /**
     * When [windowBytes] reaches [byteBudget], drops highest-sequence entries only while the remaining prefix still
     * reaches [byteBudget], then narrows [end] to the highest retained entry so earlier-collection large entries are
     * preserved for lower-sequence streams from later collections rather than discarded and refetched.
     */
    fun trimToBudget(byteBudget: Long) {
        if (windowBytes < byteBudget) return
        cutByBudget = true
        var trimmed = false
        while (entrySizes.size > 1) {
            val highest = entrySizes.lastEntry()
            if (windowBytes - highest.value < byteBudget) break
            entrySizes.remove(highest.key)
            entries.remove(highest.key)
            windowBytes -= highest.value
            trimmed = true
        }
        if (trimmed) {
            maxEntryBytes = entrySizes.values.maxOrNull() ?: 0L
        }
        val cutEnd = entrySizes.lastKey()
        if (cutEnd < end) {
            end = cutEnd
            positions = MongoWindow(partition, last, cutEnd, cursorBatch)
            gaps.keys.removeIf { it > cutEnd }
            sealed.removeIf { it > cutEnd }
            skipped.removeIf { it > cutEnd }
        }
    }
}

/**
 * Sorts [document], read by position alone ([POSITION_PROJECTION]), by what lies at its sequence: a stream into
 * [streams], a seal's placeholder into [sealed], any other placeholder into [gaps] (its first sequence to its last).
 */
internal fun sortPosition(
    document: Document,
    streams: MutableSet<Long>,
    gaps: MutableMap<Long, Long>,
    sealed: MutableSet<Long>,
) {
    val sequence = document.getLong(SEQUENCE)
    when {
        document.getString(GAP) == GAP_SEALED -> sealed += sequence
        document.containsKey(GAP) -> gaps.merge(sequence, document.getLong(GAP_TO) ?: sequence, ::maxOf)
        else -> streams += sequence
    }
}

/** Shared result of [MongoTailReads.resolveSealFinality]. */
internal class SealFinality(
    val blocks: List<MongoSequencer.OpenBlock>,
    val notFinal: MutableSet<Long>,
    val finalSealed: Set<Long>,
)

/** Position-only window read result used by [MongoTailReads.readThrough]. */
internal class PositionWindow(
    val blocks: List<MongoSequencer.OpenBlock>,
    val streams: Set<Long>,
    val gaps: Map<Long, Long>,
    val notFinal: Set<Long>,
)

/**
 * What one read of a tail's window found ([MongoTailReads.read]): the partition's [counter] and the [blocks] it
 * lists, the [entries], the sequences of the streams of aggregates not asked for ([skipped]), the final placeholders'
 * [gaps] (each one's first sequence to its last), the seals' placeholders not final yet ([notFinal]), the seals' final
 * placeholders ([finalSealed]), the effective window [end] (narrowed when [TailWindowBudget.byteBudget] is reached
 * mid-window or during `mongos` confirmation), the estimated [entryBytes] and [maxEntryBytes], and whether
 * [TailWindowBudget.byteBudget] cut the read ([cutByBudget]).
 */
internal class TailWindow(
    val counter: Document,
    val blocks: List<MongoSequencer.OpenBlock>,
    val entries: MutableMap<Long, LogEntry>,
    private val entrySizes: MutableMap<Long, Long>,
    val skipped: MutableSet<Long>,
    val gaps: MutableMap<Long, Long>,
    val notFinal: MutableSet<Long>,
    val finalSealed: Set<Long>,
    var end: Long,
    var entryBytes: Long,
    var maxEntryBytes: Long,
    var cutByBudget: Boolean,
) {
    /**
     * The last sequence of the run `last + 1 until next` that holds a stream, of an aggregate asked for or not; [last]
     * when it holds none. The placeholders behind it are left out: a handed-off block's remainder lies past the
     * partition's head, and a checkpoint past the head refuses the next start (#8764).
     */
    fun streamThrough(last: Long, next: Long): Long {
        var through = last
        for (sequence in entries.keys) {
            if (sequence < next && sequence > through) through = sequence
        }
        for (sequence in skipped) {
            if (sequence < next && sequence > through) through = sequence
        }
        return through
    }

    fun addRecovered(recoveredEntries: Map<Long, LogEntry>, recoveredSizes: Map<Long, Long>) {
        entries.putAll(recoveredEntries)
        for ((sequence, bytes) in recoveredSizes) {
            val previous = entrySizes.put(sequence, bytes) ?: 0L
            entryBytes += bytes - previous
            if (bytes > maxEntryBytes) {
                maxEntryBytes = bytes
            }
        }
    }

    fun narrowTo(cutEnd: Long) {
        if (cutEnd >= end) return
        end = cutEnd
        entries.keys.removeIf { it > cutEnd }
        entrySizes.keys.removeIf { it > cutEnd }
        skipped.removeIf { it > cutEnd }
        gaps.keys.removeIf { it > cutEnd }
        notFinal.removeIf { it > cutEnd }
        entryBytes = entrySizes.values.sum()
        maxEntryBytes = entrySizes.values.maxOrNull() ?: 0L
    }
}

/** A window read together with its final [run] and the first sequence [next] it did not reach. */
internal data class ReadRun(val found: TailWindow, val run: List<LogEntry>, val next: Long)
