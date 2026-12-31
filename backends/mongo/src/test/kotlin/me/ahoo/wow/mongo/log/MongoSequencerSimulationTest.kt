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
import com.mongodb.MongoWriteException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.WriteError
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.client.result.InsertManyResult
import com.mongodb.client.result.InsertOneResult
import com.mongodb.client.result.UpdateResult
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_CLOSED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_NODE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Deterministic in-memory simulation over the real [MongoSequencer], [MongoLogPlaceholders], [MongoLogAppender],
 * [MongoLogGroupAppender], [MongoTailReads.finalRun], and [List.sealing] across 2,000 seeds: interleaves partial
 * seals, foreign reservations, hand-offs, overtaken blocks, transient write failures (`Resolution.Fill`), and
 * persistent tail cursors (advancing monotonically across steps so any late stream landing behind an already-advanced
 * tail is caught).
 */
class MongoSequencerSimulationTest {
    @Test
    fun `2000 seeded interleavings of partial seals, abandons, hand-offs, and tails lose and stall nothing`() {
        val harness = Harness()
        for (seed in 1L..SEEDS) {
            harness.runSeed(seed)
        }
    }

    private class Harness {
        private val context = "sim"
        private val orderType = AggregateType(context, "order")
        private val cartType = AggregateType(context, "cart")
        private val orderName = "wow_log__sim__order"
        private val cartName = "wow_log__sim__cart"
        private val docsByCollection = linkedMapOf(
            orderName to TreeMap<Long, Document>(),
            cartName to TreeMap<Long, Document>(),
        )
        private var seed = 0L
        private var random = Random(0L)
        private var counterSequence = 0L
        private val listedBlocks = ArrayList<MongoSequencer.OpenBlock>()
        private val committed = ArrayList<Pair<Long, String>>()
        private var nextId = 0
        private var interleaving = false
        private var allowPartialSeals = true
        private var allowTransientFailures = true
        private var ownTailCursor = 0L
        private var otherTailCursor = 0L
        private val ownDelivered = ArrayList<Pair<Long, String>>()
        private val otherDelivered = ArrayList<Pair<Long, String>>()

        private val counterCollection = FakeCounterCollection()
        private val orderCol = FakeLogCollection(orderName)
        private val cartCol = FakeLogCollection(cartName)
        private val fakeDatabase = stubDatabase(mapOf(orderName to orderCol, cartName to cartCol))
        private val aggOrder = AggregateCollection(orderType.name, orderName, fakeDatabase, 5_000L, context)
        private val aggCart = AggregateCollection(cartType.name, cartName, fakeDatabase, 5_000L, context)
        private val collections = mockk<MongoLogCollections>(relaxed = true).also { mock ->
            every { mock.of(orderType) } returns aggOrder
            every { mock.of(cartType) } returns aggCart
            every { mock.known() } returns listOf(aggOrder, aggCart)
            every { mock.named(orderName) } returns aggOrder
            every { mock.named(cartName) } returns aggCart
            every { mock.lists(any()) } returns true
            every { mock.insertRefusal(any()) } returns null
            every { mock.mayInsert(any()) } returns true
        }
        private val documents = MongoLogDocuments(context)
        private val lookups = mockk<MongoLogLookups>().also { every { it.partitionOf(any()) } returns 0 }

        private lateinit var sequencer: MongoSequencer
        private lateinit var placeholders: MongoLogPlaceholders
        private lateinit var single: MongoLogAppender
        private lateinit var group: MongoLogGroupAppender

        fun runSeed(currentSeed: Long) {
            seed = currentSeed
            random = Random(currentSeed)
            clearMocks(collections, lookups, answers = false, recordedCalls = true)
            docsByCollection.values.forEach { it.clear() }
            counterSequence = 0L
            listedBlocks.clear()
            committed.clear()
            nextId = 0
            interleaving = false
            allowPartialSeals = true
            allowTransientFailures = true
            ownTailCursor = 0L
            otherTailCursor = 0L
            ownDelivered.clear()
            otherDelivered.clear()
            sequencer = MongoSequencer(counterCollection, NODE_A, BLOCK_SIZE, 1)
            placeholders = MongoLogPlaceholders(sequencer, collections)
            val lastSequences = LastSequences(64)
            single = MongoLogAppender(
                context,
                1,
                sequencer,
                collections,
                documents,
                lookups,
                lastSequences,
                placeholders,
            )
            group = MongoLogGroupAppender(
                single,
                sequencer,
                collections,
                lookups,
                lastSequences,
                placeholders,
            )
            run()
        }

