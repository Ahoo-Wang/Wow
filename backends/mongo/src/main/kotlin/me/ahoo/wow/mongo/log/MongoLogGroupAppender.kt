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

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoException
import com.mongodb.WriteError
import com.mongodb.client.model.Filters
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.client.model.Projections
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_UNKNOWN
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.mongo.log.MongoLogDocuments.Companion.APPEND_ID
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.notAppendedAfter
import org.bson.BsonMaximumSizeExceededException
import org.bson.Document
import org.bson.RawBsonDocument
import org.bson.conversions.Bson

/**
 * The group appends of a context's log on MongoDB: one ordered `insertMany` per aggregate collection, each stream's
 * outcome as [MongoEventLog.appendAll] gives it, a stream appended again alone through [single], and a placeholder for
 * each sequence no stream took ([MongoLogPlaceholders]), so the tail never waits on one.
 */
internal class MongoLogGroupAppender(
    private val single: MongoLogAppender,
    private val sequencer: MongoSequencer,
    private val collections: MongoLogCollections,
    private val lookups: MongoLogLookups,
    private val lastSequences: LastSequences,
    private val placeholders: MongoLogPlaceholders,
) {
    /** One stream of a group, encoded, at the sequence allocated to it. */
    private class Member(
        val index: Int,
        val stream: EventStreamRecord,
        val collection: AggregateCollection,
        val document: Document,
        val sequence: Long,
    ) {
        /**
         * Whether an insert that was sent carried it and found its position taken, which leaves it without an outcome.
         * From then on it is never [AppendOutcome.Unwritable].
         */
        var sent = false
    }

    /**
     * [streams] encoded and sequenced, each in its partition, then inserted with one ordered `insertMany` per
     * collection: a group no store refuses costs one write per collection, whatever its aggregates' chains. A stream
     * the store refuses (a version another node took, a request committed before) stops its aggregate, whose later
     * streams are not tried; the streams of other aggregates the insert did not reach are inserted again, each
     * aggregate's next stream unordered and its later ones ordered after it ([insertAll]), so the refusal costs them
     * no write of their own. An aggregate's later streams follow the sequence its previous one in the group took, and
     * are not appended once one did not commit ([EventLog.appendAll]). The sequences no stream took get their
     * placeholders with one write per collection.
     *
     * [exact] when the group's commands run without their partitions' leases ([MongoSequencer.allocate]). Every round
     * trip of the call, its streams appended again alone included, is within [deadline], the call's.
     */
    fun appendGroup(streams: List<Append>, exact: Boolean, deadline: AppendDeadline): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        val members = prepare(streams, outcomes, exact, deadline)
        insertMembers(members, outcomes, deadline)
        val sent = members.filter { it.sent }.mapTo(HashSet()) { it.index }
        // A member whose position was taken (its block sealed), one after it of its aggregate, or one an insert cut in
        // batches surely did not write, has no outcome yet: it is appended again, alone, in order, unless one of its
        // aggregate's did not commit. Once one of them finds the store out of reach, those after it are not tried:
        // each would wait for the store again.
        val failed = HashMap<AggregateRef, AppendOutcome>()
        var outage: StorageUnavailableException? = null
        return outcomes.mapIndexed { index, outcome ->
            val stream = streams[index].stream
            // Behind a stream that did not commit, one the same write may have carried keeps its own outcome (#8038).
            failed[stream.ref]?.let { if (!outcome.mayHaveCommitted()) return@mapIndexed it }
            val settled = outcome ?: outage?.let { failedWith(it, index in sent) }
                ?: single.appendNow(stream, streams[index].transport, exact, deadline, sentBefore = index in sent)
                    .also { outage = outageOf(it) }
            if (settled is AppendOutcome.Committed) {
                // Committed behind one of its aggregate left unknown: the next follows it, not the one before.
                failed.remove(stream.ref)
            } else {
                failed[stream.ref] = settled as? AppendOutcome.Unwritable ?: notAppendedAfter(stream, settled)
            }
            settled
        }
    }

    /**
     * [streams] encoded and sequenced, each in its partition: the members to insert, the outcomes of those refused
     * before in [outcomes]. No member is tried yet, so when a step fails (a lookup, a reservation), each sequence
     * allotted is filled, so that the tail never waits at one, and every stream without an outcome is
     * [AppendOutcome.Unwritable] with that failure: there is no member to insert.
     */
    private fun prepare(
        streams: List<Append>,
        outcomes: Array<AppendOutcome?>,
        exact: Boolean,
        deadline: AppendDeadline,
    ): List<Member> {
        val failed = HashMap<AggregateRef, AppendOutcome>()
        val previous = HashMap<AggregateRef, Long>()
        val members = ArrayList<Member>(streams.size)
        try {
            streams.forEachIndexed { index, entry ->
                val stream = entry.stream
                val transport = entry.transport
                failed[stream.ref]?.let {
                    outcomes[index] = it
                    return@forEachIndexed
                }
                val collection = collections.of(stream.ref.type)
                val partition = lookups.partitionOf(stream.ref)
                val document = single.encode(partition, stream, transport).getOrElse {
                    outcomes[index] = AppendOutcome.Rejected(it)
                    failed[stream.ref] = notAppendedAfter(stream, AppendOutcome.Rejected(it))
                    return@forEachIndexed
                }
                val after = previous[stream.ref] ?: single.previousOf(collection, stream, deadline) ?: run {
                    val conflict = AppendOutcome.Conflict(lookups.currentVersion(collection, stream.ref, deadline))
                    outcomes[index] = single.duplicateOr(collection, stream, conflict, deadline)
                    failed[stream.ref] = notAppendedAfter(stream, checkNotNull(outcomes[index]))
                    return@forEachIndexed
                }
                val allocation = sequencer.allocate(
                    partition,
                    collection.name,
                    after,
                    exact,
                    deadline,
                ) { collections.known().map { it.name } }
                document[SEQUENCE] = allocation.sequence
                document[ID] = positionId(partition, allocation.sequence)
                previous[stream.ref] = allocation.sequence
                members += Member(index, stream, collection, document, allocation.sequence)
                allocation.closing?.let { placeholders.close(it, deadline) }
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever failed, no member was tried: each is filled.
            failure: RuntimeException,
        ) {
            Gaps(deadline).apply { members.forEach { add(it, GAP_FAILED) } }.write()
            val unwritable = AppendOutcome.Unwritable(MongoFailures.translate(failure))
            outcomes.indices.forEach { if (outcomes[it] == null) outcomes[it] = unwritable }
            return emptyList()
        }
        return members
    }

    /** What a member with no outcome is once [cause] ends the call's tries: unknown when an insert of it was [sent]. */
    private fun failedWith(cause: Throwable, sent: Boolean): AppendOutcome =
        if (sent) AppendOutcome.Unknown(cause) else AppendOutcome.Unwritable(cause)

    /** The store out of reach that [outcome] says, if any. */
    private fun outageOf(outcome: AppendOutcome): StorageUnavailableException? = when (outcome) {
        is AppendOutcome.Unwritable -> outcome.cause
        is AppendOutcome.Unknown -> outcome.cause
        else -> null
    } as? StorageUnavailableException

    /** Whether this outcome's stream may be in the log. */
    private fun AppendOutcome?.mayHaveCommitted(): Boolean =
        this is AppendOutcome.Committed || this is AppendOutcome.Unknown

    /**
     * Inserts [members] into [outcomes], each collection's with [insertAll]. The placeholders are written once the
     * inserts are done. An insert that fails having written nothing ends them: the members not tried by then are
     * [AppendOutcome.Unwritable] with that failure, and so is every other without an outcome while none may have
     * committed, or unknown when an insert before it was sent with it ([Member.sent]); what the inserts before it
     * answered stands.
     */
    private fun insertMembers(members: List<Member>, outcomes: Array<AppendOutcome?>, deadline: AppendDeadline) {
        val gaps = Gaps(deadline)
        try {
            members.groupBy { it.collection }.forEach { (collection, group) ->
                insertAll(collection, group, outcomes, gaps, deadline)
            }
        } catch (
            // An insert throws only what surely wrote nothing ([failedCall]).
            @Suppress("TooGenericExceptionCaught")
            failure: RuntimeException,
        ) {
            // No member without an outcome lands now.
            val without = members.filter { outcomes[it.index] == null }
            val untried = without.filter { it !in gaps }
            untried.forEach { gaps.add(it, GAP_FAILED) }
            // While nothing of the call may have committed, the failure is each one's, so that a store that takes
            // nothing is not asked again a stream at a time. Once something may have, those in [gaps] before this (held
            // behind one of their aggregate that did not commit, or read as not landed) keep no outcome, and are
            // answered or appended as such ([appendGroup]). Of the others, not tried or their position taken, one has
            // the failure only when no member of its aggregate before it lacks an outcome: the later ones follow it.
            val failed = if (outcomes.none { it.mayHaveCommitted() }) {
                without
            } else {
                untried.intersect(without.distinctBy { it.stream.ref }.toSet())
            }
            val cause = MongoFailures.translate(failure)
            failed.forEach { outcomes[it.index] = failedWith(cause, it.sent) }
        }
        gaps.write()
    }

    /**
     * Inserts [group], members of one collection, into [outcomes]: all of them with one ordered `insertMany`, which
     * stops at its first failure. A member that did not commit stops its aggregate: its later members are not tried,
     * and their sequences take placeholders. The members of other aggregates the insert did not reach go on in two
     * rounds: each aggregate's next member with one unordered `insertMany`, so a refusal there fails alone, then the
     * later members of the aggregates whose next one landed, ordered again. Each failure of an ordered insert stops an
     * aggregate, so the rounds end: a refusal at an aggregate's first stream, a stale state's conflict, costs the others
     * two more writes, never one each.
     */
    private fun insertAll(
        collection: AggregateCollection,
        group: List<Member>,
        outcomes: Array<AppendOutcome?>,
        gaps: Gaps,
        deadline: AppendDeadline,
    ) {
        var pending = group
        var ordered = true
        while (pending.isNotEmpty()) {
            val tried = if (ordered) pending else pending.distinctBy { it.stream.ref }
            val stopped = HashSet<AggregateRef>()
            val reached = HashSet<Int>()
            insertCall(collection, tried, ordered, gaps, deadline).forEach { (member, outcome) ->
                outcomes[member.index] = outcome
                reached += member.index
                if (outcome !is AppendOutcome.Committed) stopped += member.stream.ref
            }
            val (held, next) = pending.filter { it.index !in reached }.partition { it.stream.ref in stopped }
            held.forEach { gaps.add(it, GAP_FAILED) }
            pending = next
            ordered = !ordered
        }
    }

    /**
     * Inserts [members] of one collection with one `insertMany`, [ordered] or not: the outcome of each member it
     * reached, none for a member whose position was taken or that an insert cut in batches surely did not write. An
     * ordered insert reaches the members up to its first failure, an unordered one all of them. Each member that did
     * not land adds its sequence to [gaps].
     */
    private fun insertCall(
        collection: AggregateCollection,
        members: List<Member>,
        ordered: Boolean,
        gaps: Gaps,
        deadline: AppendDeadline,
    ): List<Pair<Member, AppendOutcome?>> {
        val failures: Map<Int, WriteError> = try {
            deadline.of(collection.appends)
                .insertMany(members.map { it.document }, InsertManyOptions().ordered(ordered))
            emptyMap()
        } catch (bulk: MongoBulkWriteException) {
            if (bulk.writeConcernError != null) {
                return members.map { it to unknown(it, bulk, gaps) }
            }
            bulk.writeErrors.associateBy { it.index }
        } catch (tooLarge: BsonMaximumSizeExceededException) {
            // A document beyond the size limit, which the driver refuses as it reaches it, after the batches before it
            // went: a member that landed is committed, the others are appended alone, so it fails alone.
            return landedOf(collection, members, gaps, deadline, thrown = null)
        } catch (failure: MongoException) {
            // The server's refusal of the whole insert for a document's size names none: as the driver's, above.
            if (MongoFailures.isTooLarge(failure)) return landedOf(collection, members, gaps, deadline, thrown = null)
            if (MongoFailures.isWriteUnknown(failure)) return members.map { it to unknown(it, failure, gaps) }
            return failedCall(collection, members, gaps, deadline, failure)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any other out of the insert call, by the same rule (#8079).
            failure: RuntimeException,
        ) {
            return failedCall(collection, members, gaps, deadline, failure)
        }
        // Ordered, the insert stopped at its first failure: the members after it were not tried.
        val reached = if (ordered) (failures.keys.minOrNull()?.plus(1) ?: members.size) else members.size
        return members.take(reached).mapIndexed { at, member ->
            member to outcomeOf(collection, member, failures[at], gaps, deadline)
        }
    }

    /**
     * The outcomes of [members] after their `insertMany` failed with [failure], whose write is not unknown on its face.
     * Above the split gate, a later batch's failure, thrown alone, leaves the batches before it written (#8068): what
     * landed is read ([landedOf]). Under it, one batch: [failure] is thrown when it surely applied nothing
     * ([MongoFailures.wroteNothing]). On either side of the gate, a failure that may hide an attempt that was applied
     * leaves each member not known to have landed unknown (#8079).
     */
    private fun failedCall(
        collection: AggregateCollection,
        members: List<Member>,
        gaps: Gaps,
        deadline: AppendDeadline,
        failure: RuntimeException,
    ): List<Pair<Member, AppendOutcome?>> {
        if (maySplit(collection, members)) return landedOf(collection, members, gaps, deadline, thrown = failure)
        if (MongoFailures.wroteNothing(failure)) throw failure
        return members.map { it to unknown(it, failure, gaps) }
    }

    /**
     * The outcomes of [members] after an `insertMany` the driver may have sent in several batches failed part way, the
     * batches before the failure written. Their positions are read with one `find`, and only when it fails one a
     * member: a member that landed is committed, and one whose own read fails, or finds a stream there that names no
     * append ([isStreamOf]), is unknown with that failure. [thrown], null when a document's size was refused, which
     * wrote none of its batch, decides the members not read as landed:
     * - when it is null, or surely applied nothing ([MongoFailures.wroteNothing]), none of them is in the log, and each
     *   is appended again alone; but when no batch landed and every read answered, [thrown] is thrown again;
     * - when it may hide an attempt that was applied, each of them is unknown, whether or not a batch before landed
     *   (#8079): the read, a majority's, misses an attempt the primary applied whose retry's refusal hid it, and so
     *   would the lookup after the duplicate key that appending it again alone would meet, which answers a conflict for
     *   a stream the log holds.
     */
    private fun landedOf(
        collection: AggregateCollection,
        members: List<Member>,
        gaps: Gaps,
        deadline: AppendDeadline,
        thrown: RuntimeException?,
    ): List<Pair<Member, AppendOutcome?>> {
        val read = try {
            landed(collection, members, deadline)
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") // Read again, a member at a time.
            failure: RuntimeException,
        ) {
            null
        }
        val unproven = thrown?.takeUnless(MongoFailures::wroteNothing)
        var written = false
        val outcomes = members.map { member ->
            val landed = try {
                read?.contains(member.index) ?: landed(collection, member, deadline)
            } catch (
                @Suppress("TooGenericExceptionCaught") // A member before it may have committed: never thrown.
                failure: RuntimeException,
            ) {
                written = true
                return@map member to unknown(member, failure, gaps)
            }
            when {
                landed -> {
                    written = true
                    member to outcomeOf(collection, member, null, gaps, deadline)
                }
                // An aggregate's members come in version order: this also drops what one before it that landed left as
                // the aggregate's last sequence.
                unproven != null -> member to unknown(member, unproven, gaps)
                else -> {
                    gaps.add(member, GAP_FAILED)
                    member to null
                }
            }
        }
        if (thrown != null && unproven == null && !written) throw thrown
        return outcomes
    }

    /**
     * Whether the driver may have sent [members]' `insertMany` in more than one batch, so that a later batch's failure,
     * which it throws alone, leaves the batches before it written: more than one member, and more of them than
     * [SPLIT_MEMBERS] or more encoded bytes than [SPLIT_BYTES]. Both are below every limit at which the driver cuts a
     * batch against a MongoDB server: the batch count a connection falls back to (512), and the message size past
     * which it cuts an insert's documents, the server's largest document (16 MiB), or 2 MiB on a client that encrypts.
     * A server that answers a `maxWriteBatchSize` under 512, which no MongoDB server does, has the driver cut below
     * them, and a later batch's failure is then answered as a single batch's, with no read. The documents are encoded
     * only here, once the insert failed.
     */
    private fun maySplit(collection: AggregateCollection, members: List<Member>): Boolean {
        if (members.size <= 1) return false
        if (members.size > SPLIT_MEMBERS) return true
        val codec = collection.log.codecRegistry.get(Document::class.java)
        var bytes = 0L
        return members.any { member ->
            bytes += RawBsonDocument(member.document, codec).byteBuffer.remaining()
            bytes > SPLIT_BYTES
        }
    }

    /**
     * [member]'s outcome after its insert, which failed with [error] when there is one; its sequence goes to [gaps]
     * when it holds no stream. The lookup of a refused member's request or version that fails leaves its outcome
     * unknown: what holds the key may be the request's own stream, and the insert may have committed the members before
     * it, whose outcomes a throw would lose.
     */
    private fun outcomeOf(
        collection: AggregateCollection,
        member: Member,
        error: WriteError?,
        gaps: Gaps,
        deadline: AppendDeadline,
    ): AppendOutcome? {
        val partition = lookups.partitionOf(member.stream.ref)
        val stream = member.stream
        if (error == null) {
            sequencer.settle(partition, member.sequence)
            lastSequences[stream.ref] = LastSequence(stream.version, member.sequence)
            return AppendOutcome.Committed(LogPosition(partition, member.sequence))
        }
        if (error.category == ErrorCategory.DUPLICATE_KEY && isPositionTaken(error.message)) {
            member.sent = true
            sequencer.abandon(partition, member.sequence)
            return null
        }
        lastSequences.remove(stream.ref)
        gaps.add(member, GAP_FAILED)
        return try {
            refusedOutcome(collection, stream, error, deadline)
        } catch (
            @Suppress("TooGenericExceptionCaught") // A member before it may have committed: never thrown.
            failure: RuntimeException,
        ) {
            AppendOutcome.Unknown(failure)
        }
    }

    /**
     * The outcome of [stream], which its insert refused with [error]: refused for good when its document is beyond the
     * size limit ([MongoLogAppender.refused]), looked up when a key refused it.
     */
    private fun refusedOutcome(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        error: WriteError,
        deadline: AppendDeadline,
    ): AppendOutcome {
        val failure = MongoException(error.code, error.message)
        return single.refused(stream, failure) ?: when {
            error.category != ErrorCategory.DUPLICATE_KEY -> AppendOutcome.Unknown(failure)
            isRequestKey(error.message) ->
                lookups.requestIn(collection, stream.ref, stream.requestId, deadline)
                    ?.let(::heldBy)
                    ?: AppendOutcome.Unknown(failure)

            else -> single.versionRefused(collection, stream, failure, deadline)
        }
    }

    /**
     * The indexes of [members] whose streams are at their positions, read with one `find`. A stream there that names no
     * append ([isStreamOf]) fails the read of all, and each member is then read alone ([landedOf]).
     */
    private fun landed(collection: AggregateCollection, members: List<Member>, deadline: AppendDeadline): Set<Int> {
        val positions = members.associateBy { positionId(lookups.partitionOf(it.stream.ref), it.sequence) }
        val partitions = members.map { lookups.partitionOf(it.stream.ref) }.distinct()
        val found = deadline.of(collection.committed)
            .find(Filters.and(Filters.`in`(PARTITION, partitions), Filters.`in`(ID, positions.keys)))
            .projection(LANDED_PROJECTION)
            .associateBy { it.getLong(ID) }
        return positions.filter { (id, member) -> found[id].isStreamOf(member) }.values.mapTo(HashSet()) { it.index }
    }

    /** Whether [member]'s stream is at its position: the document there has its `appendId`. */
    private fun landed(collection: AggregateCollection, member: Member, deadline: AppendDeadline): Boolean {
        val partition = lookups.partitionOf(member.stream.ref)
        val position = Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.eq(ID, positionId(partition, member.sequence))
        )
        return deadline.of(collection.committed).find(position).projection(LANDED_PROJECTION).first().isStreamOf(member)
    }

    /**
     * Whether this document, the one at [member]'s position, is its stream: null and a placeholder ([GAP]) are none. A
     * stream there that names no append is refused by that field ([AppendIds.stored]), never told as another's: read as
     * not landed, [member] would be appended again, though the document may be its own.
     */
    private fun Document?.isStreamOf(member: Member): Boolean {
        if (this == null || containsKey(GAP)) return false
        val stored = AppendIds.stored(this[APPEND_ID] as? String, APPEND_ID) {
            "The stream of ${member.stream.ref}@${member.stream.version}"
        }
        return stored == member.stream.appendId
    }

    /**
     * [member]'s outcome when its round's write is unknown: its sequence goes to [gaps], whose placeholder the stream
     * keeps out if it landed.
     */
    private fun unknown(member: Member, failure: RuntimeException, gaps: Gaps): AppendOutcome {
        lastSequences.remove(member.stream.ref)
        gaps.add(member, GAP_UNKNOWN)
        return single.unknown(member.collection, failure)
    }

    /**
     * The sequences of a group that hold no stream, by collection: written as placeholders with one unordered
     * `insertMany` per collection ([fillAll]) once the group's inserts are done.
     */
    private inner class Gaps(private val deadline: AppendDeadline) {
        private val byCollection = LinkedHashMap<AggregateCollection, MutableList<MongoLogPlaceholders.Gap>>()
        private val members = HashSet<Int>()

        operator fun contains(member: Member): Boolean = member.index in members

        fun add(member: Member, reason: String) {
            members += member.index
            val gap = MongoLogPlaceholders.Gap(lookups.partitionOf(member.stream.ref), member.sequence, reason)
            byCollection.getOrPut(member.collection) { ArrayList() } += gap
        }

        fun write() {
            byCollection.forEach { (collection, gaps) -> placeholders.fillAll(collection, gaps, deadline) }
            byCollection.clear()
        }
    }
}

/**
 * The members of an `insertMany` past which the driver may cut it in batches: the batch count a connection falls back
 * to when a server does not give `maxWriteBatchSize` (`ConnectionDescription`, 512); MongoDB servers give 100,000.
 */
private const val SPLIT_MEMBERS = 512

/**
 * The encoded bytes of an `insertMany`'s documents past which the driver may cut it in batches, half the least size
 * at which it cuts one: 2 MiB on a client that encrypts (`CryptConnection`), the server's largest document (16 MiB)
 * otherwise (`CommandMessage` writes an insert's documents up to it), leaving room for the command itself.
 */
private const val SPLIT_BYTES = 1L shl 20

/** What tells whose the document at a position is: the append of a stream, or the reason of a placeholder. */
private val LANDED_PROJECTION: Bson = Projections.include(APPEND_ID, GAP)
