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

import com.mongodb.MongoException
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_UNKNOWN
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.MAX_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.POSITION_INDEX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_INDEX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.StoreCallMarks
import org.bson.Document
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The appends of a context's log on MongoDB of a stream alone, at the sequence its partition's block gives it: its
 * outcome as [MongoEventLog.append] gives it, and a placeholder for each sequence no stream took
 * ([MongoLogPlaceholders]), so the tail never waits on one. A group's are [MongoLogGroupAppender]'s.
 */
internal class MongoLogAppender(
    private val context: String,
    private val partitions: Int,
    private val sequencer: MongoSequencer,
    private val collections: MongoLogCollections,
    private val documents: MongoLogDocuments,
    private val lookups: MongoLogLookups,
    private val lastSequences: LastSequences,
    private val placeholders: MongoLogPlaceholders,
) {
    /** When this log last warned of each collection that refused a stream's insert for want of a grant ([unknown]). */
    private val ungrantedWarned = ConcurrentHashMap<String, TimeMark>()

    /**
     * [stream] alone; [exact] when its command runs without the partition's lease ([MongoSequencer.allocate]). Its
     * round trips, the placeholders included, are within [deadline], the call's. A failure before its insert was sent
     * (a lookup, a reservation, a closing), whatever it is, is [AppendOutcome.Unwritable] with it, as the store's own
     * error when it is one ([MongoFailures.translate]); an insert that was sent ends in the outcome [insert] gives.
     * Once one was sent and found its position taken, by the group's insert before this when [sentBefore], no failure
     * after it is unwritable: it says nothing of that insert, so the stream is unknown.
     */
    fun appendNow(
        stream: EventStreamRecord,
        transport: ByteArray?,
        exact: Boolean,
        deadline: AppendDeadline,
        sentBefore: Boolean = false,
    ): AppendOutcome {
        require(stream.ref.type.context == context) { "${stream.ref} is not in context $context." }
        var sent = sentBefore
        val outcome = try {
            sequenced(stream, transport, exact, deadline) { sent = true }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever failed, no insert that was sent has an outcome to lose.
            failure: RuntimeException,
        ) {
            AppendOutcome.Unwritable(MongoFailures.translate(failure))
        }
        return if (sent && outcome is AppendOutcome.Unwritable) AppendOutcome.Unknown(outcome.cause) else outcome
    }

    /**
     * [appendNow] of [stream], a failure before its insert was sent, or between two of them, thrown. [taken] is called
     * as an insert that was sent finds its position taken.
     */
    private fun sequenced(
        stream: EventStreamRecord,
        transport: ByteArray?,
        exact: Boolean,
        deadline: AppendDeadline,
        taken: () -> Unit,
    ): AppendOutcome {
        val collection = collections.of(stream.ref.type)
        val partition = Partitioner.partitionOf(stream.ref, partitions)
        val document = encode(partition, stream, transport).getOrElse { return AppendOutcome.Rejected(it) }
        val after = previousOf(collection, stream, deadline) ?: return duplicateOr(
            collection,
            stream,
            AppendOutcome.Conflict(lookups.currentVersion(collection, stream.ref, deadline)),
            deadline,
        )
        // A taken position is a block another node sealed: the next allocation comes from a new block.
        repeat(MAX_SEALED) {
            val allocation = sequencer.allocate(
                partition,
                collection.name,
                after,
                exact,
                deadline,
            ) { collections.known().map { it.name } }
            insert(collection, stream, document, allocation, deadline, taken)?.let { return it }
        }
        error("The blocks of partition $partition of $context were sealed under $MAX_SEALED appends in a row.")
    }

    /**
     * The sequence [stream] must follow in its partition, its aggregate's previous stream's, or null when that is not
     * the version before [stream]'s (a conflict). An aggregate's first stream follows none; the previous stream is the
     * one this log saw last when its version fits, else the aggregate's latest, read. A version already taken by
     * another node since is the version key's to refuse.
     */
    fun previousOf(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        deadline: AppendDeadline,
        marks: StoreCallMarks? = null,
    ): Long? {
        if (stream.version == 1) return 0
        lastSequences[stream.ref]?.takeIf { it.version == stream.version - 1 }?.let { return it.sequence }
        val looking = if (marks == null) 0L else System.nanoTime()
        val latest = deadline.of(collection.committed).find(lookups.refFilter(stream.ref))
            .sort(Sorts.descending(VERSION))
            .projection(PREVIOUS_PROJECTION)
            .limit(1)
            .first()
        marks?.lookedUp(System.nanoTime() - looking)
        latest ?: return null
        lastSequences[stream.ref] = LastSequence(latest.getInteger(VERSION), latest.getLong(SEQUENCE))
        return latest.getLong(SEQUENCE).takeIf { latest.getInteger(VERSION) == stream.version - 1 }
    }

    /**
     * Inserts [document] at [allocation]'s sequence, after closing the block it replaced: the outcome, or null when the
     * position was taken (the block was sealed), which [taken] is told first. A sequence the stream did not take gets
     * its placeholder, unless the outcome is unknown and the stream landed. Only the closing's failure is thrown,
     * before the insert is sent.
     */
    private fun insert(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        document: Document,
        allocation: MongoSequencer.Allocation,
        deadline: AppendDeadline,
        taken: () -> Unit,
    ): AppendOutcome? {
        val partition = allocation.partition
        val sequence = allocation.sequence
        document[SEQUENCE] = sequence
        document[ID] = positionId(partition, sequence)
        close(collection, allocation, deadline)
        val outcome = try {
            deadline.of(collection.appends).insertOne(document)
            sequencer.settle(partition, sequence)
            lastSequences[stream.ref] = LastSequence(stream.version, sequence)
            return AppendOutcome.Committed(LogPosition(partition, sequence))
        } catch (failure: MongoException) {
            if (failure.isDuplicateKey() && isPositionTaken(failure.message.orEmpty())) {
                taken()
                sequencer.abandon(partition, sequence)
                // Settled once a majority holds what took it, a seal's placeholder that may yet be rolled back (#6745).
                placeholders.taken(collection, partition, sequence, deadline)
                return null
            }
            outcomeOf(failure, collection, stream, deadline)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any other failure out of the insert call, or after it (#8079).
            failure: RuntimeException,
        ) {
            unwrittenOrUnknown(collection, stream, failure)
        }
        // A failure that wrote nothing says nothing against what this log saw last of the aggregate.
        if (outcome !is AppendOutcome.Unwritable) lastSequences.remove(stream.ref)
        val reason = if (outcome is AppendOutcome.Unknown) GAP_UNKNOWN else GAP_FAILED
        placeholders.fill(collection, partition, sequence, reason, deadline)
        return outcome
    }

    /**
     * Closes the block [allocation] replaced, before its stream's insert: a failure, whatever it is, sent nothing of
     * the stream, whose sequence is filled before it is thrown, never read as the stream's own.
     */
    private fun close(
        collection: AggregateCollection,
        allocation: MongoSequencer.Allocation,
        deadline: AppendDeadline,
    ) {
        try {
            allocation.closing?.let { placeholders.close(it, deadline) }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever failed, the stream's insert was not sent.
            failure: RuntimeException,
        ) {
            placeholders.fill(collection, allocation.partition, allocation.sequence, GAP_FAILED, deadline)
            throw failure
        }
    }

    /**
     * The outcome of [stream]'s insert that failed with [failure]. A duplicate key is a conflict, a duplicate request
     * or unknown ([keyRefused]); any other failure is [unwrittenOrUnknown]'s.
     */
    private fun outcomeOf(
        failure: MongoException,
        collection: AggregateCollection,
        stream: EventStreamRecord,
        deadline: AppendDeadline,
    ) =
        if (failure.isDuplicateKey()) {
            keyRefused(failure, collection, stream, deadline)
        } else {
            unwrittenOrUnknown(collection, stream, failure)
        }

    /**
     * The outcome of [stream]'s insert into [collection] that failed with [failure]. When it surely applied nothing
     * ([MongoFailures.wroteNothing]), it is [refused] for a document beyond the size limit, whether the driver refused
     * it before sending it or the server did, else [AppendOutcome.Unwritable], so the command is answered with the
     * storage error and compensated. Any other is unknown, since a retry's refusal may hide an attempt that was applied
     * (#8079): the kernel answers it by what the log holds at the stream's version.
     */
    private fun unwrittenOrUnknown(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        failure: RuntimeException,
    ): AppendOutcome =
        if (MongoFailures.wroteNothing(failure)) {
            refused(stream, failure) ?: AppendOutcome.Unwritable(MongoFailures.translate(failure))
        } else {
            unknown(collection, failure)
        }

    /**
     * [stream] refused for good when [failure] says that MongoDB can never take its document, else null: its cause is
     * the SPI's refusal ([MongoFailures.refusalOf]), never the driver's own exception, so that a subscription whose
     * command appended it parks its aggregate at once (#10878).
     */
    fun refused(stream: EventStreamRecord, failure: RuntimeException): AppendOutcome.Rejected? =
        refusalOf(stream, failure)?.let { AppendOutcome.Rejected(it) }

    private fun refusalOf(stream: EventStreamRecord, failure: RuntimeException): StorageRefusedException? =
        MongoFailures.refusalOf("the stream of ${stream.ref} at version ${stream.version}", failure)

    /**
     * The outcome of [stream]'s insert that a key refused ([failure]): the request's committed stream when the request
     * key refused it, else unknown; [versionRefused]'s when the version key did. A lookup that fails, whatever the
     * failure, is unknown, never thrown: what holds the key may be this request's own stream, an attempt the driver's
     * retry hid, which compensating would undo (#8152).
     */
    private fun keyRefused(
        failure: MongoException,
        collection: AggregateCollection,
        stream: EventStreamRecord,
        deadline: AppendDeadline,
    ): AppendOutcome = try {
        if (isRequestKey(failure.message.orEmpty())) {
            lookups.requestIn(collection, stream.ref, stream.requestId, deadline)
                ?.let(::heldBy) ?: AppendOutcome.Unknown(failure)
        } else {
            versionRefused(collection, stream, failure, deadline)
        }
    } catch (
        @Suppress("TooGenericExceptionCaught") // Whatever failed, the key's holder may be the request's own stream.
        lookup: RuntimeException,
    ) {
        AppendOutcome.Unknown(lookup)
    }

    /**
     * The outcome of [stream]'s insert that its version key refused ([refusal]). When a majority shows the version
     * taken, a conflict, or the request's committed stream ([duplicateOr]). Else what took it is only on the primary,
     * which one read as it stands tells ([MongoLogLookups.heldOnPrimary]): unknown when that is [stream]'s request at
     * its version, an attempt a retry hid or its own stream not yet in a majority; a conflict, as before, when it is
     * not, since the insert then wrote nothing whether or not what took it is kept (#8152). That read never answers a
     * commit: what the primary alone holds may be rolled back. A lookup's failure is thrown, and each caller
     * answers it unknown ([keyRefused], the group's refusals): never compensated.
     */
    fun versionRefused(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        refusal: MongoException,
        deadline: AppendDeadline,
    ): AppendOutcome {
        val current = lookups.currentVersion(collection, stream.ref, deadline)
        if (current < stream.version && lookups.heldOnPrimary(collection, stream, deadline)) {
            return AppendOutcome.Unknown(refusal)
        }
        return duplicateOr(collection, stream, AppendOutcome.Conflict(current), deadline)
    }

    /**
     * [failure], which may hide an applied attempt of an insert into [collection], as an unknown outcome; a refusal for
     * want of a grant warns, naming the collection, at most once every [UNGRANTED_REPEAT] a collection: each append into
     * it is then answered unknown, and an operator tells a missing grant from a failover by this line.
     */
    fun unknown(collection: AggregateCollection, failure: RuntimeException): AppendOutcome.Unknown {
        if (failure is MongoException && failure.code == MongoFailures.UNAUTHORIZED) {
            val warned = ungrantedWarned[collection.name]
            if (warned == null || warned.elapsedNow() >= UNGRANTED_REPEAT) {
                ungrantedWarned[collection.name] = TimeSource.Monotonic.markNow()
                logger.warn {
                    // The code alone: the server's message may quote the command, the stream's events with it.
                    "The store's account may not insert into the log collection ${collection.name} (code " +
                        "${failure.code}): each append into it is answered unknown, since the " +
                        "refusal may hide an earlier attempt that was applied, and its command by whether its stream " +
                        "is in the log. Grant the store's account insert on ${collection.name}."
                }
            }
        }
        return AppendOutcome.Unknown(failure)
    }

    /**
     * [stream]'s document in [partition], its sequence still to be set: encoded before it is written, so a stream
     * MongoDB cannot store ([ExactBson]'s [IllegalArgumentException]) is refused alone, the failure its
     * [StorageRefusedException]. A document beyond MongoDB's size limit is only known when the driver writes it, and
     * [insert] refuses it then.
     */
    fun encode(partition: Int, stream: EventStreamRecord, transport: ByteArray?): Result<Document> = try {
        Result.success(documents.documentOf(partition, stream, transport))
    } catch (refused: IllegalArgumentException) {
        Result.failure(checkNotNull(refusalOf(stream, refused)))
    }

    /**
     * [AppendOutcome.AlreadyCommitted] when [stream]'s request is committed, else [conflict]: a retry of
     * one request at one version collides on both keys, and the version is compared first.
     */
    fun duplicateOr(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        conflict: AppendOutcome.Conflict,
        deadline: AppendDeadline,
    ): AppendOutcome =
        lookups.requestIn(collection, stream.ref, stream.requestId, deadline)?.let(::heldBy) ?: conflict
}

/** Whether a duplicate key [message] is the position's: another writer's entry, or a placeholder, took it. */
internal fun isPositionTaken(message: String): Boolean =
    message.substringBefore(DUP_KEY).contains(POSITION_INDEX)

/** Whether a duplicate key [message] is the request key's: another stream of the same request took it. */
internal fun isRequestKey(message: String): Boolean =
    message.substringBefore(DUP_KEY).contains(REQUEST_INDEX)

/** Projection for [MongoLogAppender.previousOf]: version and sequence alone, without `_id` or payload fields. */
private val PREVIOUS_PROJECTION = Projections.fields(Projections.include(VERSION, SEQUENCE), Projections.excludeId())

/** Marks the start of the quoted duplicate key values in a MongoDB `E11000` message, after the index name. */
private const val DUP_KEY = "dup key:"

/** How long a warning of a collection that refused a stream's insert for want of a grant holds: a minute. */
private val UNGRANTED_REPEAT = 1.minutes

// The log's category, which the placeholders' lines keep.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)
