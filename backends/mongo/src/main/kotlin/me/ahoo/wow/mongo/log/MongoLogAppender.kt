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
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_UNKNOWN
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.MAX_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.POSITION_INDEX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.StoreCallMarks
import org.bson.BsonMaximumSizeExceededException
import org.bson.Document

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
    /**
     * [stream] alone; [exact] when its command runs without the partition's lease ([MongoSequencer.allocate]). Its
     * round trips, the placeholders included, are within [deadline], the call's.
     */
    fun appendNow(
        stream: EventStreamRecord,
        transport: ByteArray?,
        exact: Boolean,
        deadline: AppendDeadline,
    ): AppendOutcome {
        require(stream.ref.type.context == context) { "${stream.ref} is not in context $context." }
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
            insert(collection, stream, document, allocation, deadline)?.let { return it }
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
            .projection(Projections.include(VERSION, SEQUENCE))
            .limit(1)
            .first()
        marks?.lookedUp(System.nanoTime() - looking)
        latest ?: return null
        lastSequences[stream.ref] = LastSequence(latest.getInteger(VERSION), latest.getLong(SEQUENCE))
        return latest.getLong(SEQUENCE).takeIf { latest.getInteger(VERSION) == stream.version - 1 }
    }

    /**
     * Inserts [document] at [allocation]'s sequence, after closing the block it replaced: the outcome, or null when the
     * position was taken (the block was sealed). A sequence the stream did not take gets its placeholder, unless the
     * outcome is unknown and the stream landed.
     */
    private fun insert(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        document: Document,
        allocation: MongoSequencer.Allocation,
        deadline: AppendDeadline,
    ): AppendOutcome? {
        val partition = allocation.partition
        val sequence = allocation.sequence
        document[SEQUENCE] = sequence
        document[ID] = positionId(partition, sequence)
        val outcome = try {
            allocation.closing?.let { placeholders.close(it, deadline) }
            deadline.of(collection.appends).insertOne(document)
            sequencer.settle(partition, sequence)
            lastSequences[stream.ref] = LastSequence(stream.version, sequence)
            return AppendOutcome.Committed(LogPosition(partition, sequence))
        } catch (tooLarge: BsonMaximumSizeExceededException) {
            // The driver refused the document before sending it.
            AppendOutcome.Rejected(tooLarge)
        } catch (failure: MongoException) {
            if (failure.isDuplicateKey() && isPositionTaken(failure.message.orEmpty())) {
                sequencer.abandon(partition, sequence)
                // Settled once a majority holds what took it, a seal's placeholder that may yet be rolled back (#6745).
                placeholders.taken(collection, partition, sequence, deadline)
                return null
            }
            try {
                outcomeOf(failure, collection, stream, deadline)
            } catch (thrown: MongoException) {
                placeholders.fill(collection, partition, sequence, GAP_FAILED, deadline)
                throw thrown
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever else failed, the sequence is filled before it is thrown.
            failure: RuntimeException,
        ) {
            placeholders.fill(collection, partition, sequence, GAP_FAILED, deadline)
            throw failure
        }
        lastSequences.remove(stream.ref)
        val reason = if (outcome is AppendOutcome.Unknown) GAP_UNKNOWN else GAP_FAILED
        placeholders.fill(collection, partition, sequence, reason, deadline)
        return if (outcome is AppendOutcome.Conflict) duplicateOr(collection, stream, outcome, deadline) else outcome
    }

    /**
     * The outcome of [stream]'s insert that failed with [failure]. A duplicate key is a conflict or a duplicate
     * request; a document beyond the size limit is refused; a write whose result the driver does not know (a timeout,
     * a failed socket) is unknown; any other failure the server answered wrote nothing and is thrown,
     * so the command is answered with the storage error.
     */
    private fun outcomeOf(
        failure: MongoException,
        collection: AggregateCollection,
        stream: EventStreamRecord,
        deadline: AppendDeadline,
    ) =
        when {
            MongoFailures.isTooLarge(failure) -> AppendOutcome.Rejected(failure)
            MongoFailures.isWriteUnknown(failure) -> AppendOutcome.Unknown(failure)
            !failure.isDuplicateKey() -> throw failure
            failure.message.orEmpty().contains(REQUEST_KEY) ->
                lookups.requestIn(collection, stream.ref, stream.requestId, deadline)
                    ?.let { AppendOutcome.AlreadyCommitted(it) } ?: AppendOutcome.Unknown(failure)

            else -> AppendOutcome.Conflict(lookups.currentVersion(collection, stream.ref, deadline))
        }

    /**
     * [stream]'s document in [partition], its sequence still to be set: encoded before it is written, so a stream
     * MongoDB cannot store ([ExactBson]'s [IllegalArgumentException]) is refused alone. A document
     * beyond MongoDB's size limit is only known when the driver writes it, and [insert] refuses it then.
     */
    fun encode(partition: Int, stream: EventStreamRecord, transport: ByteArray?): Result<Document> = try {
        Result.success(documents.documentOf(partition, stream, transport))
    } catch (refused: IllegalArgumentException) {
        Result.failure(refused)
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
        lookups.requestIn(collection, stream.ref, stream.requestId, deadline)?.let { AppendOutcome.AlreadyCommitted(it) }
            ?: conflict
}

/** Whether a duplicate key [message] is the position's: another writer's entry, or a placeholder, took it. */
internal fun isPositionTaken(message: String): Boolean = message.contains(POSITION_INDEX)
