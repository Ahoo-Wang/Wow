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
import com.mongodb.MongoNamespace
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Unit tests for the reads of [MongoTailReads] and [MongoFrontier] across several aggregate collections, a `find` in
 * each (#8872, #11591): strict sequence-order merge, `tailBatch` limits, the finds a read sends, empty collections,
 * short-circuiting window and `beyond`, `headOf`/`headsOf` max merge, mongos causal `confirm`, and `frontierOf`. Every
 * mocked collection is strict but for `find`: an aggregation fails the test.
 */
class MongoTailReadsBatchUnionTest {
    private val context = "shop"
    private val documents = MongoLogDocuments(context)

    @Test
    fun `a window read is one find of the counter and one of each collection`() {
        val harness = Harness(count = 2)
        harness.counterFindResponses += listOf(counter(reserved = 2))
        harness.holds(0, listOf(streamDoc(1, "a0-1", harness.types[0])))
        harness.holds(1, listOf(streamDoc(2, "a1-2", harness.types[1])))
        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "a0-1", 2L to "a1-2")
        harness.counterFinds.assert().isEqualTo(1)
        harness.findsOfEach().assert().containsExactly(1, 1)
    }

    @Test
    fun `empty collection list still validates counter and returns empty results`() {
        val harness = Harness(count = 0)
        harness.counterFindResponses += listOf(counter(reserved = 5))
        val batch = harness.reads.read(0, 0)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(0)
        batch.missing.assert().isNull()

        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 0L))
        harness.reads.headOf(0).assert().isNull()

        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 0L),
            Document(ID, 1).append(SEQUENCE, 0L),
        )
        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to null, 1 to null))
        harness.counterFinds.assert().isEqualTo(3) // one each: the tail window, headOf and headsOf
    }

    @Test
    fun `tail read merges interleaved sequences across collections in strict sequence order and honors limit`() {
        val harness = Harness(count = 5, tailBatch = 10)
        harness.counterFindResponses += listOf(counter(reserved = 5))
        harness.holds(0, listOf(streamDoc(2, "a0-2", harness.types[0])))
        harness.holds(1, listOf(streamDoc(5, "a1-5", harness.types[1])))
        harness.holds(3, listOf(streamDoc(3, "a3-3", harness.types[3])))
        harness.holds(4, listOf(streamDoc(1, "a4-1", harness.types[4]), gapDoc(4)))

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "a4-1", 2L to "a0-2", 3L to "a3-3", 5L to "a1-5")
        batch.through.assert().isEqualTo(5)
        batch.missing.assert().isNull()
        harness.findsOfEach().assert().containsExactly(1, 1, 1, 1, 1)

        // With tailBatch = 2, only sequences 1 and 2 are returned though the first and the last collection hold them.
        val limited = Harness(count = 5, tailBatch = 2)
        limited.counterFindResponses += listOf(counter(reserved = 5))
        limited.holds(0, listOf(streamDoc(2, "a0-2", limited.types[0])))
        limited.holds(4, listOf(streamDoc(1, "a4-1", limited.types[4])))
        val firstPage = limited.reads.read(0, 0)
        firstPage.entries.map { it.position.sequence }.assert().containsExactly(1L, 2L)
        firstPage.through.assert().isEqualTo(2)
        firstPage.again.assert().isTrue()
    }

    @Test
    fun `a window whose every sequence has its entry asks no further collection`() {
        val harness = Harness(count = 5, tailBatch = 2)
        harness.counterFindResponses += listOf(counter(reserved = 5))
        harness.holds(0, listOf(streamDoc(2, "a0-2", harness.types[0])))
        harness.holds(1, listOf(streamDoc(1, "a1-1", harness.types[1])))

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.stream.ref.id }.assert().containsExactly("a1-1", "a0-2")
        batch.again.assert().isTrue()
        harness.findsOfEach().assert().containsExactly(1, 1, 0, 0, 0)
    }

    @Test
    fun `a window filled by placeholders still finds the stream a later collection holds at a sealed sequence`() {
        val harness = Harness(count = 5, tailBatch = 2)
        harness.counterFindResponses += listOf(counter(reserved = 5))
        // A sealed block leaves a placeholder at each of its sequences in each collection that holds no stream there.
        harness.holds(0, listOf(sealedDoc(1), sealedDoc(2)))
        harness.holds(4, listOf(sealedDoc(1), streamDoc(2, "a4-2", harness.types[4])))

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(2L to "a4-2")
        batch.through.assert().isEqualTo(2)
        harness.findsOfEach().assert().containsExactly(1, 1, 1, 1, 1)
    }

    @Test
    fun `beyond checks collections one after another and short-circuits on the first hit`() {
        val harness = Harness(count = 5, tailBatch = 2)
        // Window read (1..2): empty, counter reserved = 10 -> triggers beyond(0, 2, known).
        harness.counterFindResponses += listOf(counter(reserved = 10))
        // Past the window, collections 0 to 2 hold nothing and collection 3 a document: 4 must not be asked.
        harness.holds(3, emptyList(), listOf(Document(ID, positionId(0, 8))))

        val batch = harness.reads.read(0, 0)
        batch.missing.assert().isEqualTo(1L)
        harness.counterFinds.assert().isEqualTo(1)
        harness.findsOfEach().assert().containsExactly(2, 2, 2, 2, 1)
    }

    @Test
    fun `mongos confirm reads collections in the same causal session and recovers streams from later ones`() {
        val harness = Harness(count = 5, mongos = true)
        // Window read: seq 1 is a final seal placeholder in the first collection; the others hold nothing yet.
        harness.counterFindResponses += listOf(counter(reserved = 5))
        harness.holds(0, listOf(sealedDoc(1)))
        harness.holds(4, emptyList(), listOf(streamDoc(1, "a4-recovered", harness.types[4])))

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "a4-recovered")
        batch.through.assert().isEqualTo(1)
        // Its window (session-free), then its confirmation (1 counter + 5 confirms in the causal session).
        harness.findsOfEach().assert().containsExactly(2, 2, 2, 2, 2)
        harness.sessions.assert().hasSize(6).allMatch { it === harness.session }
    }

    @Test
    fun `headOf and headsOf merge maximum sequences across multiple collections with zero aggregates`() {
        val harness = Harness(count = 5)
        // headOf(0): counter reserved = 20 -> bounded tail-window find across collections merges max 14 with zero distinct.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 20L))
        harness.holds(0, listOf(Document(PARTITION, 0).append(SEQUENCE, 3L)))
        harness.holds(2, listOf(Document(PARTITION, 0).append(SEQUENCE, 9L)))
        harness.holds(4, listOf(Document(PARTITION, 0).append(SEQUENCE, 14L)))

        harness.reads.headOf(0).assert().isEqualTo(14L)

        // headsOf(listOf(0, 1, 2)):
        // Tail-window find on coll0 hits p2 = 20 (ceiling), p0 = 15, p1 = 10; later collections narrow p0/p1 and skip p2.
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 20L),
            Document(ID, 1).append(SEQUENCE, 20L),
            Document(ID, 2).append(SEQUENCE, 20L),
        )
        harness.holds(
            0,
            listOf(
                Document(PARTITION, 2).append(SEQUENCE, 20L),
                Document(PARTITION, 0).append(SEQUENCE, 15L),
                Document(PARTITION, 1).append(SEQUENCE, 10L),
            ),
        )
        harness.holds(2, listOf(Document(PARTITION, 0).append(SEQUENCE, 17L)))
        harness.holds(4, listOf(Document(PARTITION, 0).append(SEQUENCE, 18L)))

        harness.reads.headsOf(listOf(0, 1, 2)).assert().isEqualTo(mapOf(0 to 18L, 1 to 10L, 2 to 20L))
    }

    @Test
    fun `MongoFrontier settles sequences across multiple collections`() {
        val harness = Harness(count = 5)
        val openBlock = MongoSequencer.OpenBlock("n1", 1L, 3L, listOf(harness.names[0]))
        val counterDoc = counter(reserved = 3, blocks = listOf(openBlock))
        // The counter that caps the frontier, then the one the window is read after.
        harness.counterFindResponses += listOf(counterDoc)
        harness.counterFindResponses += listOf(counterDoc)
        harness.holds(0, listOf(Document(SEQUENCE, 1L)))
        harness.holds(2, listOf(Document(SEQUENCE, 2L)))
        harness.holds(4, listOf(Document(SEQUENCE, 3L)))
        val frontier = MongoFrontier(
            harness.committedCounters,
            harness.collections,
            harness.sequencer,
            window = 10,
            headOf = { 3L },
        )
        frontier.frontierOf(0).assert().isEqualTo(3L)
        harness.findsOfEach().assert().containsExactly(1, 1, 1, 1, 1)
    }

    private fun counter(reserved: Long, blocks: List<MongoSequencer.OpenBlock> = emptyList()): Document {
        val encoded = blocks.map { block ->
            Document("node", block.node)
                .append("from", block.from)
                .append("to", block.to)
                .append("collections", block.collections)
        }
        return Document(SEQUENCE, reserved).append(MongoSequencer.BLOCKS, encoded)
    }

    private fun gapDoc(sequence: Long): Document = placeholderDoc(sequence, GAP_FAILED)

    private fun sealedDoc(sequence: Long): Document = placeholderDoc(sequence, GAP_SEALED)

    private fun placeholderDoc(sequence: Long, reason: String): Document =
        Document(ID, positionId(0, sequence))
            .append(PARTITION, 0)
            .append(SEQUENCE, sequence)
            .append(GAP, reason)

    private fun streamDoc(sequence: Long, id: String, type: AggregateType): Document {
        val stream = EventStreamRecord(
            ref = type.ref("tenant", id),
            version = 1,
            commandId = "c-$id",
            requestId = "r-$id",
            commandType = "$type.Act",
            commitTime = 1_700_000_000_000L,
            events = listOf(EventRecord("$type.Acted", 1, "{}")),
            scope = Scope.NONE,
        )
        return documents.documentOf(0, stream, transport = null)
            .append(ID, positionId(0, sequence))
            .append(SEQUENCE, sequence)
    }

    private inner class Harness(count: Int, tailBatch: Int = 10, mongos: Boolean = false) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        val counterFindResponses = ArrayDeque<List<Document>>()
        var counterFinds = 0
        private val collectionFindResponses = HashMap<String, List<List<Document>>>()
        private val collectionFinds = HashMap<String, Int>()

        /** The session of each find that ran in one. */
        val sessions = ArrayList<ClientSession>()

        val session: ClientSession = mockk(relaxed = true)
        private val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers { foundOf(nextCounter()) }
            every { find(any<ClientSession>(), any<Bson>()) } answers {
                sessions += firstArg<ClientSession>()
                foundOf(nextCounter())
            }
        }
        private val committedRegistry: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { find(any<Bson>()) } answers { foundOf(emptyList()) }
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } answers {
                val name = firstArg<String>()
                val committed = mockk<MongoCollection<Document>> {
                    every { find(any<Bson>()) } answers { foundOf(next(name)) }
                    every { find(any<ClientSession>(), any<Bson>()) } answers {
                        sessions += firstArg<ClientSession>()
                        foundOf(next(name))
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
        val collections: MongoLogCollections = mockk {
            every { knownOrNull() } returns known
            every { known() } returns known
            every { register() } returns known
            every { register(any()) } returns known
        }
        val sequencer = MongoSequencer(mockk(relaxed = true), "reader", MongoEventLog.BLOCK, 2)
        val reads = MongoTailReads(
            client = client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            documents = documents,
            tailBatch = tailBatch,
            committedRegistry = committedRegistry,
            context = context,
            doneBlocks = DoneBlocks(),
            mongos = mongos,
            primary = { FIXED_PRIMARY },
        )

        /** The [index]-th collection answers its next finds with [answers], one each, and those after them with nothing. */
        fun holds(index: Int, vararg answers: List<Document>) {
            collectionFindResponses[names[index]] = answers.toList()
        }

        /** How many finds each collection got, in their order. */
        fun findsOfEach(): List<Int> = names.map { collectionFinds[it] ?: 0 }

        private fun nextCounter(): List<Document> {
            counterFinds++
            return counterFindResponses.removeFirst()
        }

        private fun next(name: String): List<Document> {
            collectionFinds.merge(name, 1, Int::plus)
            val answers = collectionFindResponses[name].orEmpty()
            collectionFindResponses[name] = answers.drop(1)
            return answers.firstOrNull().orEmpty()
        }
    }
}
