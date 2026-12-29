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

package me.ahoo.wow.postgres

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.postgres.query.maximumPoolSize
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.TailPacer
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.requireChains
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreCallMarks
import javax.sql.DataSource

/**
 * The [EventLog] of one bounded context on PostgreSQL (documentation/designs/03-log-and-snapshot.md §2).
 *
 * The log takes one table per aggregate type, `wow_log__<context>__<aggregate>`; a context-level
 * table holds one counter row per partition, so partitions, their sequences, leases and checkpoints stay per context.
 * An append is one autocommitted statement (see [AggregateLogTable.append]): it bumps its partition's counter, which
 * locks the row until the statement commits, and inserts the stream into its aggregate's table at that sequence only
 * if the aggregate is exactly one version behind. Because the lock is held until commit, the sequence order is the
 * order commits become visible, whichever table they land in; a failed append rolls its sequence back too, so a
 * partition's sequences have no gaps. A group commit ([appendAll]) is the same statement for many streams: one
 * round trip per group. The transport is stored in its own `bytea` column as the bytes the runtime encoded, never read,
 * and given back only by [tail] and [readEntries].
 *
 * **Aggregate tables.** As the snapshot tables ([me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore]), an aggregate
 * type's table is created the first time this log touches the type, or up front by [createTable]; a new aggregate
 * type needs no restart. Every aggregate table
 * is recorded in a registry table ([PostgresEventLogTables.REGISTRY]) before its first entry is written, and [tail]
 * reads the context's tables from it: a node tailing a partition finds the tables other nodes created, whether or not
 * it knows their aggregate types.
 *
 * **Tail.** [tail] merges the partition's entries of every aggregate table by sequence, in one statement and so one
 * snapshot, which also reads the partition's counter. It emits only a contiguous run from the last sequence: entries
 * the snapshot should hold but does not (a table registered after this log last read the registry) make it read the
 * registry again and retry, and it never steps over a missing sequence; one that waits at a missing sequence for
 * [PostgresEventLogOptions.stallWarning] warns, naming the partition and the sequence ([TailStall]). A tail of some
 * aggregates ([FilteredTailLog]) is the same statement and the same run, the other tables read by position alone.
 *
 * **Request ids.** The request key is `(tenant_id, request_id)` within each aggregate table: a request id reused by
 * two aggregate types commits twice (the reuse is the caller's error). The kernel's pre-check, the
 * [findByRequestId] taking the aggregate type, reads that type's table alone.
 *
 * **Polling**. A tail polls every [PostgresEventLogOptions.pollInterval] (50 ms by default) while it finds entries;
 * each poll that finds none doubles the wait, up to [PostgresEventLogOptions.maxPollInterval] (1 s), so an idle
 * cluster's partitions cost a statement a second each rather than twenty. A commit this log makes wakes the
 * partition's tails at once, and a poll it woke that finds the partition caught up keeps the backoff, so a commit
 * costs one read of the tail; an entry another node appends is read within the longest interval. `LISTEN/NOTIFY`
 * would wake the tails of every node; it is not implemented: the bounded backoff and the wake on this log's commits
 * keep an idle cluster cheap without a listening connection per node.
 *
 * JDBC calls run on [dispatcher], virtual threads by default (JDK 21).
 */
