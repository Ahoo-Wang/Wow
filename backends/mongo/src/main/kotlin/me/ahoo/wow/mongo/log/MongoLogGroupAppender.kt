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
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_UNKNOWN
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.notAppendedAfter
import me.ahoo.wow.spi.store.StoreCallMarks
import org.bson.BsonMaximumSizeExceededException
import org.bson.Document
import org.bson.RawBsonDocument

/**
 * The group appends of a context's log on MongoDB: one ordered bulk write per aggregate collection, of each stream's
 * write ([MongoLogWrites]), each stream's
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
    )

    /**
     * [streams] encoded and sequenced, each in its partition, then written with one ordered bulk write per
     * collection: a group no store refuses costs one write per collection, whatever its aggregates' chains. A stream
     * the store refuses (a version another node took, a request committed before) stops its aggregate, whose later
     * streams are not tried; the streams of other aggregates the write did not reach are written again, each
     * aggregate's next stream unordered and its later ones ordered after it ([insertAll]), so the refusal costs them
     * no write of their own. An aggregate's later streams follow the sequence its previous one in the group took, and
     * are not appended once one did not commit ([EventLog.appendAll]). The sequences no stream took get their
     * placeholders with one write per collection.
     *
     * [marks], when the call is clocked: sent once every stream's document is built and sequenced, before the first
     * insert, and read after the last insert or placeholder; the streams appended again alone after it are its release.
     * [exact] when the group's commands run without their partitions' leases ([MongoSequencer.allocate]). Every round
     * trip of the call, its streams appended again alone included, is within [deadline], the call's.
     */
    fun appendGroup(
        streams: List<Append>,
        marks: StoreCallMarks?,
        exact: Boolean,
        deadline: AppendDeadline,
    ): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        val members = prepare(streams, outcomes, marks, exact, deadline)
        marks?.sent()
        insertMembers(members, outcomes, deadline)
        marks?.read()
        // A member whose position was taken (its block sealed), one after it of its aggregate, or one a too-large
        // document's insert did not reach, has no outcome yet: it is appended again, alone, in order, unless one of
        // its aggregate's did not commit. Once a stream of the call may have committed, a failure here, whatever its
        // class, is not thrown: that stream and those not tried after it are unknown ([EventLog.appendAll], #6747).
        val failed = HashMap<AggregateRef, AppendOutcome>()
        var written = outcomes.any { it.mayHaveCommitted() }
        var stopped: RuntimeException? = null
        return outcomes.mapIndexed { index, outcome ->
            val stream = streams[index].stream
            val transport = streams[index].transport
            // Behind a stream that did not commit, one the same write may have carried keeps its own outcome (#8038).
            failed[stream.ref]?.let { if (!outcome.mayHaveCommitted()) return@mapIndexed it }
            val settled = outcome ?: stopped?.let { AppendOutcome.Unknown(it) } ?: try {
                single.appendNow(stream, transport, exact, deadline)
            } catch (
                @Suppress("TooGenericExceptionCaught") // A closed client's, or the sealed blocks' limit, as the driver's.
                failure: RuntimeException,
            ) {
                if (!written) throw failure
                stopped = failure
                AppendOutcome.Unknown(failure)
            }
            written = written || settled.mayHaveCommitted()
            if (settled is AppendOutcome.Committed) {
                // Committed behind one of its aggregate left unknown: the next follows it, not the one before.
                failed.remove(stream.ref)
            } else {
                failed[stream.ref] = notAppendedAfter(stream, settled)
            }
            settled
        }
    }

    /**
     * [streams] encoded and sequenced, each in its partition: the members to insert, the outcomes of those refused
     * before in [outcomes]. No member is tried yet, so when a step fails (a lookup, a reservation), each sequence
     * allotted is filled before the failure is thrown, and the tail never waits at one.
     */
    private fun prepare(
        streams: List<Append>,
        outcomes: Array<AppendOutcome?>,
        marks: StoreCallMarks?,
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
                val document = encode(partition, stream, transport, marks).getOrElse {
                    outcomes[index] = AppendOutcome.Rejected(it)
                    failed[stream.ref] = notAppendedAfter(stream, AppendOutcome.Rejected(it))
                    return@forEachIndexed
                }
                val after = previous[stream.ref] ?: single.previousOf(collection, stream, deadline, marks) ?: run {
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
            throw failure
        }
        return members
    }

    /** Whether this outcome's stream may be in the log: a call that has one no longer throws ([EventLog.appendAll]). */
    private fun AppendOutcome?.mayHaveCommitted(): Boolean =
        this is AppendOutcome.Committed || this is AppendOutcome.Unknown

    /**
     * Inserts [members] into [outcomes], each collection's with [insertAll]. The placeholders are written once the
     * inserts are done, or before a failure the store answered is thrown, for every member without an outcome then.
     * It is thrown only while no member may have committed: once one did (an earlier collection's, or an earlier
     * round's), the members without an outcome are [AppendOutcome.Unknown] instead ([EventLog.appendAll]).
     */
    private fun insertMembers(members: List<Member>, outcomes: Array<AppendOutcome?>, deadline: AppendDeadline) {
        val gaps = Gaps(deadline)
        try {
            members.groupBy { it.collection }.forEach { (collection, group) ->
                insertAll(collection, group, outcomes, gaps, deadline)
            }
        } catch (
            // Whatever failed, once a member may have committed it is not thrown.
            @Suppress("TooGenericExceptionCaught")
            failure: RuntimeException,
        ) {
            // The insert that failed wrote nothing: no member without an outcome lands now. Those already in [gaps]
            // (held behind one of their aggregate that did not commit, or read as not landed) no write carried: they
            // keep no outcome, answered as such ([appendGroup]). Of the others, not tried or their position taken,
            // one is unknown only when no member of its aggregate before it lacks an outcome: the later ones keep
            // none, answered behind the first.
            val firsts = members.filter { outcomes[it.index] == null }.distinctBy { it.stream.ref }.toSet()
            val untried = members.filter { outcomes[it.index] == null && it !in gaps }
            untried.forEach { gaps.add(it, GAP_FAILED) }
            gaps.write()
            if (outcomes.none { it.mayHaveCommitted() }) throw failure
            untried.filter { it in firsts }.forEach { outcomes[it.index] = AppendOutcome.Unknown(failure) }
            return
        }
        gaps.write()
    }

    /**
     * Writes [group], members of one collection, into [outcomes]: all of them with one ordered bulk write, which
     * stops at its first failure. A member that did not commit stops its aggregate: its later members are not tried,
     * and their sequences take placeholders. The members of other aggregates the write did not reach go on in two
     * rounds: each aggregate's next member with one unordered bulk write, so a refusal there fails alone, then the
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
     * Writes [members] of one collection with one bulk write, [ordered] or not: the outcome of each member it
     * reached, none for a member whose position was taken or that a too-large document's insert did not reach. An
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
                .bulkWrite(members.map { MongoLogWrites.stream(it.document) }, BulkWriteOptions().ordered(ordered))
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
            if (MongoFailures.isWriteUnknown(failure)) return members.map { it to unknown(it, failure, gaps) }
            return failedCall(collection, members, gaps, deadline, failure)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any other out of the write call, by the same rule (#8079).
            failure: RuntimeException,
        ) {
            return failedCall(collection, members, gaps, deadline, failure)
        }
        // Ordered, the write stopped at its first failure: the members after it were not tried.
        val reached = if (ordered) (failures.keys.minOrNull()?.plus(1) ?: members.size) else members.size
        return members.take(reached).mapIndexed { at, member ->
            member to outcomeOf(collection, member, failures[at], gaps, deadline)
        }
    }

    /**
     * The outcomes of [members] after their bulk write failed with [failure], whose write is not unknown on its face.
     * Above the split gate, a later batch's failure, thrown alone, leaves the batches before it written (#8068): what
     * landed is read ([landedOf]). Under it, one batch, whose retry's refusal may hide an attempt that was applied: it
     * is thrown only when none was ([MongoFailures.wroteNothing]), each member unknown otherwise (#8079).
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
     * The outcomes of [members] after a bulk write the driver may have sent in several batches failed part way, the
     * batches before the failure written: a member that landed is committed, the others are appended again alone, and
     * one whose read fails is unknown. Their positions are read with one `find`, and only when it fails one a member,
     * so that a read that fails leaves unknown only its own member. [thrown], when a batch failed rather than a
     * document the driver refused before sending it, decides when no member landed. It is thrown again when it surely
     * applied nothing ([MongoFailures.wroteNothing]). Otherwise each member is unknown (#8079): the read, a majority's,
     * misses an attempt the primary applied whose retry's refusal hid it, and so would the lookup after the duplicate
     * key that appending it again alone would meet, which answers a conflict for it.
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
        var written = false
        var landedAny = false
        val missing = LinkedHashSet<Member>()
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
            if (landed) {
                written = true
                landedAny = true
                member to outcomeOf(collection, member, null, gaps, deadline)
            } else {
                missing += member
                member to null
            }
        }
        // A failed read leaves its own member unknown and shows nothing landed: the others are unknown too.
        if (thrown != null && !landedAny && !MongoFailures.wroteNothing(thrown)) {
            return outcomes.map { (member, outcome) ->
                if (member in missing) member to unknown(member, thrown, gaps) else member to outcome
            }
        }
        missing.forEach { gaps.add(it, GAP_FAILED) }
        if (thrown != null && !written) throw thrown
        return outcomes
    }

    /**
     * Whether the driver may have sent [members]' bulk write in more than one batch, so that a later batch's failure,
     * which it throws alone, leaves the batches before it written: more than one member, and more of them than
     * [SPLIT_MEMBERS] or more encoded bytes than [SPLIT_BYTES]. Both are below every limit at which the driver cuts a
     * batch against a MongoDB server: the batch count a connection falls back to (512), and the message size past
     * which it cuts a command's statements, the server's largest document (16 MiB), or 2 MiB on a client that encrypts;
     * a member's statement is its document and a filter and hint of a few hundred bytes, which [SPLIT_MEMBERS] of
     * them add well within the half of that size [SPLIT_BYTES] leaves.
     * A server that answers a `maxWriteBatchSize` under 512, which no MongoDB server does, has the driver cut below
     * them, and a later batch's failure is then answered as a single batch's, with no read. The documents are encoded
     * only here, once the write failed.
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
     * [member]'s outcome after its write, which failed with [error] when there is one; its sequence goes to [gaps]
     * when it holds no stream. The lookup of a refused member's request or version that fails leaves its outcome
     * unknown: the write may have committed the members before it, whose outcomes a throw would lose
     * ([EventLog.appendAll]).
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
            sequencer.abandon(partition, member.sequence)
            // Settled once a majority holds what took it, a seal's placeholder that may yet be rolled back (#6745).
            placeholders.taken(collection, partition, member.sequence, deadline)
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
     * The outcome of [stream], which its write refused with [error], looked up when a key refused it; unwritable when
     * its collection lost the version key its write names ([MongoLogCollections.lost]).
     */
    private fun refusedOutcome(
        collection: AggregateCollection,
        stream: EventStreamRecord,
        error: WriteError,
        deadline: AppendDeadline,
    ) =
        when {
            // The collection lost its keys under this node: the write wrote nothing, and its type is refused once.
            MongoFailures.isHintRefused(error) -> AppendOutcome.Unwritable(
                collections.lost(collection, VERSION_KEY, MongoException(error.code, error.message)),
            )
            error.code == MongoFailures.BSON_OBJECT_TOO_LARGE || error.code == MongoFailures.UPSERT_TOO_LARGE ->
                AppendOutcome.Rejected(
                    MongoException(error.code, error.message)
                )
            error.category != ErrorCategory.DUPLICATE_KEY -> AppendOutcome.Unknown(
                MongoException(error.code, error.message)
            )
            isRequestKey(error.message) ->
                lookups.requestIn(collection, stream.ref, stream.requestId, deadline)
                    ?.let(::heldBy)
                    ?: AppendOutcome.Unknown(MongoException(error.code, error.message))

            else -> single.versionRefused(collection, stream, MongoException(error.code, error.message), deadline)
        }

    /** The indexes of [members] whose streams are at their positions, read with one `find`. */
    private fun landed(collection: AggregateCollection, members: List<Member>, deadline: AppendDeadline): Set<Int> {
        val positions = members.associateBy { positionId(lookups.partitionOf(it.stream.ref), it.sequence) }
        val partitions = members.map { lookups.partitionOf(it.stream.ref) }.distinct()
        val found = deadline.of(collection.committed)
            .find(Filters.and(Filters.`in`(PARTITION, partitions), Filters.`in`(ID, positions.keys)))
            .projection(Projections.include(REQUEST_ID))
            .associate { it.getLong(ID) to it.getString(REQUEST_ID) }
        return positions.filter { (id, member) -> found[id] == member.stream.requestId }.values
            .mapTo(HashSet()) { it.index }
    }

    /** Whether [member]'s stream is at its position: the document there has its request. */
    private fun landed(collection: AggregateCollection, member: Member, deadline: AppendDeadline): Boolean {
        val partition = lookups.partitionOf(member.stream.ref)
        val position = Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.eq(ID, positionId(partition, member.sequence))
        )
        return deadline.of(collection.committed).find(position).projection(Projections.include(REQUEST_ID)).first()
            ?.getString(REQUEST_ID) == member.stream.requestId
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

    /** [encode], its time added to [marks] when the call is clocked. */
    private fun encode(
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
    ): Result<Document> {
        val started = if (marks == null) 0L else System.nanoTime()
        return single.encode(partition, stream, transport).also { marks?.encoded(System.nanoTime() - started) }
    }
}

/**
 * The members of a bulk write past which the driver may cut it in batches: the batch count a connection falls back
 * to when a server does not give `maxWriteBatchSize` (`ConnectionDescription`, 512); MongoDB servers give 100,000.
 */
private const val SPLIT_MEMBERS = 512

/**
 * The encoded bytes of a bulk write's documents past which the driver may cut it in batches, half the least size
 * at which it cuts one: 2 MiB on a client that encrypts (`CryptConnection`), the server's largest document (16 MiB)
 * otherwise (`CommandMessage` writes a command's statements up to it), leaving room for the command itself and each
 * statement's filter and hint.
 */
private const val SPLIT_BYTES = 1L shl 20
