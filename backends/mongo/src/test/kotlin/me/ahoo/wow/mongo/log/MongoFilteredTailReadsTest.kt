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

import com.mongodb.ClientSessionOptions
import com.mongodb.MongoClientSettings
import com.mongodb.MongoNamespace
import com.mongodb.ReadConcern
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_CLOSED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.TailPacer
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Red-before-fix unit tests for filtered position-only tail reads in [MongoTailReads] (#11619):
 * - non-subscribed collections use [POSITION_PROJECTION] with full window batchSize and never decode payloads
 * - missing-sequence gap detection, range placeholders, and final/non-final seal placeholders still hold
 * - [TailWindowBudget] isolates filtered reads from unfiltered reads and giant non-subscribed collections
 * - `mongos` causal confirmation only confirms subscribed collections and skips sequences already held by
 *   non-subscribed streams
 */
class MongoFilteredTailReadsTest {
    private val context = "shop"
    private val documents = MongoLogDocuments(context)

    @Test
    fun `filtered tail projects position-only on non-subscribed giant collections and cruises at full window speed`() {
        val warnings = ArrayList<String>()
        val harness = Harness(count = 4, tailBatch = 500, warnings = warnings)
        // agg0 holds 400 giant 300 KiB streams; agg1 holds 100 tiny streams interleaved across 1..500.
        for (seq in 1L..500L) {
            if (seq % 5L == 0L) {
                harness.store(1, streamDoc(0, seq, "small-$seq", harness.types[1]))
            } else {
                harness.store(0, streamDoc(0, seq, "giant-$seq", harness.types[0], payloadBytes = 300_000))
            }
        }
        harness.reserved = 500L

        val batch = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))

        batch.entries.size.assert().isEqualTo(100)
        batch.entries.map { it.position.sequence }.assert().containsExactlyElementsOf((5L..500L step 5L).toList())
        batch.entries.all { it.stream.ref.type.name == "agg1" }.assert().isTrue()
        batch.through.assert().isEqualTo(500L)
        batch.missing.assert().isNull()
        batch.again.assert().isTrue()
        // Giant non-subscribed collection never triggers large-document warnings.
        warnings.assert().isEmpty()

        // Subscribed collection (agg1) uses full read (no POSITION_PROJECTION).
        val subFind = harness.collectionFinds[harness.names[1]]!!.single()
        subFind.projection.assert().isNull()

        // Non-subscribed giant collection (agg0) MUST use POSITION_PROJECTION and full window batchSize (500).
        val giantFind = harness.collectionFinds[harness.names[0]]!!.single()
        toBson(giantFind.projection!!).assert().isEqualTo(toBson(POSITION_PROJECTION))
        giantFind.batchSize.assert().isEqualTo(500)
        giantFind.limit.assert().isEqualTo(500)
    }

    @Test
    fun `filtered tail advances through pure non-subscribed run without emitting entries`() {
        val harness = Harness(count = 2, tailBatch = 500)
        for (seq in 1L..200L) {
            harness.store(0, streamDoc(0, seq, "other-$seq", harness.types[0], payloadBytes = 300_000))
        }
        harness.reserved = 200L

        val batch = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(200L)
        batch.missing.assert().isNull()
        batch.again.assert().isFalse()
        toBson(harness.collectionFinds[harness.names[0]]!!.single().projection!!)
            .assert().isEqualTo(toBson(POSITION_PROJECTION))
    }

    @Test
    fun `filtered tail detects missing sequence when only a non-subscribed stream lies past the gap`() {
        val harness = Harness(count = 2, tailBatch = 500)
        harness.store(1, streamDoc(0, 1L, "sub-1", harness.types[1]))
        // Sequence 2 is missing! Sequence 3 is a non-subscribed stream in agg0.
        harness.store(0, streamDoc(0, 3L, "other-3", harness.types[0]))
        harness.reserved = 3L

        val batch = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))
        batch.entries.map { it.position.sequence }.assert().containsExactly(1L)
        batch.through.assert().isEqualTo(1L)
        batch.missing.assert().isEqualTo(2L)
    }

    @Test
    fun `filtered tail respects range placeholders and final vs non-final seal placeholders from non-subscribed collections`() {
        val harness = Harness(count = 2, tailBatch = 500)
        val openBlock = MongoSequencer.OpenBlock("stopped", 5L, 6L, listOf(harness.names[0], harness.names[1]))
        harness.openBlocks = listOf(openBlock)
        harness.reserved = 6L

        harness.store(1, streamDoc(0, 1L, "sub-1", harness.types[1]))
        harness.store(0, rangeGapDoc(0, 2L, 3L))
        harness.store(0, sealedDoc(0, 4L)) // final seal (outside openBlock and <= reserved)
        harness.store(0, sealedDoc(0, 5L)) // NOT final (inside listed openBlock!)
        harness.store(1, streamDoc(0, 6L, "sub-6", harness.types[1]))

        val blocked = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))
        blocked.entries.map { it.position.sequence }.assert().containsExactly(1L)
        blocked.through.assert().isEqualTo(4L)
        blocked.missing.assert().isEqualTo(5L)
        blocked.sealing.assert().isTrue()

        // Once openBlock is removed from the counter, seq 5 becomes final and seq 6 is delivered.
        harness.openBlocks = emptyList()
        val unblocked = harness.reads.read(partition = 0, last = blocked.through, aggregates = setOf("agg1"))
        unblocked.entries.map { it.position.sequence }.assert().containsExactly(6L)
        unblocked.through.assert().isEqualTo(6L)
        unblocked.missing.assert().isNull()
        unblocked.sealing.assert().isFalse()
    }

    @Test
    fun `TailWindowBudget stays isolated between unfiltered tail and filtered single-aggregate tail`() {
        val harness = Harness(count = 2, tailBatch = 500)
        for (seq in 1L..50L) {
            harness.store(0, streamDoc(0, seq, "giant-$seq", harness.types[0], payloadBytes = 300_000))
        }
        harness.reserved = 50L

        // Unfiltered tail shrinks its own partition budget to 13 because of giant agg0 docs.
        val unfiltered = harness.reads.read(partition = 0, last = 0L)
        unfiltered.through.assert().isEqualTo(14L)
        harness.budget.windowFor(0).assert().isEqualTo(13)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(13)

        // Filtered tail for agg1 cruises past all 50 giant agg0 docs in ONE read AND must NOT widen the unfiltered budget!
        val filtered = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))
        filtered.entries.assert().isEmpty()
        filtered.through.assert().isEqualTo(50L)

        // Unfiltered budget remains safely clamped at 13 / 13!
        harness.budget.windowFor(0).assert().isEqualTo(13)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(13)
    }

    @Test
    fun `a budget cut in a subscribed collection narrows what the non-subscribed ones are asked for`() {
        val harness = Harness(count = 2, tailBatch = 500)
        for (seq in 1L..100L) {
            if (seq % 2L == 0L) {
                harness.store(1, streamDoc(0, seq, "sub-$seq", harness.types[1], payloadBytes = 300_000))
            } else {
                harness.store(0, streamDoc(0, seq, "other-$seq", harness.types[0]))
            }
        }
        harness.reserved = 100L

        val batch = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))

        // 14 subscribed streams of 300 KB reach the 4 MiB budget at sequence 28.
        batch.entries.map { it.position.sequence }.assert().containsExactlyElementsOf((2L..28L step 2L).toList())
        batch.through.assert().isEqualTo(28L)
        batch.missing.assert().isNull()
        batch.again.assert().isTrue()
        harness.collectionFinds[harness.names[0]]!!.single().let { find ->
            find.limit.assert().isEqualTo(28)
            find.batchSize.assert().isEqualTo(28)
        }
    }

    /**
     * A partition's previous owner handed it off: the unused rest of its block is one placeholder behind the last
     * stream, so past the head. A signal there would be saved as a checkpoint the next start refuses.
     */
    @Test
    fun `placeholders behind the last stream move the read on, but no signal past the head`(): Unit = runBlocking {
        val harness = Harness(count = 2, tailBatch = 500)
        harness.store(1, streamDoc(0, 1L, "sub-1", harness.types[1]))
        for (seq in 2L..100L) {
            harness.store(0, streamDoc(0, seq, "other-$seq", harness.types[0]))
        }
        harness.store(0, rangeGapDoc(0, 101L, 256L))
        harness.reserved = 256L

        val batch = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))
        batch.through.assert().isEqualTo(256L)
        batch.streamThrough.assert().isEqualTo(100L)
        // Nothing but placeholders: the read moves on, and tells no stream.
        val placeholders = harness.reads.read(partition = 0, last = 100L, aggregates = setOf("agg1"))
        placeholders.through.assert().isEqualTo(256L)
        placeholders.streamThrough.assert().isEqualTo(100L)

        told(harness, after = null).assert().containsExactly(1L, 100L)
        told(harness, after = 100L).assert().isEmpty()
        // The next stream is told past them.
        harness.store(1, streamDoc(0, 257L, "sub-257", harness.types[1]))
        harness.reserved = 512L
        told(harness, after = 100L).assert().containsExactly(257L)
    }

    @Test
    fun `a filtered window is sized by the bytes a sequence brings, and its cursor batch by the largest entry`() {
        val harness = Harness(count = 2, tailBatch = 500)
        for (seq in 1L..1_000L) {
            if (seq % 20L == 0L) {
                harness.store(1, streamDoc(0, seq, "sub-$seq", harness.types[1], payloadBytes = 300_000))
            } else {
                harness.store(0, streamDoc(0, seq, "other-$seq", harness.types[0]))
            }
        }
        harness.reserved = 1_000L
        val asked = setOf("agg1")

        // 14 subscribed streams, one in twenty sequences, reach the budget at 280: ~15 KB a sequence.
        val first = harness.reads.read(partition = 0, last = 0L, aggregates = asked)
        first.entries.size.assert().isEqualTo(14)
        first.through.assert().isEqualTo(280L)
        harness.budget.windowFor(0, asked).assert().isBetween(240, 300)
        harness.budget.cursorBatchFor(0, asked).assert().isEqualTo(13)

        // The next read goes as far again, within the budget, where a window of 13 sequences would hold one stream.
        val second = harness.reads.read(partition = 0, last = first.through, aggregates = asked)
        (second.through - first.through).assert().isGreaterThanOrEqualTo(240L)
        second.entries.size.assert().isLessThanOrEqualTo(14)
        harness.budget.cursorBatchFor(0, asked).assert().isEqualTo(13)
    }

    @Test
    fun `the final run steps over streams not asked for, and stops at a sequence nothing holds`() {
        val entries = listOf(2L, 6L).associateWith { sequence ->
            documents.entryOf("agg1", streamDoc(0, sequence, "s-$sequence", AggregateType(context, "agg1")))
        }
        val (run, next) = MongoTailReads.finalRun(entries, mapOf(4L to 5L), setOf(1L, 3L, 8L), last = 0L, limit = 10)
        run.map { it.position.sequence }.assert().containsExactly(2L, 6L)
        next.assert().isEqualTo(7L)
    }

    @Test
    fun `filtered limits are kept per set of aggregates, and a new set past the bound keeps its cold limits`() {
        val budget = TailWindowBudget(maxWindow = 500, context = context)
        val large = setOf("large")
        budget.record(partition = 0, entryCount = 14, totalBytes = 4_200_000L, cutByBudget = true, aggregates = large)
        budget.windowFor(0, large).assert().isEqualTo(13)
        budget.cursorBatchFor(0, large).assert().isEqualTo(13)
        // Another set, another partition, and the unfiltered tail each adapt on their own.
        budget.windowFor(0, setOf("small")).assert().isEqualTo(500)
        budget.windowFor(1, large).assert().isEqualTo(500)
        budget.windowFor(0).assert().isEqualTo(500)

        for (index in 0..TailWindowBudget.MAX_FILTERED_KEYS) {
            budget.record(
                0,
                entryCount = 14,
                totalBytes = 4_200_000L,
                cutByBudget = true,
                aggregates = setOf("a$index")
            )
        }
        budget.filteredKeys.assert().isEqualTo(TailWindowBudget.MAX_FILTERED_KEYS)
        budget.windowFor(0, setOf("a${TailWindowBudget.MAX_FILTERED_KEYS}")).assert().isEqualTo(500)
        // One kept before the bound still adapts: an idle read widens it again.
        budget.record(0, entryCount = 0, totalBytes = 0L, aggregates = large).window.assert().isEqualTo(500)
        budget.windowFor(0, large).assert().isEqualTo(500)
    }

    @Test
    fun `mongos causal confirmation confirms only subscribed collections and skips sequences held by non-subscribed streams`() {
        val harness = Harness(count = 2, tailBatch = 500, mongos = true)
        harness.reserved = 3L
        // seq 1: sealed in agg0, hidden subscribed stream on lagging shard in agg1
        harness.store(0, sealedDoc(0, 1L))
        harness.confirmStored[harness.names[1]]!! += streamDoc(0, 1L, "hidden-sub-1", harness.types[1])
        // seq 2: sealed in agg1, non-subscribed stream ALREADY visible in agg0 (no confirmation needed for seq 2!)
        harness.store(1, sealedDoc(0, 2L))
        harness.store(0, streamDoc(0, 2L, "giant-2", harness.types[0], payloadBytes = 300_000))
        // seq 3: subscribed stream in agg1
        harness.store(1, streamDoc(0, 3L, "sub-3", harness.types[1]))

        val batch = harness.reads.read(partition = 0, last = 0L, aggregates = setOf("agg1"))
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            1L to "hidden-sub-1",
            3L to "sub-3",
        )
        batch.through.assert().isEqualTo(3L)
        batch.missing.assert().isNull()

        // Non-subscribed agg0 must NEVER receive a mongos causal confirm find!
        harness.collectionFinds[harness.names[0]]!!.count { it.session != null }.assert().isEqualTo(0)
        // Subscribed agg1 received exactly 1 causal confirm find (for seq 1 only, not seq 2).
        harness.collectionFinds[harness.names[1]]!!.count { it.session != null }.assert().isEqualTo(1)
    }

    /** The sequences a tail of `agg1` over [harness] tells after [after] in its first three reads. */
    private suspend fun told(harness: Harness, after: Long?): List<Long> = coroutineScope {
        val readThrice = CompletableDeferred<Unit>()
        var reads = 0
        // Met once a read, after what it brought was told.
        val missing = mockk<MongoMissingSequences> {
            coEvery { met(any(), any()) } coAnswers {
                if (++reads == 3) {
                    readThrice.complete(Unit)
                    awaitCancellation()
                }
                false
            }
        }
        val pacer = TailPacer(1, 1.milliseconds, 1.milliseconds)
        val tails = MongoTails(1, harness.reads, pacer, Dispatchers.IO) { missing }
        val told = CopyOnWriteArrayList<Long>()
        val tail = launch { tails.signals(0, after, setOf("agg1")).collect { told += it.position.sequence } }
        withTimeout(30.seconds) { readThrice.await() }
        tail.cancelAndJoin()
        told
    }

    private fun toBson(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private fun rangeGapDoc(partition: Int, from: Long, to: Long): Document =
        Document(ID, positionId(partition, from))
            .append(PARTITION, partition)
            .append(SEQUENCE, from)
            .append(GAP, GAP_CLOSED)
            .append(GAP_TO, to)

    private fun sealedDoc(partition: Int, sequence: Long): Document =
        Document(ID, positionId(partition, sequence))
            .append(PARTITION, partition)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_SEALED)

    private fun streamDoc(
        partition: Int,
        sequence: Long,
        id: String,
        type: AggregateType,
        payloadBytes: Int = 0,
    ): Document {
        val body = if (payloadBytes > 0) "{\"p\":\"${"x".repeat(payloadBytes)}\"}" else "{}"
        val stream = EventStreamRecord(
            ref = type.ref("tenant", id),
            version = 1,
            commandId = "c-$id",
            requestId = "r-$id",
            commandType = "$type.Act",
            commitTime = 1_700_000_000_000L,
            events = listOf(EventRecord("$type.Acted", 1, body)),
            scope = Scope.NONE,
        )
        return documents.documentOf(partition, stream, transport = null)
            .append(ID, positionId(partition, sequence))
            .append(SEQUENCE, sequence)
    }

    private data class RecordedFind(
        val filter: Bson,
        val session: ClientSession?,
        var projection: Bson? = null,
        var sort: Bson? = null,
        var hint: Bson? = null,
        var limit: Int? = null,
        var batchSize: Int? = null,
        var docsConsumed: Int = 0,
    )

    private inner class Harness(
        count: Int,
        tailBatch: Int = 500,
        mongos: Boolean = false,
        warnings: MutableList<String> = ArrayList(),
    ) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        var reserved: Long = 0L
        var openBlocks: List<MongoSequencer.OpenBlock> = emptyList()
        val confirmStored = names.associateWith { ArrayList<Document>() }
        val collectionFinds = names.associateWith { ArrayList<RecordedFind>() }
        private val stored = names.associateWith { ArrayList<Document>() }

        fun store(collectionIndex: Int, doc: Document) {
            stored.getValue(names[collectionIndex]) += doc
        }

        val budget = TailWindowBudget(
            maxWindow = tailBatch,
            context = context,
            time = TestTimeSource(),
            onLargeDocument = { warnings += it },
        )

        private val session: ClientSession = mockk(relaxed = true)
        private val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        private val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers { foundOf(listOf(counterDoc())) }
            every { find(any<ClientSession>(), any<Bson>()) } answers { foundOf(listOf(counterDoc())) }
        }
        private val committedRegistry: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { find(any<Bson>()) } answers { foundOf(emptyList()) }
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } answers {
                val colName = firstArg<String>()
                val committed = mockk<MongoCollection<Document>>(relaxed = true) {
                    every { find(any<Bson>()) } answers {
                        val filter = firstArg<Bson>()
                        val recorded = RecordedFind(filter, session = null)
                        collectionFinds.getValue(colName) += recorded
                        findIterableOf(matching(stored.getValue(colName), filter), recorded)
                    }
                    every { find(any<ClientSession>(), any<Bson>()) } answers {
                        val filter = secondArg<Bson>()
                        val recorded = RecordedFind(filter, session = firstArg())
                        collectionFinds.getValue(colName) += recorded
                        val source = confirmStored.getValue(colName).ifEmpty { stored.getValue(colName) }
                        findIterableOf(matching(source, filter), recorded)
                    }
                }
                mockk(relaxed = true) {
                    every { withReadConcern(ReadConcern.MAJORITY) } returns committed
                    every { withWriteConcern(WriteConcern.MAJORITY) } returns this
                    every { withTimeout(any(), any()) } returns this
                }
            }
        }
        private val known = types.zip(names).map { (type, name) ->
            AggregateCollection(type.name, name, database, 5_000L, context)
        }
        private val collections: MongoLogCollections = mockk {
            every { known() } returns known
            every { register() } returns known
        }
        private val sequencer: MongoSequencer = mockk(relaxed = true) {
            every { openBlocks(any()) } answers { openBlocks }
        }

        val reads = MongoTailReads(
            client = client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            documents = documents,
            tailBatch = tailBatch,
            committedRegistry = committedRegistry,
            context = context,
            mongos = mongos,
            primary = { FIXED_PRIMARY },
            budget = budget,
        )

        private fun counterDoc(): Document = Document(SEQUENCE, reserved)

        private fun findIterableOf(docs: List<Document>, recorded: RecordedFind): FindIterable<Document> {
            val iterable = mockk<FindIterable<Document>>()
            every { iterable.projection(any()) } answers {
                recorded.projection = firstArg()
                iterable
            }
            every { iterable.hint(any<Bson>()) } answers {
                recorded.hint = firstArg()
                iterable
            }
            every { iterable.sort(any()) } answers {
                recorded.sort = firstArg()
                iterable
            }
            every { iterable.limit(any()) } answers {
                recorded.limit = firstArg()
                iterable
            }
            every { iterable.batchSize(any()) } answers {
                recorded.batchSize = firstArg()
                iterable
            }
            every { iterable.first() } answers { docs.firstOrNull() }
            every { iterable.iterator() } answers {
                val limited = recorded.limit?.let { docs.take(it) } ?: docs
                val projected = if (recorded.projection != null && toBson(recorded.projection!!) == toBson(POSITION_PROJECTION)) {
                    limited.map { doc ->
                        Document(ID, doc[ID])
                            .append(SEQUENCE, doc[SEQUENCE])
                            .apply {
                                if (doc.containsKey(GAP)) append(GAP, doc[GAP])
                                if (doc.containsKey(GAP_TO)) append(GAP_TO, doc[GAP_TO])
                            }
                    }
                } else {
                    limited
                }
                val delegate = projected.iterator()
                mockk<MongoCursor<Document>> {
                    every { hasNext() } answers { delegate.hasNext() }
                    every { next() } answers {
                        recorded.docsConsumed++
                        delegate.next()
                    }
                    every { close() } returns Unit
                }
            }
            return iterable
        }

        @Suppress("CyclomaticComplexMethod")
        private fun matching(docs: List<Document>, filter: Bson): List<Document> {
            val bson = toBson(filter)
            var partition: Int? = null
            var gtId: Long? = null
            var gteId: Long? = null
            var lteId: Long? = null
            var inIds: Set<Long>? = null
            var requiresVersion = false

            fun inspect(doc: BsonDocument) {
                for ((key, value) in doc) {
                    when (key) {
                        "\$and" -> value.asArray().forEach { inspect(it.asDocument()) }
                        PARTITION -> partition = value.asInt32().value
                        VERSION -> if (value.isDocument && value.asDocument().containsKey("\$exists")) {
                            requiresVersion = value.asDocument().getBoolean("\$exists").value
                        }
                        ID -> if (value.isDocument) {
                            val sub = value.asDocument()
                            if (sub.containsKey("\$gt")) gtId = sub.getInt64("\$gt").value
                            if (sub.containsKey("\$gte")) gteId = sub.getInt64("\$gte").value
                            if (sub.containsKey("\$lte")) lteId = sub.getInt64("\$lte").value
                            if (sub.containsKey("\$in")) {
                                inIds = sub.getArray("\$in").mapTo(HashSet()) { it.asInt64().value }
                            }
                        }
                    }
                }
            }
            inspect(bson)
            return docs.filter { doc ->
                val id = doc.getLong(ID)
                (partition == null || doc.getInteger(PARTITION) == partition) &&
                    (gtId == null || id > gtId!!) &&
                    (gteId == null || id >= gteId!!) &&
                    (lteId == null || id <= lteId!!) &&
                    (inIds == null || id in inIds!!) &&
                    (!requiresVersion || doc.containsKey(VERSION))
            }.sortedBy { it.getLong(ID) }
        }
    }

    private companion object {
        val FIXED_PRIMARY = ElectedPrimary(ServerAddress("primary"), ObjectId())
    }
}