        private fun run() {
            repeat(STEPS) {
                when (random.nextInt(5)) {
                    0 -> appendAlone(orderType)
                    1 -> appendAlone(cartType)
                    2 -> appendBatch()
                    3 -> maybePartialSeal()
                    else -> tailStep(ownNode = random.nextBoolean())
                }
                checkInvariant("step")
            }
            // Stop partial seals and transient failures, drain both persistent tails, and verify exact delivery.
            allowPartialSeals = false
            allowTransientFailures = false
            drain(ownNode = true)
            drain(ownNode = false)
            val expected = committed.sortedBy { it.first }
            ownDelivered.assert().describedAs("seed=$seed ownTail persistent cursor").isEqualTo(expected)
            otherDelivered.assert().describedAs("seed=$seed otherTail persistent cursor").isEqualTo(expected)
            val startPoints = listOfNotNull(
                0L,
                expected.firstOrNull()?.first?.let { it - 1L },
                expected.getOrNull(expected.size / 2)?.first,
            ).distinct()
            for (cursor in startPoints) {
                val delivered = readAllFrom(cursor)
                val wanted = expected.filter { it.first > cursor }
                delivered.assert().describedAs("seed=$seed cursor=$cursor").isEqualTo(wanted)
            }
        }

        private fun appendAlone(type: AggregateType) {
            val stream = nextStream(type)
            val outcome = single.appendNow(
                stream,
                transport = null,
                exact = random.nextInt(6) == 0,
                deadline = AppendDeadline(5_000L),
            )
            if (outcome is AppendOutcome.Committed) {
                committed += outcome.position.sequence to stream.ref.id
            }
        }

        private fun appendBatch() {
            val type = if (random.nextBoolean()) orderType else cartType
            val batch = List(random.nextInt(1, 4)) { Append.of(nextStream(type)) }
            val outcomes = group.appendGroup(
                batch,
                exact = false,
                deadline = AppendDeadline(5_000L),
            )
            batch.zip(outcomes).forEach { (item, outcome) ->
                if (outcome is AppendOutcome.Committed) {
                    committed += outcome.position.sequence to item.stream.ref.id
                }
            }
        }

        private fun nextStream(type: AggregateType): EventStreamRecord {
            val id = "e-${++nextId}"
            return EventStreamRecord(
                ref = type.ref("t", id),
                scope = Scope.NONE,
                version = 1,
                commandId = "c-$id",
                requestId = "r-$id",
                commandType = "$context.${type.name}.Act",
                commitTime = 1_000L + nextId,
                events = listOf(EventRecord("Done", 1, "{}")),
                appendId = "append-$id",
            )
        }

        private fun maybeInterleave() {
            if (interleaving) return
            interleaving = true
            try {
                repeat(random.nextInt(0, 3)) {
                    when (random.nextInt(6)) {
                        0 -> if (allowPartialSeals) maybePartialSeal()
                        1 -> reserveForeignBlock()
                        2 -> sequencer.handOff(0)?.let { placeholders.close(it, deadline = null) }
                        3 -> {
                            val from = counterSequence + 1
                            sequencer.overtaken(0, from)?.let { placeholders.close(it, deadline = null) }
                        }
                        4 -> tailStep(ownNode = true)
                        else -> tailStep(ownNode = false)
                    }
                    checkInvariant("interleave")
                }
            } finally {
                interleaving = false
            }
        }

        /** Another node seals a random prefix of a listed block in one collection and stops before finishing. */
        private fun maybePartialSeal() {
            val block = listedBlocks.firstOrNull { it.node == NODE_A } ?: return
            val targetCol = docsByCollection.getValue(block.collections[random.nextInt(block.collections.size)])
            val stopAt = random.nextLong(block.from, block.to + 1)
            for (seq in block.from..stopAt) {
                val id = positionId(0, seq)
                targetCol.putIfAbsent(
                    id,
                    Document(ID, id)
                        .append(PARTITION, 0)
                        .append(SEQUENCE, seq)
                        .append(GAP, GAP_SEALED)
                        .append(GAP_NODE, NODE_B),
                )
            }
        }

