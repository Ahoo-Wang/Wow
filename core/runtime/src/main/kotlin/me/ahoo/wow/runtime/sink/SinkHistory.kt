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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.subscription.FailingPartition
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.readBackoff
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Checks what a [sink] named [name] wrote against the [log] it was written from (#10449): a log restored to an earlier
 * point no longer holds the commit the destination names last, while the destination still answers the lost history.
 *
 * - At the start of the node, [lost] looks the commit of every partition up; the node refuses to start on any the log
 *   does not hold ([LostHistoryException.of]).
 * - A partition whose commit cannot be read then does not stop the node, which says so. Whoever runs it waits on
 *   [awaitChecked] until it is read and agrees with the log, asking one partition at a time while the destination is
 *   away ([SinkMarks]), and hands the sink none of its entries before
 *   ([me.ahoo.wow.runtime.subscription.PartitionRunner]).
 */
internal class SinkHistory(
    private val name: String,
    private val sink: MarkingSink,
    private val log: EventLog,
    private val nanos: () -> Long = System::nanoTime,
) {
    /**
     * The partitions whose mark was looked up, once each: a log is restored while no node runs. A failover that loses
     * commits under running nodes is not seen here.
     */
    private val checked = ConcurrentHashMap.newKeySet<Int>()

    /** Serializes post-start mark reads while the destination is away and logs the outage once. */
    private val marks = SinkMarks(name, sink, nanos)

    /** Monotonic instant when each partition first proved to hold a lost history, until cleared or cancelled. */
    private val lostSince = ConcurrentHashMap<Int, Long>()

    /** What the destination holds of commits the log does not, where it can be read now; where it cannot is said. */
    suspend fun lost(): List<LostHistory> {
        val unread = ConcurrentHashMap<Int, StorageUnavailableException>()
        val found = coroutineScope {
            (0 until log.partitions).map { partition ->
                async {
                    try {
                        sink.markIn(partition)
                    } catch (unavailable: StorageUnavailableException) {
                        unread[partition] = unavailable
                        null
                    }
                }
            }.awaitAll()
        }.filterNotNull()
        val lost = found.filterNot { isHeld(it) }.map { LostHistory(name, it, sink.remedy) }
        if (lost.isNotEmpty()) {
            return lost
        }
        checked += (0 until log.partitions) - unread.keys
        if (unread.isNotEmpty()) {
            val first = unread.values.first()
            marks.unreadAtStart(first)
            logger.warn(FailureReasons.DEFAULT.forLog(first)) {
                "What the sink $name wrote to the partitions ${unread.keys.sorted()} cannot be read now " +
                    "(${FailureReasons.DEFAULT.reasonOf(first)}), so whether it holds a history the log no longer has " +
                    "is not known. That alone does not stop the node: once it runs, the sink takes nothing of such a " +
                    "partition until it is read, and the subscriptions health lists it."
            }
        } else if (found.isEmpty()) {
            logger.info {
                "The sink $name names no commit: whether it holds a history the log no longer has is not known."
            }
        }
        return lost
    }

    /** Whether [partition] was looked up, and nothing lost was found there. */
    fun isChecked(partition: Int): Boolean = partition in checked

    /**
     * Waits until [partition]'s mark is read from the destination ([SinkMarks.await]) and agrees with [log].
     *
     * Destination read failures are serialized across partitions and logged once per outage by [SinkMarks]. A commit
     * missing from [log] is logged once at ERROR for [partition] and re-checked at [retry]'s backoff until cleared,
     * then logged once at INFO. Failures reading [log] itself propagate so the caller retries them on its own.
     */
    suspend fun awaitChecked(
        partition: Int,
        retry: RetryPolicy = RetryPolicy(),
        onLogRead: () -> Unit = {},
    ) {
        var lost = 0
        try {
            while (!isChecked(partition)) {
                val mark = marks.await(partition, retry)
                val held = mark == null || isHeld(mark).also { onLogRead() }
                if (held) {
                    checked += partition
                    if (lostSince.remove(partition) != null) {
                        logger.info {
                            "What the sink $name wrote to partition $partition agrees with the log again; " +
                                "the sink goes on there."
                        }
                    }
                    return
                }
                if (lostSince.putIfAbsent(partition, nanos()) == null) {
                    logger.error { LostHistoryException.of(listOf(LostHistory(name, mark, sink.remedy))).message }
                }
                delay(readBackoff(retry, ++lost))
            }
        } catch (cancelled: CancellationException) {
            lostSince.remove(partition)
            throw cancelled
        }
    }

    /**
     * What holds [partition] from being checked at [now]: a lost history (with its remedy) takes precedence over a
     * destination outage so `remedy` does not flicker while re-checking.
     */
    fun failing(partition: Int, now: Long): FailingPartition? =
        lostSince[partition]?.let { since ->
            FailingPartition(
                name,
                partition,
                (now - since).coerceAtLeast(0L).nanoseconds,
                LostHistoryException::class.java.name,
                sink.remedy,
            )
        } ?: marks.failing(partition, now)

    /** Before [entry]'s record is written: its commit named by the destination. */
    suspend fun before(entry: SubscribedEntry) {
        val position = checkNotNull(entry.position) { "The sink $name reads the log, whose entries have a position." }
        if (!isChecked(position.partition)) {
            // The retry of a parked entry, which does not wait for the check: an outage to it, so it is charged nothing.
            throw StorageUnavailableException(
                "What the sink $name wrote to the partition ${position.partition} is not checked against the log yet."
            )
        }
        val stream = entry.stream
        sink.mark(CommitMark(stream.ref, stream.version, stream.appendId, position, stream.commandId))
    }

    /** Whether the log holds the commit [mark] names: at its version, the stream of the same append. */
    private suspend fun isHeld(mark: CommitMark): Boolean {
        val stream = log.read(mark.ref, mark.version, mark.version).firstOrNull() ?: return false
        return stream.appendId == mark.appendId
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
 * refuses the start; later the sink takes nothing of the partition until the operator did what its remedy says.
 */
internal class LostHistoryException private constructor(message: String) :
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
            )
        }
    }
}
