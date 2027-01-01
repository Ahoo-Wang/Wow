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

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.client.result.InsertOneResult
import io.mockk.clearAllMocks
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_UNKNOWN
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.BsonMaximumSizeExceededException
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * A group's `insertMany` the driver may have cut in batches, a later one of which failed: what that failure proves
 * decides the members not read as landed. When it may hide an attempt that was applied, each is
 * [AppendOutcome.Unknown] and none is appended again, however many batches landed before it (#8079): appended again, a
 * stream the log holds would be answered as a conflict. When it surely applied nothing, each is appended again alone.
 */
class MongoLogGroupAppenderSplitTest {
    private val order = AggregateType("shop", "order")

    /**
     * One `insertMany` of a group: the documents it writes, from the first, each held as [stored] leaves it, before it
     * throws [failure].
     */
    private class Round(val landed: Int, val failure: RuntimeException, val stored: (Document) -> Document = { it })

    /** The group's inserts, in order. */
    private val rounds = ArrayDeque<Round>()

    /** What a majority holds of the collection. */
    private val held = ArrayList<Document>()

    /** The reads of the collection that fail, by their order in the test from 0. */
    private var failingReads = emptySet<Int>()
    private var reads = 0

    /** What each read of the collection asks of a document. */
    private val projections = ArrayList<Bson>()

    /** The requests inserted alone, in order. */
    private val alone = ArrayList<String>()

    /** The reason each sequence no stream took was filled with. */
    private val gaps = LinkedHashMap<Long, String>()

    private val readFailure = MongoException(QUOTA_EXCEEDED, "the read failed")

    private val appends = mockk<MongoCollection<Document>> {
        every { withTimeout(any(), any()) } returns this@mockk
        every { insertMany(any<List<Document>>(), any<InsertManyOptions>()) } answers {
            val round = rounds.removeFirst()
            held += firstArg<List<Document>>().take(round.landed).map(round.stored)
            throw round.failure
        }
        every { insertOne(any<Document>()) } answers {
            val document = firstArg<Document>()
            held += document
            alone += document.getString(MongoEventLog.REQUEST_ID)
            InsertOneResult.unacknowledged()
        }
    }

    private val committed = mockk<MongoCollection<Document>> {
        every { withTimeout(any(), any()) } returns this@mockk
        every { find(any<Bson>()) } answers {
            if (reads++ in failingReads) throw readFailure
            foundIn(held, firstArg()).also { found -> every { found.projection(capture(projections)) } returns found }
        }
    }

    /** The collection's own handle, whose codecs tell how many bytes an insert takes. */
    private val encoding = mockk<MongoCollection<Document>> {
        every { codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
    }

    private val collection = mockk<AggregateCollection> {
        every { name } returns "wow_log__shop__order"
        every { this@mockk.appends } returns this@MongoLogGroupAppenderSplitTest.appends
        every { this@mockk.committed } returns this@MongoLogGroupAppenderSplitTest.committed
        every { log } returns encoding
    }

    private val collections = mockk<MongoLogCollections> {
        every { of(order) } returns collection
        every { known() } returns listOf(collection)
    }

    private val lookups = mockk<MongoLogLookups> {
        every { partitionOf(any()) } returns 0
        every { currentVersion(any(), any(), any()) } returns 1
        every { requestIn(any(), any(), any(), any()) } returns null
    }

    private val sequencer = mockk<MongoSequencer>(relaxed = true) {
        var given = 0L
        every { allocate(any(), any(), any(), any(), any(), any()) } answers {
            MongoSequencer.Allocation(partition = 0, sequence = ++given, closing = null)
        }
    }

    private val lastSequences = LastSequences(LastSequences.LAST_SEQUENCES)

    private val placeholders = mockk<MongoLogPlaceholders>(relaxed = true) {
        every { fillAll(any(), any(), any()) } answers {
            secondArg<List<MongoLogPlaceholders.Gap>>().forEach { gaps[it.sequence] = it.reason }
        }
    }

    private val single = MongoLogAppender(
        context = order.context,
        partitions = 1,
        sequencer = sequencer,
        collections = collections,
        documents = MongoLogDocuments(order.context),
        lookups = lookups,
        lastSequences = lastSequences,
        placeholders = placeholders,
    )

    private val group = MongoLogGroupAppender(
        single = single,
        sequencer = sequencer,
        collections = collections,
        lookups = lookups,
        lastSequences = lastSequences,
        placeholders = placeholders,
    )

    /** The outcomes of [streams] appended as a group, the [rounds] of whose inserts run as given. */
    private fun appended(streams: List<EventStreamRecord>, vararg rounds: Round): List<AppendOutcome> {
        this.rounds.addAll(rounds)
        // What an earlier append saw of the chained aggregate, so that a test tells it was dropped.
        lastSequences[order.ref("t", CHAIN)] = LastSequence(0, 0)
        return group.appendGroup(
            streams.map { Append.of(it) },
            exact = false,
            deadline = AppendDeadline(60_000L),
        ).also {
            this.rounds.assert().describedAs("inserts not sent").isEmpty()
            clearMocks(appends, committed, answers = false)
        }
    }

    @AfterEach
    fun releaseRecordedCalls() {
        clearAllMocks()
        held.clear()
    }

    private fun chainLast(): LastSequence? = lastSequences[order.ref("t", CHAIN)]

    @Test
    fun `chained members of the batch an unproven failure ended are unknown, though the batch before it landed`() {
        val streams = singles(BATCH) + listOf(stream(CHAIN, 1), stream(CHAIN, 2))
        val refused = unproven()

        val outcomes = appended(streams, Round(BATCH, refused))

        outcomes.take(BATCH).forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        outcomes.drop(BATCH).forEach { (it as AppendOutcome.Unknown).cause.assert().isSameAs(refused) }
        gaps.assert().isEqualTo(mapOf(BATCH + 1L to GAP_UNKNOWN, BATCH + 2L to GAP_UNKNOWN))
        alone.assert().isEmpty()
        chainLast().assert().isNull()
        checkNotNull(lastSequences[streams.first().ref]).sequence.assert().isEqualTo(1L)
    }

    @Test
    fun `a member behind one of its aggregate that landed is unknown once an unproven failure ended its batch`() {
        // The chain's first version is the last of the batch that landed, its second in the one that failed.
        val streams = singles(BATCH - 1) + listOf(stream(CHAIN, 1), stream(CHAIN, 2))

        val outcomes = appended(streams, Round(BATCH, unproven()))

        (outcomes[BATCH - 1] as AppendOutcome.Committed).position.sequence.assert().isEqualTo(BATCH.toLong())
        outcomes[BATCH].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        gaps.assert().isEqualTo(mapOf(BATCH + 1L to GAP_UNKNOWN))
        alone.assert().isEmpty()
        // What landed is no longer the last known of its aggregate: the version after it may be in the log.
        chainLast().assert().isNull()
    }

    @Test
    fun `an unproven failure leaves what did not land unknown, the driver's or not, whatever landed`() {
        val defect = IllegalStateException("a defect")
        listOf(unproven() to 0, unproven() to 1, defect to 0, defect to 1).forEach { (failure, landed) ->
            val row = "$landed landed, then $failure"
            held.clear()
            gaps.clear()

            val outcomes = appended(listOf("a", "b", "c").map { large(stream(it, 1)) }, Round(landed, failure))

            outcomes.take(landed)
                .forEach { it.assert().describedAs(row).isInstanceOf(AppendOutcome.Committed::class.java) }
            outcomes.drop(landed)
                .forEach { (it as AppendOutcome.Unknown).cause.assert().describedAs(row).isSameAs(failure) }
            gaps.values.toList().assert().describedAs(row).hasSize(outcomes.size - landed).containsOnly(GAP_UNKNOWN)
            alone.assert().describedAs(row).isEmpty()
        }
    }

    /** What tells a member landed is its own append: its request may be another's commit, a placeholder is none. */
    @Test
    fun `a position another append of the request holds, or a placeholder, is not read as landed`() {
        val streams = listOf("a", "b", "c").map { large(stream(it, 1)) }
        val elsewhere = streams[0].copyWith(appendId = "append-elsewhere")
        held += MongoLogDocuments(order.context).documentOf(0, elsewhere, null)
            .append(MongoEventLog.ID, MongoEventLog.positionId(0, 1))
        held += Document(MongoEventLog.ID, MongoEventLog.positionId(0, 2))
            .append(MongoEventLog.PARTITION, 0)
            .append(MongoEventLog.GAP, GAP_FAILED)
        val refused = unproven()

        appended(streams, Round(0, refused))
            .forEach { (it as AppendOutcome.Unknown).cause.assert().isSameAs(refused) }

        // Again, at the next three positions, where the read of all of them fails and each is read alone.
        held.forEach { it[MongoEventLog.ID] = it.getLong(MongoEventLog.ID) + streams.size }
        failingReads = setOf(reads)
        appended(streams, Round(0, refused))
            .forEach { (it as AppendOutcome.Unknown).cause.assert().isSameAs(refused) }
        reads.assert().isGreaterThan(streams.size)
        alone.assert().isEmpty()
    }

    /** The document may be the member's own: read as not landed, the member would be appended again beside it. */
    @Test
    fun `a stream at the position that names no append is refused by the field, read with the others or alone`() {
        val streams = listOf("a", "b", "c").map { large(stream(it, 1)) }
        val unnamed = listOf<(Document) -> Document>(
            { Document(it).apply { remove(MongoLogDocuments.APPEND_ID) } },
            { Document(it).append(MongoLogDocuments.APPEND_ID, null) },
            { Document(it).append(MongoLogDocuments.APPEND_ID, "") },
            { Document(it).append(MongoLogDocuments.APPEND_ID, "  ") },
            { Document(it).append(MongoLogDocuments.APPEND_ID, 123) },
        )
        unnamed.forEachIndexed { at, stored ->
            listOf(true, false).forEach { together ->
                val row = "the document $at of these, read ${if (together) "with the others" else "alone"}"
                held.clear()
                gaps.clear()
                alone.clear()
                failingReads = if (together) emptySet() else setOf(reads)

                val outcomes = appended(streams, Round(1, wroteNothing(), stored))

                val refusal = (outcomes[0] as AppendOutcome.Unknown).cause
                refusal.assert().describedAs(row).isInstanceOf(IllegalStateException::class.java)
                refusal.message.assert().describedAs(row).contains("append_id", "${streams[0].ref}@1")
                outcomes.drop(1)
                    .forEach { it.assert().describedAs(row).isInstanceOf(AppendOutcome.Committed::class.java) }
                gaps.values.toList().assert().describedAs(row).containsExactly(GAP_UNKNOWN, GAP_FAILED, GAP_FAILED)
                alone.assert().describedAs(row).containsExactly(streams[1].requestId, streams[2].requestId)
            }
        }
    }

    @Test
    fun `a placeholder at the position names no append and is refused by no read, with the others or alone`() {
        val streams = listOf("a", "b", "c").map { large(stream(it, 1)) }
        val tooLarge = BsonMaximumSizeExceededException("Payload document size is larger than maximum of 16777216.")
        listOf(true to 1, false to 1 + streams.size).forEach { (together, asked) ->
            held.clear()
            alone.clear()
            failingReads = if (together) emptySet() else setOf(reads)
            val before = reads

            val outcomes = appended(streams, Round(1, tooLarge, ::placeholderAt))

            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            alone.assert().containsExactlyElementsOf(streams.map { it.requestId })
            // The read of all tells the placeholder by itself: it does not fail into one of each member.
            (reads - before).assert().isEqualTo(asked)
        }
        projections.map { it.toBsonDocument().keys.toSet() }.distinct().assert()
            .containsExactly(setOf(MongoLogDocuments.APPEND_ID, MongoEventLog.GAP))
    }

    /** The placeholder that holds [document]'s position. */
    private fun placeholderAt(document: Document): Document =
        Document(MongoEventLog.ID, document.getLong(MongoEventLog.ID))
            .append(MongoEventLog.PARTITION, document.getInteger(MongoEventLog.PARTITION))
            .append(MongoEventLog.SEQUENCE, document.getLong(MongoEventLog.SEQUENCE))
            .append(MongoEventLog.GAP, GAP_FAILED)

    @Test
    fun `members a failure surely did not write are appended again alone behind the batch that landed`() {
        val streams = singles(BATCH) + listOf(stream(CHAIN, 1), stream(CHAIN, 2))

        val outcomes = appended(streams, Round(BATCH, wroteNothing()))

        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        gaps.assert().isEqualTo(mapOf(BATCH + 1L to GAP_FAILED, BATCH + 2L to GAP_FAILED))
        alone.assert().containsExactlyElementsOf(streams.drop(BATCH).map { it.requestId })
        checkNotNull(chainLast()).version.assert().isEqualTo(2)
    }

    @Test
    fun `a cut insert that surely wrote nothing, none of which landed, is unwritable`() {
        val outcomes = appended(listOf("a", "b", "c").map { large(stream(it, 1)) }, Round(0, wroteNothing()))

        outcomes.assert().hasSize(3)
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unwritable::class.java) }
        gaps.assert().isEqualTo(mapOf(1L to GAP_FAILED, 2L to GAP_FAILED, 3L to GAP_FAILED))
        alone.assert().isEmpty()
    }

    @Test
    fun `members behind a document past the size limit are appended again alone, whoever refused it`() {
        listOf(
            BsonMaximumSizeExceededException("Payload document size is larger than maximum of 16777216."),
            MongoException(MongoFailures.BSON_OBJECT_TOO_LARGE, "object to insert too large"),
        ).forEach { failure ->
            val row = failure::class.java.simpleName
            held.clear()
            gaps.clear()
            alone.clear()
            val streams = listOf("a", "b", "c").map { large(stream(it, 1)) }

            val outcomes = appended(streams, Round(1, failure))

            outcomes.forEach { it.assert().describedAs(row).isInstanceOf(AppendOutcome.Committed::class.java) }
            gaps.values.toList().assert().describedAs(row).containsExactly(GAP_FAILED, GAP_FAILED)
            alone.assert().describedAs(row).containsExactly(streams[1].requestId, streams[2].requestId)
        }
    }

    @Test
    fun `a member whose own read fails is unknown, and so are those an unproven failure left`() {
        // The read of all fails, then the first member's own; the second is read as landed, the third as missing.
        failingReads = setOf(0, 1)
        val refused = unproven()

        val outcomes = appended(listOf("a", "b", "c").map { large(stream(it, 1)) }, Round(2, refused))

        (outcomes[0] as AppendOutcome.Unknown).cause.assert().isSameAs(readFailure)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (outcomes[2] as AppendOutcome.Unknown).cause.assert().isSameAs(refused)
        gaps.assert().isEqualTo(mapOf(1L to GAP_UNKNOWN, 3L to GAP_UNKNOWN))
        alone.assert().isEmpty()
    }

    @Test
    fun `a member whose own read fails keeps what a failure surely did not write from being unwritable`() {
        // Nothing reads as landed, but the first member may be: the others go alone, never thrown with it.
        failingReads = setOf(0, 1)
        val streams = listOf("a", "b", "c").map { large(stream(it, 1)) }

        val outcomes = appended(streams, Round(1, wroteNothing()))

        (outcomes[0] as AppendOutcome.Unknown).cause.assert().isSameAs(readFailure)
        outcomes.drop(1).forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        gaps.assert().isEqualTo(mapOf(1L to GAP_UNKNOWN, 2L to GAP_FAILED, 3L to GAP_FAILED))
        alone.assert().containsExactly(streams[1].requestId, streams[2].requestId)
    }

    @Test
    fun `a member never sent behind an unknown one of its aggregate is a conflict, not unknown`() {
        // X's version is taken, which ends the first round; the next, one member an aggregate, lands C and fails
        // unproven at D and A v1. A v2 went with neither.
        val streams = listOf(stream("x", 1)) +
            listOf("c", "d", "a").map { large(stream(it, 1)) } +
            large(stream("a", 2))

        val outcomes = appended(streams, Round(0, versionTaken(at = 0)), Round(1, unproven()))

        outcomes[0].assert().isEqualTo(AppendOutcome.Conflict(1))
        outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[2].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        outcomes[3].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        outcomes[4].assert().isEqualTo(AppendOutcome.Conflict(0))
        gaps.assert().isEqualTo(mapOf(1L to GAP_FAILED, 3L to GAP_UNKNOWN, 4L to GAP_UNKNOWN, 5L to GAP_FAILED))
        alone.assert().isEmpty()
    }

    /** A refusal that names one attempt and may hide an earlier one that was applied. */
    private fun unproven() = MongoException(QUOTA_EXCEEDED, "refused")

    /** A refusal whose every attempt the server says wrote nothing. */
    private fun wroteNothing() = unproven().apply { addLabel(MongoFailures.NO_WRITES_PERFORMED) }

    /** The refusal of the document [at], whose version another stream took. */
    private fun versionTaken(at: Int) = MongoBulkWriteException(
        BulkWriteResult.unacknowledged(),
        listOf(
            BulkWriteError(
                DUPLICATE_KEY,
                "E11000 duplicate key error collection: wow.wow_log__shop__order index: version_key dup key: { }",
                BsonDocument(),
                at,
            ),
        ),
        null,
        ServerAddress(),
        emptySet(),
    )

    private fun singles(count: Int): List<EventStreamRecord> = (1..count).map { stream("s-$it", 1) }

    private fun stream(id: String, version: Int): EventStreamRecord = EventStreamRecord(
        ref = order.ref("t", id),
        scope = Scope.NONE,
        version = version,
        commandId = "cmd-$id-$version",
        requestId = "req-$id-$version",
        commandType = "CreateOrder",
        commitTime = 1_000L + version,
        events = listOf(EventRecord("Created", 1, "{}")),
        appendId = "append-$id-$version",
    )

    /** [stream] with an event of [LARGE_BYTES]: three of them are past the bytes the driver sends whole. */
    private fun large(stream: EventStreamRecord): EventStreamRecord = stream.copyWith(
        events = listOf(EventRecord("Imported", 1, """{"blob":"${"x".repeat(LARGE_BYTES)}"}""")),
    )

    private companion object {
        const val CHAIN = "chain"

        /** The members of a batch: more of them than this, and the driver may have cut the insert. */
        const val BATCH = 512
        const val DUPLICATE_KEY = 11000

        /** A server error the driver does not take as a write of unknown outcome. */
        const val QUOTA_EXCEEDED = 12_501

        /** An event of 400 KiB. */
        const val LARGE_BYTES = 400 * 1024
    }
}