        private fun reserveForeignBlock() {
            val from = counterSequence + 1
            val to = from + BLOCK_SIZE - 1
            counterSequence = to
            listedBlocks += MongoSequencer.OpenBlock(NODE_B, from, to, listOf(orderName, cartName))
        }

        private fun drain(ownNode: Boolean) {
            repeat(MAX_DRAIN_STEPS) {
                if (tailStep(ownNode)) return
                checkInvariant("drain")
            }
            error("seed=$seed ownNode=$ownNode failed to drain to $counterSequence; blocks=$listedBlocks")
        }

        private fun tailStep(ownNode: Boolean): Boolean {
            val snapshotBlocks = listedBlocks.toList()
            val cursor = if (ownNode) ownTailCursor else otherTailCursor
            val (entries, gaps, notFinal) = scanWindow(snapshotBlocks)
            val (run, next) = MongoTailReads.finalRun(entries, gaps, last = cursor, limit = 10_000)
            advanceCursor(ownNode, cursor, next - 1, run)
            if (next > counterSequence) return true
            val sealing = next in notFinal
            val holder = snapshotBlocks.holding(next)
            val resolution = when {
                sealing && holder != null -> MongoSequencer.Resolution.Seal(holder)
                !ownNode && holder != null -> MongoSequencer.Resolution.Seal(holder)
                else -> sequencer.resolve(0, next, snapshotBlocks)
            }
            applyResolution(next, resolution)
            return false
        }

        private fun advanceCursor(ownNode: Boolean, cursor: Long, through: Long, run: List<LogEntry>) {
            if (through <= cursor) return
            val delivered = if (ownNode) ownDelivered else otherDelivered
            run.forEach { delivered += it.position.sequence to it.stream.ref.id }
            if (ownNode) ownTailCursor = through else otherTailCursor = through
        }

        private fun applyResolution(next: Long, resolution: MongoSequencer.Resolution) {
            when (resolution) {
                MongoSequencer.Resolution.Wait -> Unit
                is MongoSequencer.Resolution.Close -> placeholders.close(resolution.closing, deadline = null)
                is MongoSequencer.Resolution.Fill -> placeholders.fill(
                    collections.named(resolution.collection),
                    0,
                    next,
                    resolution.reason,
                    deadline = null,
                    since = resolution.since,
                )
                is MongoSequencer.Resolution.Seal -> placeholders.seal(0, resolution.block)
            }
        }

        private fun readAllFrom(cursor: Long): List<Pair<Long, String>> {
            val (entries, gaps, _) = scanWindow(listedBlocks.toList())
            val (run, next) = MongoTailReads.finalRun(entries, gaps, last = cursor, limit = 10_000)
            (next > counterSequence).assert()
                .describedAs("seed=$seed cursor=$cursor stalled at $next/$counterSequence").isTrue()
            return run.map { it.position.sequence to it.stream.ref.id }
        }

        private fun scanWindow(
            blocks: List<MongoSequencer.OpenBlock>,
        ): Triple<Map<Long, LogEntry>, Map<Long, Long>, Set<Long>> {
            val entries = HashMap<Long, LogEntry>()
            val gaps = HashMap<Long, Long>()
            val notFinal = HashSet<Long>()
            for ((name, docs) in docsByCollection) {
                val aggregate = if (name == orderName) orderType.name else cartType.name
                for (doc in docs.values) {
                    val seq = doc.getLong(SEQUENCE)
                    val gap = doc.getString(GAP)
                    if (gap == null) {
                        entries[seq] = documents.entryOf(aggregate, doc)
                    } else if (gap == GAP_SEALED && blocks.sealing(seq, counterSequence)) {
                        notFinal += seq
                    } else {
                        val to = doc.getLong(GAP_TO) ?: seq
                        gaps[seq] = maxOf(gaps[seq] ?: seq, to)
                    }
                }
            }
            return Triple(entries, gaps, notFinal)
        }

