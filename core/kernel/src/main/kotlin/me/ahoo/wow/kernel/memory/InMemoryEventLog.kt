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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.VersionPages

/**
 * An [EventLog] in memory, for tests and samples. Appends are serialized by one lock, so the sequence within a
 * partition is trivially the order commits became visible. Its request key spans the aggregate type, as PostgreSQL's
 * does and MongoDB's does not. It keeps each stream's stamp, stamps the access attributes over a history and records
 * each type's walk ([AccessWalks]) as the durable logs do; its aggregates are ordered by id, then tenant: an aggregate
 * is one once its first stream committed.
 *
 * Given its [context], it refuses a stream of another bounded context before it writes anything, with an
 * [IllegalArgumentException], as the durable logs do. Without one it takes streams of any context, one append at a
 * time, as a test that keeps several contexts in one log does: a group is of one context on every log
 * ([EventLog.appendAll]).
 */
@InternalWowApi
class InMemoryEventLog(
    override val partitions: Int = DEFAULT_PARTITIONS,
    /** The bounded context whose streams it holds alone, as a node's log; null for streams of any context. */
    val context: String? = null,
) : EventLog {
    init {
        Partitioner.requirePartitions(partitions)
    }

    private val lock = Mutex()
    private val streams = HashMap<AggregateRef, MutableList<EventStreamRecord>>()

    /** The walk of each type, as [replace] recorded it, or its first append ([serve]). */
    private val walks = HashMap<AggregateType, AccessWalk>()

    /** The types the log holds a stream of: their stores exist. */
    private val held = HashSet<AggregateType>()

    /** The access schema the node serves for each type, recorded as its walk by the type's first append. */
    @Volatile
    private var served: Map<AggregateType, String> = emptyMap()

    /** Its `appendAll` appends one stream at a time under the one lock, whichever partitions. */
    override val appendsAcrossPartitions: Boolean get() = true

    /**
     * What holds each request key, (type, tenant, request id): the stream committed for it, or a void
     * ([RequestLookup.Voided]), which lives here alone, so that no other read of the log sees it.
     */
    private val requests = HashMap<RequestKey, RequestLookup>()
    private val aggregateEntries = HashMap<AggregateRef, MutableList<LogEntry>>()
    private val entries = List(partitions) { ArrayList<LogEntry>() }
    private val appended = List(partitions) { MutableStateFlow(0L) }

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        context?.let { require(stream.ref.type.context == it) { "${stream.ref} is not in context $it." } }
        AppendIds.require(stream)
        return lock.withLock { appendLocked(stream, transport) }
    }

    /** The streams appended one at a time, as [EventLog.appendAll] does, once the group is the log's [context]'s. */
    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        context?.let { of ->
            require(streams.all { it.stream.ref.type.context == of }) { "A group commit appends streams of $of." }
        }
        return super.appendAll(streams)
    }

    private fun appendLocked(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        val request = RequestKey(stream.ref.type, stream.ref.tenantId, stream.requestId)
        when (val held = requests[request]) {
            is EventStreamRecord -> return AppendOutcome.AlreadyCommitted(held)
            is RequestLookup.Voided -> return AppendOutcome.Voided.of(held.sourceAppendId)
            null -> Unit
        }
        // Its entry is made by its first commit alone: an aggregate whose first append conflicted is none.
        val current = streams[stream.ref]?.size ?: 0
        if (stream.version != current + 1) {
            return AppendOutcome.Conflict(current)
        }
        streams.getOrPut(stream.ref) { ArrayList() } += stream
        if (held.add(stream.ref.type)) {
            served[stream.ref.type]?.let { walks.putIfAbsent(stream.ref.type, AccessWalk.created(it)) }
        }
        requests[request] = stream
        val partition = Partitioner.partitionOf(stream.ref, partitions)
        val log = entries[partition]
        val position = LogPosition(partition, log.size + 1L)
        log += LogEntry(position, stream, transport)
        aggregateEntries.getOrPut(stream.ref) { ArrayList() } += log.last()
        appended[partition].value = position.sequence
        return AppendOutcome.Committed(position)
    }

    /** The walk and stamp capability of this log, stored once so callers observe a single instance. */
    override val accessWalks: AccessWalks = Walks()

    /** The aggregate types this log has committed streams of ([me.ahoo.wow.spi.store.HeldLogs]). */
    suspend fun recordedTypes(): Set<AggregateType> = lock.withLock { held.toSet() }

    /**
     * An aggregate of [type] this log has committed a stream of in a tenant other than [tenant], null when there is none
     * ([me.ahoo.wow.spi.store.HeldLogs]): a void is an entry of the request index alone, so no aggregate.
     */
    suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
        lock.withLock { streams.keys.firstOrNull { it.type == type && it.tenantId != tenant } }

    private inner class Walks : AccessWalks {
        /** Replaces each stream it stamps wherever the log keeps it: by aggregate, by request and in its partition. */
        override suspend fun stamp(stamp: AccessStamp): Int =
            lock.withLock {
                val ref = stamp.ref
                val aggregate = streams[ref] ?: return@withLock 0
                var written = 0
                for (version in stamp.from.coerceAtLeast(1) until minOf(stamp.until, aggregate.size + 1)) {
                    val stream = aggregate[version - 1]
                    if (!acceptsStamp(stream, stamp)) {
                        continue
                    }
                    val restamped = stream.copyWith(
                        access = stamp.access,
                        accessVersion = stamp.asOf,
                        accessEpoch = stamp.epoch,
                    )
                    aggregate[version - 1] = restamped
                    // The stream holds its request's key: no void or other stream can.
                    requests[RequestKey(ref.type, ref.tenantId, stream.requestId)] = restamped
                    val entry = checkNotNull(aggregateEntries[ref])[version - 1]
                    val moved = entry.copyWith(stream = restamped)
                    checkNotNull(aggregateEntries[ref])[version - 1] = moved
                    entries[entry.position.partition][(entry.position.sequence - 1).toInt()] = moved
                    written++
                }
                written
            }

        private fun acceptsStamp(stream: EventStreamRecord, stamp: AccessStamp): Boolean {
            val storedVersion = stream.accessVersion ?: return true
            return storedVersion < stamp.asOf || storedVersion == stamp.asOf && stream.accessEpoch <= stamp.epoch
        }

        override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
            lock.withLock {
                val key = after?.let(AggregatePage::keyOf)
                val refs = streams.keys.filter { it.type == type }
                    .sortedWith(compareBy({ it.id }, { it.tenantId }))
                    .dropWhile {
                        key != null && compareValuesBy(it.id to it.tenantId, key, { it.first }, { it.second }) <= 0
                    }
                    .take(limit)
                AggregatePage.of(refs, limit)
            }

        /** Whether a stream of [type] was appended: the store of a type's history is its streams. */
        override suspend fun holds(type: AggregateType): Boolean = lock.withLock { type in held }

        override fun serve(schemas: Map<AggregateType, String>) {
            served = schemas
        }

        override suspend fun walk(type: AggregateType): AccessWalk? = lock.withLock { walks[type] }

        override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
            lock.withLock {
                if (type !in held || walks[type] != before) {
                    return@withLock false
                }
                walks[type] = after
                true
            }

        override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
            block(ClaimedLog.of(this@InMemoryEventLog, this, type, walk(type)))
    }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
        val snapshot = lock.withLock { streams[ref]?.toList().orEmpty() }
        snapshot.filter { it.version in fromVersion..toVersion }.forEach { emit(it) }
    }

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        val snapshot = lock.withLock { streams[ref]?.toList().orEmpty() }
        return snapshot.mapNotNull { stream -> stream.keyChanges?.takeIf { stream.version >= fromVersion } }
    }

    /** One read under the lock: the first page of the tail and the earlier request keys of the same moment. */
    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        require(earlier >= 0) { "At most a non-negative number of earlier requests." }
        val snapshot = lock.withLock { streams[ref]?.toList().orEmpty() }
        val (tail, before) = snapshot.partition { it.version >= fromVersion }
        val keys = before.asReversed().take(earlier).map(CommittedRequest::of)
        return AggregateTail(tail.take(VersionPages.SIZE), keys)
    }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
        val snapshot = lock.withLock { aggregateEntries[ref]?.toList().orEmpty() }
        snapshot.filter { it.stream.version in fromVersion..toVersion }.forEach { emit(it) }
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        lock.withLock { aggregateEntries[ref]?.getOrNull(version - 1)?.position }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        lock.withLock { requests[RequestKey(type, tenantId, requestId)] }

    /**
     * The void is an entry of the request index alone ([requests]), put where neither a stream nor an earlier void holds
     * the key: the first void's source stays.
     */
    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
        context?.let { require(ref.type.context == it) { "$ref is not in context $it." } }
        val void = RequestLookup.Voided.of(sourceAppendId)
        val key = RequestKey(ref.type, ref.tenantId, requestId)
        return lock.withLock { requests.getOrPut(key) { void } }
    }

    /** The request index is keyed by type, tenant and request id, whatever the partitions. */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        one.type == other.type && one.tenantId == other.tenantId

    /** A request key: unique within an aggregate type and tenant. */
    private data class RequestKey(val type: AggregateType, val tenantId: String, val requestId: String)

    /** No claim: a request is keyed per (tenant, request) and type, so a second attempt under another id meets it. */
    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = claim

    /** Keeps no creation claims: its request key spans the aggregate type. */
    override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

    override suspend fun head(partition: Int): Long? {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        return lock.withLock { entries[partition].size.toLong().takeIf { it > 0 } }
    }

    /** The head: an append takes the next sequence of the partition's one list under the lock, so none lands below it. */
    override suspend fun frontier(partition: Int): Long = head(partition) ?: 0L

    /** Exact heads: every append lands in sequence order on the partition's one list. */
    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> =
        heads(cursors.keys).filter { (partition, head) -> head != null && head > cursors.getValue(partition) }.keys

    /** Nothing to finalize: no sequence is given out ahead of its append. */
    override suspend fun handedOff(partition: Int) {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
    }

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        var next = (after ?: 0L) + 1
        while (true) {
            val seen = appended[partition].value
            val batch = lock.withLock { entries[partition].drop((next - 1).toInt()) }
            batch.asFlow().collect {
                emit(it)
                next = it.position.sequence + 1
            }
            if (batch.isEmpty()) {
                appended[partition].first { it != seen }
            }
        }
    }

    private companion object {
        const val DEFAULT_PARTITIONS = 4
    }
}
