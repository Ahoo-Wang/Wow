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

package me.ahoo.wow.runtime.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.notAppendedAfter

/**
 * The log of a context whose aggregates are in several log groups, as its kernel and its readers by
 * aggregate see it: each call by aggregate goes to the log of the aggregate's group, [groups] for the types they name,
 * [default] for the others. A partition's entries are read per group, by the subscription runtime of each group, so
 * [tail] and [head] are not served here: each group's log has its own sequences.
 *
 * Every group has the context's partitions; an append of streams of several groups appends each group's streams to
 * its own log, and the outcomes come back in the order of the streams. A group's log that could not be reached answers
 * its own share [AppendOutcome.Unwritable], and the other groups go on. A group's log that throws once another group's
 * share may have committed does not throw the call: every stream of that group, which the log was called with, is
 * [AppendOutcome.Unknown] (#9776); each later group's log is never called, and its streams are answered as
 * [EventLog.appendAll]'s default answers those it did not try ([untriedOutcomes]). A [CancellationException] from a
 * group's log is the store's, and so that group's failure, unless nothing was written yet or the caller's own context
 * is cancelled. An error fatal to the JVM is always thrown.
 */
internal class LogGroupRouter(
    private val default: EventLog,
    private val groups: Map<AggregateType, EventLog>
) : EventLog,
    AppendConcurrency {
    init {
        groups.values.forEach {
            require(it.partitions == default.partitions) {
                "Every log group has the context's ${default.partitions} partitions, not ${it.partitions}."
            }
        }
    }

    override val partitions: Int get() = default.partitions

    /** Each group's share of a call goes to that group's log: across partitions when every group's log takes them. */
    override val appendsAcrossPartitions: Boolean
        get() = default.appendsAcrossPartitions && groups.values.all { it.appendsAcrossPartitions }

    /** Bounded by the smallest group ceiling so burst appends never exceed any log group's pool budget. */
    override val catchUpAppendsInFlight: Int
        get() = (listOf(default) + groups.values)
            .minOf { (it as? AppendConcurrency)?.catchUpAppendsInFlight ?: 0 }

    override val accessWalks: AccessWalks?
        get() = throw UnsupportedOperationException(
            "Each log group walks its own log: read accessWalks from logOf(type).",
        )

    /** The log of [type]'s group. */
    fun logOf(type: AggregateType): EventLog = groups[type] ?: default

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
        logOf(stream.ref.type).append(stream, transport)

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        val byLog = streams.indices.groupBy { logOf(streams[it].stream.ref.type) }
        if (byLog.size == 1) {
            return byLog.keys.single().appendAll(streams)
        }
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        var written = false
        var stopped: Throwable? = null
        byLog.forEach { (log, indices) ->
            val group = indices.map { streams[it] }
            val share = stopped?.let { failure -> untriedOutcomes(group, failure) } ?: try {
                log.appendAll(group)
            } catch (cancelled: CancellationException) {
                Fatals.fatalIn(cancelled)?.let { throw it }
                // The caller's own only when its context is cancelled: a store's, once a share may have committed, is
                // that group's failure, and the call answers every part (#5814, #9776).
                if (!written || !currentCoroutineContext().isActive) throw cancelled
                stopped = cancelled
                thrownOutcomes(group, cancelled)
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever a group's log threw, what the others committed stands.
                failure: Throwable,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                if (!written) throw failure
                stopped = failure
                thrownOutcomes(group, failure)
            }
            written = written || share.any { it is AppendOutcome.Committed || it is AppendOutcome.Unknown }
            share.forEachIndexed { at, outcome -> outcomes[indices[at]] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
    }

    /**
     * The outcomes of [share], whose log was called and threw [failure]: any of its streams may have committed, so each
     * is [AppendOutcome.Unknown] (#9776), never the conflict behind another, which only a stream no write may have
     * carried is ([notAppendedAfter]).
     */
    private fun thrownOutcomes(share: List<Append>, failure: Throwable): List<AppendOutcome> =
        share.map { AppendOutcome.Unknown(failure) }

    /**
     * Untried outcomes for [share], a group's whose log was never called, after [failure]. A store out of reach leaves
     * each stream [AppendOutcome.Unwritable] with it. After any other failure, no cause to fail them with, each
     * aggregate's first untried stream is [AppendOutcome.Unknown], and any later stream of the same aggregate is the
     * [AppendOutcome.Conflict] behind it ([notAppendedAfter], #8112).
     */
    private fun untriedOutcomes(share: List<Append>, failure: Throwable): List<AppendOutcome> {
        if (failure is StorageUnavailableException) return share.map { AppendOutcome.Unwritable(failure) }
        val failed = HashMap<AggregateRef, AppendOutcome.Conflict>()
        return share.map { append ->
            val stream = append.stream
            failed[stream.ref] ?: AppendOutcome.Unknown(failure).also {
                failed[stream.ref] = notAppendedAfter(stream, it)
            }
        }
    }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        logOf(ref.type).read(ref, fromVersion, toVersion)

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
        logOf(ref.type).readKeyChanges(ref, fromVersion)

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        logOf(ref.type).readTail(ref, fromVersion, earlier)

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        logOf(ref.type).readEntries(ref, fromVersion, toVersion)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        logOf(ref.type).positionOf(ref, version)

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        logOf(ref.type).findByRequestId(ref, requestId)

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        logOf(type).findByRequestId(type, tenantId, requestId)

    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup =
        logOf(ref.type).voidRequest(ref, requestId, sourceAppendId)

    /** As the log of their type's group says; two types share no request key, in one group or in two. */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        one.type == other.type && logOf(one.type).sharesRequestKey(one, other)

    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = logOf(type).claimCreation(type, tenantId, requestId, claim)

    override suspend fun hasCreationClaims(type: AggregateType): Boolean = logOf(type).hasCreationClaims(type)

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
        throw UnsupportedOperationException("Each log group is tailed by its own log: its sequences are its own.")

    override suspend fun head(partition: Int): Long? =
        throw UnsupportedOperationException("Each log group has a head of its own: its sequences are its own.")

    override suspend fun frontier(partition: Int): Long =
        throw UnsupportedOperationException("Each log group has a frontier of its own: its sequences are its own.")

    override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> =
        throw UnsupportedOperationException("Each log group has heads of its own: its sequences are its own.")

    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> =
        throw UnsupportedOperationException("Each log group is probed by its own log: its sequences are its own.")

    /** Every group's log is told: each gave the partition's owner sequences of its own. */
    override suspend fun handedOff(partition: Int) {
        (listOf(default) + groups.values).distinct().forEach { it.handedOff(partition) }
    }

    companion object {
        /** [default] alone when no type is in another group, else the router over them. */
        @JvmStatic
        fun of(default: EventLog, groups: Map<AggregateType, EventLog>): EventLog =
            if (groups.isEmpty()) default else LogGroupRouter(default, groups)
    }
}
