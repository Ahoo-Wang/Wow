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

package me.ahoo.wow.runtime.sink

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import java.util.concurrent.ConcurrentHashMap

/**
 * Checks what a [sink] named [name] wrote against the [log] it was written from (#10449): a log restored to an earlier
 * point no longer holds the commit the destination names last, while the destination still answers the lost history.
 *
 * - At the start of the node, [lost] looks the commit of every partition up; the node refuses to start on any the log
 *   does not hold ([LostHistoryException.of]).
 * - A destination that cannot be read then does not stop the node, which says so. Each partition is looked up before
 *   the first write there instead ([before]): a lost history fails that write as systemic, so the subscription
 *   pauses this partition alone, writes nothing to it, and goes on by itself once the destination is cleared.
 */
internal class SinkHistory(private val name: String, private val sink: MarkingSink, private val log: EventLog) {
    /** The partitions whose mark was looked up: a log is restored only while no node runs, so once is enough. */
    private val checked = ConcurrentHashMap.newKeySet<Int>()

    /** What the destination holds of commits the log does not; empty when it cannot be read now, which is said. */
    suspend fun lost(): List<LostHistory> {
        val partitions = (0 until log.partitions).toList()
        val marks = try {
            sink.marks(partitions)
        } catch (unavailable: StorageUnavailableException) {
            logger.warn(unavailable) {
                "What the sink $name wrote cannot be read now, so whether it holds a history the log no longer has " +
                    "is not known. The node starts; each partition is checked before the sink's first write there."
            }
            return emptyList()
        }
        val lost = marks.values.filterNot { isHeld(it) }.map { LostHistory(name, it, sink.remedy) }
        if (lost.isEmpty()) {
            checked += partitions
            tellUnknown(partitions - marks.keys)
        }
        return lost
    }

    /** Before [entry]'s record is written: its partition checked, and its commit named by the destination. */
    suspend fun before(entry: SubscribedEntry) {
        val position = checkNotNull(entry.position) { "The sink $name reads the log, whose entries have a position." }
        if (position.partition !in checked) {
            val mark = sink.marks(listOf(position.partition))[position.partition]
            if (mark != null && !isHeld(mark)) {
                throw LostHistoryException.of(listOf(LostHistory(name, mark, sink.remedy)))
            }
            checked += position.partition
        }
        val stream = entry.stream
        sink.mark(CommitMark(stream.ref, stream.version, stream.commitTime, stream.commandId, position))
    }

    private suspend fun isHeld(mark: CommitMark): Boolean {
        val stream = log.read(mark.ref, mark.version, mark.version).firstOrNull() ?: return false
        return stream.commandId == mark.commandId && stream.commitTime == mark.commitTime
    }

    private suspend fun tellUnknown(unmarked: List<Int>) {
        val written = log.heads(unmarked).filterValues { it != null }.keys.sorted()
        if (written.isNotEmpty()) {
            logger.info {
                "The sink $name names no commit for the partitions $written: whether it holds a history the log no " +
                    "longer has is not known there."
            }
        }
    }

    private companion object {
        private val logger = KotlinLogging.logger(SinkSubscription::class.java.name)
    }
}

/** A commit the destination of the sink [sink] names and the log does not hold, and what to do ([remedy]). */
internal data class LostHistory(val sink: String, val mark: CommitMark, val remedy: String)

/**
 * The destinations of one or more sinks hold a history the log does not have: it was restored to an earlier point
 * without clearing them, or they hold another log's, which this check cannot tell apart. At the start of a node it
 * refuses the start; on a sink's write it is systemic.
 */
internal class LostHistoryException private constructor(message: String, val remedy: String) :
    IllegalStateException(message) {
    companion object {
        fun of(lost: List<LostHistory>): LostHistoryException {
            val listed = lost.sortedWith(compareBy({ it.sink }, { it.mark.position.partition })).joinToString("; ") {
                val mark = it.mark
                "${it.sink} partition ${mark.position.partition} was last written from ${mark.ref}@${mark.version}, " +
                    "command ${mark.commandId}, at ${mark.position.sequence}"
            }
            val remedy = lost.map { it.remedy }.distinct().sorted().joinToString(" ")
            return LostHistoryException(
                "What a sink wrote comes from commits the log does not hold: $listed. Either the log was restored to " +
                    "an earlier point, or emptied, and what the sink wrote was not cleared; or another deployment, " +
                    "with a log of its own, writes to the same place. $remedy",
                remedy,
            )
        }
    }
}