        /** Every reserved sequence 1..counterSequence must be in a listed block or held in some collection. */
        private fun checkInvariant(phase: String) {
            for (seq in 1L..counterSequence) {
                if (listedBlocks.holding(seq) != null) continue
                val held = docsByCollection.values.any { docs ->
                    docs.containsKey(positionId(0, seq)) || docs.values.any { doc ->
                        doc.getString(GAP) == GAP_CLOSED &&
                            seq in doc.getLong(SEQUENCE)..(doc.getLong(GAP_TO) ?: doc.getLong(SEQUENCE))
                    }
                }
                held.assert()
                    .describedAs("seed=$seed phase=$phase seq=$seq unheld and not in listedBlocks=$listedBlocks")
                    .isTrue()
            }
        }

        private inner class FakeCounterCollection : MongoCollection<Document> by NOOP_COLLECTION {
            override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoCollection<Document> = this

            override fun findOneAndUpdate(
                filter: Bson,
                update: List<Bson>,
                options: FindOneAndUpdateOptions,
            ): Document {
                // Never interleave Lane.lock callers reentrantly from inside findOneAndUpdate.
                val set = (update.single() as Document).get("\$set", Document::class.java)
                val size = set.get(SEQUENCE, Document::class.java).getList("\$add", Any::class.java)[1] as Long
                val concat = set.get(MongoSequencer.BLOCKS, Document::class.java)
                    .getList("\$concatArrays", Any::class.java)
                val openExpr = concat[0] as Document
                if (openExpr.containsKey("\$filter")) {
                    val cond = openExpr.get("\$filter", Document::class.java)
                        .get("cond", Document::class.java)
                        .getList("\$not", Any::class.java).single() as Document
                    val andList = cond.getList("\$and", Any::class.java)
                    val targetNode = (andList[0] as Document).getList("\$eq", Any::class.java)[1] as String

                    @Suppress("UNCHECKED_CAST")
                    val doneFroms = ((andList[1] as Document).getList("\$in", Any::class.java)[1] as List<Long>).toSet()
                    listedBlocks.removeAll { it.node == targetNode && it.from in doneFroms }
                }

                @Suppress("UNCHECKED_CAST")
                val addDoc = (concat[1] as List<Document>).single()
                val from = counterSequence + 1
                val to = counterSequence + size
                counterSequence = to

                @Suppress("UNCHECKED_CAST")
                val cols = addDoc.getList(MongoSequencer.COLLECTIONS, String::class.java)
                listedBlocks += MongoSequencer.OpenBlock(addDoc.getString(MongoSequencer.NODE), from, to, cols)
                return Document(SEQUENCE, to)
            }

            override fun updateOne(filter: Bson, update: Bson): UpdateResult {
                val doc = update.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())
                val pull = doc.getDocument("\$pull").getDocument(MongoSequencer.BLOCKS)
                val node = pull.getString(MongoSequencer.NODE).value
                val from = pull.getInt64(MongoSequencer.FROM).value
                listedBlocks.removeAll { it.node == node && it.from == from }
                return UpdateResult.acknowledged(1, 1, null)
            }
        }

        private inner class FakeLogCollection(private val name: String) :
            MongoCollection<Document> by NOOP_COLLECTION {
            private val docs = docsByCollection.getValue(name)

            override fun withWriteConcern(writeConcern: WriteConcern): MongoCollection<Document> = this
            override fun withReadConcern(readConcern: ReadConcern): MongoCollection<Document> = this
            override fun withReadPreference(readPreference: ReadPreference): MongoCollection<Document> = this
            override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoCollection<Document> = this

            override fun insertOne(document: Document): InsertOneResult {
                maybeInterleave()
                val id = document.getLong(ID)
                if (docs.containsKey(id)) {
                    throw MongoWriteException(
                        WriteError(DUPLICATE_KEY, "E11000 dup key index: _id_ dup key: { _id: $id }", BsonDocument()),
                        ServerAddress(),
                        emptySet(),
                    )
                }
                if (allowTransientFailures && random.nextInt(12) == 0) {
                    throw MongoException("transient write failure")
                }
                docs[id] = Document(document)
                return InsertOneResult.unacknowledged()
            }

            override fun insertMany(documents: List<Document>, options: InsertManyOptions): InsertManyResult {
                maybeInterleave()
                val errors = ArrayList<BulkWriteError>()
                var inserted = 0
                for ((index, doc) in documents.withIndex()) {
                    val id = doc.getLong(ID)
                    if (docs.containsKey(id)) {
                        errors += BulkWriteError(
                            DUPLICATE_KEY,
                            "E11000 dup key index: _id_ dup key: { _id: $id }",
                            BsonDocument(),
                            index,
                        )
                        if (options.isOrdered) break
                    } else {
                        docs[id] = Document(doc)
                        inserted++
                    }
                }
                if (errors.isNotEmpty()) {
                    throw MongoBulkWriteException(
                        BulkWriteResult.acknowledged(inserted, 0, 0, 0, emptyList(), emptyList()),
                        errors,
                        null,
                        ServerAddress(),
                        emptySet(),
                    )
                }
                return InsertManyResult.unacknowledged()
            }

            override fun find(filter: Bson): FindIterable<Document> {
                val query = filter.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())
                val matched = matchFilter(query)
                return FakeFindIterable(matched)
            }

