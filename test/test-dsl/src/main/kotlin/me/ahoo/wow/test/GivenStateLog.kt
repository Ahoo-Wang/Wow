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

package me.ahoo.wow.test

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer

/**
 * Planned version conflicts for [AggregateSpec.whenConflicted]: on the first [remaining] append attempts, either
 * commits [competing] events first so the log returns a natural conflict, or returns a synthetic conflict directly.
 */
internal class ConflictPlan(
    private var remaining: Int,
    private var competing: (suspend () -> Unit)?,
) {
    /**
     * Runs before an append attempt. Returns `true` when the log should reply with a synthetic conflict directly;
     * returns `false` when the append should proceed against the delegate (including after committing [competing],
     * which causes the delegate itself to reply with a natural version conflict).
     */
    suspend fun beforeAppend(): Boolean {
        if (remaining <= 0) return false
        remaining--
        val inject = competing
        if (inject != null) {
            competing = null
            inject()
            return false
        }
        return true
    }
}

/**
 * Tracks a single command execution's decide attempts, append conflicts, and compensated attempts through the kernel's
 * [Observer] seam: every decided attempt runs `onAppendFailure` compensation unless its append committed cleanly
 * (without a rejection) or ended as [ObservedOutcome.UNKNOWN].
 */
internal class ExecutionTracker : Observer {
    var attempts: Int = 0
        private set
    var conflicts: Int = 0
        private set
    private var uncompensatedAppends: Int = 0

    val compensatedAttempts: Int
        get() = attempts - uncompensatedAppends

    fun reset() {
        attempts = 0
        conflicts = 0
        uncompensatedAppends = 0
    }

    override fun deciding(command: Command<*>): Observation {
        attempts++
        return Observation.NONE
    }

    override fun appending(stream: EventStreamRecord): Observation = object : Observation {
        override fun outcome(outcome: ObservedOutcome) {
            if (outcome == ObservedOutcome.CONFLICT) {
                conflicts++
            } else if (
                (outcome == ObservedOutcome.COMMITTED && stream.rejection == null) ||
                outcome == ObservedOutcome.UNKNOWN
            ) {
                uncompensatedAppends++
            }
        }
    }
}

/**
 * The log of an [AggregateSpec] whose aggregate starts in a given state ([AggregateSpec.givenState]) at version
 * [offset]: the streams after it are kept in [delegate] from version 1, and read back at their own versions, so the
 * log holds no stream before the given state's. Each event is kept as a store gives it back ([stored]), so a replay
 * reads a map's keys in another order than the commit wrote them in.
 */
internal class GivenStateLog(private val delegate: EventLog, private val stored: StoredForm) : EventLog by delegate {
    override val accessWalks: AccessWalks? get() = null

    /** The version of the given state; 0 without one. */
    var offset: Int = 0

    /** Active version-conflict plan during [AggregateSpec.whenConflicted]; null otherwise. */
    var conflict: ConflictPlan? = null

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        if (conflict?.beforeAppend() == true) {
            return AppendOutcome.Conflict(stream.version - 1)
        }
        return appendDirect(stream, transport)
    }

    /** Appends [stream] directly to [delegate], bypassing any active [conflict] plan. */
    internal suspend fun appendDirect(stream: EventStreamRecord, transport: ByteArray? = null): AppendOutcome {
        if (stream.version <= offset) {
            return AppendOutcome.Conflict(offset)
        }
        val kept = stream.shifted(-offset).copyWith(events = stream.events.map(stored::of))
        return when (val outcome = delegate.append(kept, transport)) {
            is AppendOutcome.Conflict -> AppendOutcome.Conflict(outcome.currentVersion + offset)
            is AppendOutcome.AlreadyCommitted -> AppendOutcome.AlreadyCommitted(outcome.existing.shifted(offset))
            else -> outcome
        }
    }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
        streams.map { append(it.stream, it.transport) }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        delegate.read(ref, from(fromVersion), to(toVersion)).map { it.shifted(offset) }

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        return delegate.readKeyChanges(ref, from(fromVersion))
    }

    /** At or below the given state's version, the tail is every stream there is, with no request before it. */
    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        require(earlier >= 0) { "At most a non-negative number of earlier requests." }
        val tail = delegate.readTail(ref, from(fromVersion), earlier)
        return AggregateTail.of(
            tail.streams.map { it.shifted(offset) },
            tail.earlier.map { CommittedRequest.of(it.version + offset, it.requestId, it.commandType) },
        )
    }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        delegate.readEntries(ref, from(fromVersion), to(toVersion)).map { it.shifted(offset) }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        if (version <= offset) null else delegate.positionOf(ref, version - offset)

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        delegate.findByRequestId(ref, requestId)?.shifted(offset)

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        delegate.findByRequestId(type, tenantId, requestId)?.shifted(offset)

    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup =
        delegate.voidRequest(ref, requestId, sourceAppendId).shifted(offset)

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
        delegate.tail(partition, after).map { it.shifted(offset) }

    /** The entries the log holds, as appended: a fork appends them to a log of its own. */
    suspend fun entries(): List<LogEntry> {
        val head = delegate.head(PARTITION) ?: return emptyList()
        return delegate.tail(PARTITION, null).take(head.toInt()).toList()
    }

    /** Appends [entries], another log's [entries], as they were appended there. */
    suspend fun restore(entries: List<LogEntry>) {
        entries.forEach { entry ->
            check(delegate.append(entry.stream, entry.transport) is AppendOutcome.Committed) {
                "Could not copy ${entry.stream.ref} at ${entry.position}."
            }
        }
    }

    private fun from(version: Int): Int = (version - offset).coerceAtLeast(1)

    private fun to(version: Int): Int = if (version == Int.MAX_VALUE) version else version - offset

    private fun EventStreamRecord.shifted(by: Int): EventStreamRecord =
        if (by == 0) this else copyWith(version = version + by)

    /** A committed stream at its version in the given state's numbering; a void as it is. */
    private fun RequestLookup.shifted(by: Int): RequestLookup = when (this) {
        is EventStreamRecord -> shifted(by)
        is RequestLookup.Voided -> this
    }

    private fun LogEntry.shifted(by: Int): LogEntry = if (by == 0) this else copyWith(stream = stream.shifted(by))
}

/** A specification's log has one partition. */
private const val PARTITION = 0