@InternalWowApi
class PostgresEventLog(
    private val dataSource: DataSource,
    private val context: String,
    /** The count the log has or is created with; null for the one it was created with, else [DEFAULT_PARTITIONS]. */
    partitions: Int? = null,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** Its settings: how its tails poll, and how it manages its tables. */
    options: PostgresEventLogOptions = PostgresEventLogOptions(),
    /** The node's observer, told of a check of the log's start that failed. */
    private val observer: Observer = Observer.NONE,
) : EventLog,
    AppendConcurrency,
    FilteredTailLog {
    init {
        // First, before PostgreSQL is asked anything: a count that is not valid is refused when the log is built.
        partitions?.let(Partitioner::requirePartitions)
    }

    private val ddl = options.ddl

    /** How long a tail reads nothing behind its partition's counter before it warns ([TailStall]). */
    private val stallWarning = options.stallWarning

    /** The bound of each append, all of it ([PostgresAppendDeadline]). */
    private val appendMillis = options.appendTimeout.inWholeMilliseconds

    private val tables = PostgresEventLogTables(context)

    /** The count given, else the one the log was created with, asked once as it is built; a given one asks nothing. */
    override val partitions: Int =
        partitions ?: PostgresLogCatalog.persistedPartitions(dataSource, tables) ?: DEFAULT_PARTITIONS

    /** A stream's columns, bound and read back. */
    private val logRows = PostgresLogRows(context)

    /** Where a stream is found by a key. */
    private val lookups = PostgresLogLookups(logRows)

    private val pacer = TailPacer(this.partitions, options.pollInterval, options.maxPollInterval)

    /** The aggregate tables of the context: created, registered and found. */
    private val catalog = PostgresLogCatalog(dataSource, context, this.partitions, ddl, tables, observer)

    /** The reads about a type the store cannot take as it stands. */
    private val typeRefusals = PostgresTypeRefusals(tables, catalog)

    /** The appends of a stream alone. */
    private val appender = PostgresLogAppender(dataSource, logRows, lookups, catalog, typeRefusals)

    /** The group appends, each stream appended again alone through [appender]. */
    private val groups =
        PostgresLogGroupAppender(appender, dataSource, tables, logRows, catalog, typeRefusals, options.arraysAbove)

    /** The array appends whose parameters did not bind: a defect, each logged and its group failed. */
    internal val bindFailures: Long get() = groups.bindFailures

    /** The reads of one aggregate's streams. */
    private val aggregateReads = PostgresAggregateReads(dataSource, dispatcher, context, catalog, logRows, lookups)

    /** The reads of a partition: its entries in sequence order, and its head. */
    private val tailReads =
        PostgresTailReads(dataSource, dispatcher, context, this.partitions, options.tailBatch, catalog, tables, logRows)

    /** The access attributes: the stamps of the streams, the pages of aggregates, and the access walks. */
    private val logAccess = PostgresLogAccess(dataSource, dispatcher, context, catalog, tables)

    /** The walk and stamp capability of this log, stored once so callers observe a single instance. */
    override val accessWalks: AccessWalks = Walks()

    /**
     * Creates the partition counters and the registry when missing; refuses a different partition count, missing or
     * out-of-range partition counters, surviving entries in missing or higher partitions ([PostgresLogCatalog]), a log
     * recorded in another format version ([PostgresFormat]), under a `ddl` that checks, a listed table of a type its
     * node serves ([serve]) that differs, and an account that may not update the registry or an existing log table of
     * a type its node walks ([PostgresLogAccess.verifyWalkGrant]). The other aggregate tables are made sure of on
     * first use, or by [createTable].
     */
    fun createSchema() {
        catalog.createSchema()
        logAccess.verifyWalkGrant(catalog.served.keys)
    }

    /**
     * Creates and registers the log table of [aggregateName] when missing, once per log; refuses a table recorded in
     * another format version ([PostgresFormat]), and an aggregate whose table name another aggregate has.
     */
    fun createTable(aggregateName: String) = catalog.createTable(aggregateName)

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
        appendOne(stream, transport, null)

    /** [stream] alone, or a group's of one stream: they are answered alike. */
    private suspend fun appendOne(
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
    ): AppendOutcome {
        // From the call's start: its wait for a thread and a connection counts.
        val deadline = PostgresAppendDeadline(appendMillis)
        return dispatcher.jdbc {
            marks?.onThread()
            require(stream.ref.type.context == context) { "${stream.ref} is not in context $context." }
            val partition = Partitioner.partitionOf(stream.ref, partitions)
            appender.append(partition, stream, transport, marks, deadline)
                .also { if (it is AppendOutcome.Committed) pacer.committed(partition) }
                .also { marks?.released() }
        }
    }

    /**
     * Group commit: [PostgresLogGroupAppender.appendAll]. Each stream of an aggregate type whose table the store cannot
     * make sure of, or that was not sent, is [AppendOutcome.Unwritable], as [append] answers it. A call clocked by the
     * append queue ([StoreCallMarks] in its context) is marked from its entry to its connection given back.
     */
    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        val marks = currentCoroutineContext()[StoreCallMarks]?.apply { entered() }
        if (streams.isEmpty()) {
            return emptyList()
        }
        if (streams.size == 1) {
            val only = streams[0]
            return listOf(appendOne(only.stream, only.transport, marks))
        }
        val deadline = PostgresAppendDeadline(appendMillis)
        for (i in streams.indices) {
            require(streams[i].stream.ref.type.context == context) {
                "A group commit appends streams of $context."
            }
        }
        requireChains(streams)
        val parts = IntArray(streams.size) { Partitioner.partitionOf(streams[it].stream.ref, partitions) }
        return dispatcher.jdbc {
            marks?.onThread()
            groups.appendAll(parts, streams, marks, deadline).also { marks?.released() }
        }.also { outcomes ->
            notifyCommitted(parts, outcomes)
        }
    }

    /** Wakes each partition's tail pacer at most once for every committed outcome, without boxing partition ints. */
    private fun notifyCommitted(parts: IntArray, outcomes: List<AppendOutcome>) {
        if (partitions <= Long.SIZE_BITS) {
            var notified = 0L
            for (i in parts.indices) {
                if (outcomes[i] is AppendOutcome.Committed) {
                    val partition = parts[i]
                    val bit = 1L shl partition
                    if (notified and bit == 0L) {
                        notified = notified or bit
                        pacer.committed(partition)
                    }
                }
            }
        } else {
            var notified: BooleanArray? = null
            for (i in parts.indices) {
                if (outcomes[i] is AppendOutcome.Committed) {
                    val partition = parts[i]
                    val seen = notified ?: BooleanArray(partitions).also { notified = it }
                    if (!seen[partition]) {
                        seen[partition] = true
                        pacer.committed(partition)
                    }
                }
            }
        }
    }

    /** A group may hold streams of several partitions. */
    override val appendsAcrossPartitions: Boolean get() = true

    /**
     * Merged appends in flight while the queue is behind: a quarter of the connection pool, capped at
     * [CATCH_UP_APPENDS_IN_FLIGHT] (8) and never below [STEADY_APPENDS_IN_FLIGHT] (2). Staying at 2 on small
     * (`<= 11`) or unknown pools keeps small databases unchanged while letting production pools (e.g. 32 connections)
     * scale merged append calls across PostgreSQL cores.
     */
    override val catchUpAppendsInFlight: Int get() = catchUpOf(dataSource.maximumPoolSize())

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        aggregateReads.read(ref, fromVersion, toVersion)

    private inner class Walks : AccessWalks {
        override suspend fun stamp(stamp: AccessStamp): Int = logAccess.stamp(stamp)

        override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
            logAccess.aggregates(type, after, limit)

        /**
         * One statement of the stamps of distinct streams ([PostgresEventLogTables] `stampRows`), autocommitted, per
         * aggregate type; stamps that overlap are written one at a time, so the later version of two wins. MongoDB's
         * log writes overlapping stamps in its one bulk write instead, each update guarded by the version it stamps:
         * both leave the later version's attributes.
         */
        override suspend fun stampAll(stamps: List<AccessStamp>): Int {
            val ranges = stamps.filter { it.from < it.until }
            if (!AccessStamps.disjoint(ranges)) {
                return super.stampAll(ranges)
            }
            return logAccess.stampAll(ranges)
        }

        override suspend fun holds(type: AggregateType): Boolean = logAccess.holds(type)

        override suspend fun walk(type: AggregateType): AccessWalk? = logAccess.walk(type)

        override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
            logAccess.replace(type, before, after)

        override fun serve(schemas: Map<AggregateType, String>) {
            catalog.served = schemas.filterKeys { it.context == context }.mapKeys { (type, _) -> type.name }
        }

        override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
            block(ClaimedLog.of(this@PostgresEventLog, this, type, walk(type)))
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        aggregateReads.readTail(ref, fromVersion, earlier)

    /** The read of [store]'s snapshots with this log's tails: [PostgresAggregateReads.snapshotTailsWith]. */
    internal fun snapshotTailsWith(store: PostgresSnapshotStore): SnapshotTailReader =
        aggregateReads.snapshotTailsWith(store)

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        aggregateReads.readEntries(ref, fromVersion, toVersion)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        aggregateReads.positionOf(ref, version)

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        aggregateReads.findByRequestId(type, tenantId, requestId)

    /**
     * A void is a row of [ref]'s type table holding the request key alone ([AggregateLogTable.void]): in no partition
     * of the log, of no aggregate and version, so no tail, head, frontier or read by aggregate meets it; its position
     * is the one after the table's last void's. One insert, which a row of the key another transaction is writing makes
     * wait; on a conflict, a read of its own says what holds the key.
     */
    override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            catalog.withTable(connection, ref.type) { table ->
                catalog.requireKeys(connection, table)
                lookups.voidIn(connection, table, ref.tenantId, requestId)
            }
        }
    }

    /** The request key is `(tenant_id, request_id)` per aggregate table, whatever the partitions. */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        one.type == other.type && one.tenantId == other.tenantId

    /**
     * No claim: the request key is `(tenant_id, request_id)` per aggregate table, so a second attempt's stream under
     * another id meets the first's there.
     */
    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = claim

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
        readOn(partition, after, emptySet()) { batch, _ -> batch.entries.forEach { emit(it) } }
    }

    /**
     * The tail of [aggregates] alone, in the same statement over every table of the context: the others' rows are read
     * by position ([PostgresTailReads.readTail]), and each read tells how far it went past its last entry.
     */
    override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> {
        if (aggregates.isEmpty()) return tail(partition, after)
        return flow {
            readOn(partition, after, aggregates) { batch, last ->
                batch.entries.forEach { emit(it) }
                val delivered = batch.entries.lastOrNull()?.position?.sequence ?: last
                if (batch.through > delivered) {
                    emit(TailSignal.Advanced.of(LogPosition(partition, batch.through)))
                }
            }
        }
    }

    /** Reads [partition] on from [after] and hands [deliver] each batch with the sequence it was read after. */
    private suspend fun readOn(
        partition: Int,
        after: Long?,
        aggregates: Set<String>,
        deliver: suspend (PostgresTailReads.TailBatch, Long) -> Unit,
    ) {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        var last = after ?: 0L
        var idle = pacer.interval
        var woken = false
        val stall = TailStall(context, partition, stallWarning)
        while (true) {
            val mark = pacer.mark(partition)
            val readAfter = last
            val batch = dispatcher.jdbc {
                dataSource.autoCommitted { tailReads.readTail(it, partition, readAfter, aggregates) }
            }
            stall.observe(batch, readAfter)
            deliver(batch, readAfter)
            last = batch.through
            if (!batch.again) {
                val pace = pacer.await(partition, mark, last > readAfter, idle, woken && !batch.behind)
                idle = pace.idle
                woken = pace.woken
            }
        }
    }

    override suspend fun head(partition: Int): Long? = tailReads.head(partition)

    /**
     * The head: an append holds the partition's counter row locked until it commits, so no sequence below the
     * committed counter commits later.
     */
    override suspend fun frontier(partition: Int): Long = head(partition) ?: 0L

    /** The heads of [partitions], as [head] gives each, in one statement. */
    override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> = tailReads.heads(partitions)

    /** Exact heads: PostgreSQL assigns each sequence under the partition's counter row lock, with no blocks. */
    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> =
        heads(cursors.keys).filter { (partition, head) -> head != null && head > cursors.getValue(partition) }.keys

    /** Nothing to finalize: PostgreSQL gives out no sequences ahead of their commits. */
    override suspend fun handedOff(partition: Int) {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
    }

    internal companion object {
        /** The partitions of a new log that is given no count. */
        const val DEFAULT_PARTITIONS: Int = 64

        /** The steady merged appends in flight: matches the append queue's default steady mergers (2). */
        const val STEADY_APPENDS_IN_FLIGHT: Int = 2

        /** [catchUpAppendsInFlight] with a pool of 32 connections or more. */
        const val CATCH_UP_APPENDS_IN_FLIGHT: Int = 8

        /** The share of the pool merged appends may hold under backlog: one in four. */
        const val POOL_SHARE: Int = 4

        /**
         * Merged appends allowed under backlog for a pool of [maxConnections] (null: unknown): a quarter of it,
         * capped at [CATCH_UP_APPENDS_IN_FLIGHT] and never below [steady].
         */
        fun catchUpOf(maxConnections: Int?, steady: Int = STEADY_APPENDS_IN_FLIGHT): Int =
            maxConnections?.let { maxOf(steady, minOf(CATCH_UP_APPENDS_IN_FLIGHT, it / POOL_SHARE)) }
                ?: steady
    }
}