            private fun matchFilter(query: BsonDocument): List<Document> {
                val clauses = if (query.containsKey("\$and")) {
                    query.getArray("\$and").map { it.asDocument() }
                } else {
                    listOf(query)
                }
                val idIn = clauses.firstNotNullOfOrNull { c ->
                    c[ID]?.takeIf { it.isDocument && it.asDocument().containsKey("\$in") }
                        ?.asDocument()?.getArray("\$in")?.map { it.asInt64().value }?.toSet()
                }
                if (idIn != null) {
                    return idIn.mapNotNull { docs[it] }
                }
                val gte = clauses.firstNotNullOfOrNull { c ->
                    c[ID]?.takeIf { it.isDocument && it.asDocument().containsKey("\$gte") }
                        ?.asDocument()?.getInt64("\$gte")?.value
                }
                val lte = clauses.firstNotNullOfOrNull { c ->
                    c[ID]?.takeIf { it.isDocument && it.asDocument().containsKey("\$lte") }
                        ?.asDocument()?.getInt64("\$lte")?.value
                }
                if (gte != null && lte != null) {
                    return docs.subMap(gte, true, lte, true).values.toList()
                }
                return emptyList()
            }
        }

        private class FakeFindIterable(private val items: List<Document>) :
            FindIterable<Document> by NOOP_FIND {
            override fun projection(projection: Bson?): FindIterable<Document> = this
            override fun first(): Document? = items.firstOrNull()
            override fun iterator(): MongoCursor<Document> {
                val it = items.iterator()
                return object : MongoCursor<Document> {
                    override fun close() = Unit
                    override fun hasNext(): Boolean = it.hasNext()
                    override fun next(): Document = it.next()
                    override fun remove() = throw UnsupportedOperationException()
                    override fun available(): Int = 0
                    override fun tryNext(): Document? = if (it.hasNext()) it.next() else null
                    override fun getServerCursor() = null
                    override fun getServerAddress() = ServerAddress()
                }
            }
        }
    }

    private companion object {
        const val SEEDS = 2_000L
        const val STEPS = 20
        const val MAX_DRAIN_STEPS = 200
        const val BLOCK_SIZE = 4L
        const val NODE_A = "node-a"
        const val NODE_B = "node-b"
        const val DUPLICATE_KEY = 11000

        @Suppress("UNCHECKED_CAST")
        val NOOP_COLLECTION: MongoCollection<Document> = Proxy.newProxyInstance(
            MongoCollection::class.java.classLoader,
            arrayOf(MongoCollection::class.java),
        ) { proxy, method, _ ->
            if (method.returnType == MongoCollection::class.java) proxy else null
        } as MongoCollection<Document>

        @Suppress("UNCHECKED_CAST")
        val NOOP_FIND: FindIterable<Document> = Proxy.newProxyInstance(
            FindIterable::class.java.classLoader,
            arrayOf(FindIterable::class.java),
        ) { proxy, method, _ ->
            if (method.returnType == FindIterable::class.java) proxy else null
        } as FindIterable<Document>

        fun stubDatabase(collections: Map<String, MongoCollection<Document>>): MongoDatabase =
            Proxy.newProxyInstance(
                MongoDatabase::class.java.classLoader,
                arrayOf(MongoDatabase::class.java),
            ) { _, method, args ->
                if (method.name == "getCollection" && args != null && args.isNotEmpty()) {
                    collections[args[0] as String] ?: NOOP_COLLECTION
                } else {
                    null
                }
            } as MongoDatabase
    }
}
