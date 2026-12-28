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
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.connection.ClusterConnectionMode
import com.mongodb.connection.ClusterDescription
import com.mongodb.connection.ClusterType
import com.mongodb.connection.ServerConnectionState
import com.mongodb.connection.ServerDescription
import com.mongodb.connection.ServerType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * Unit tests for what a read asks before it steps over a final seal placeholder (#7619): a mongos confirms, in the
 * same causal session, only when the run is about to step over one with no entry, and any stream the confirming read
 * recovers is delivered in sequence order; a replica set never starts a session or confirms, and steps over one only
 * when one primary answered the whole read (#11591).
 */
class MongoTailReadsConfirmTest {
    private val context = "shop"
    private val order = AggregateType(context, "order")
    private val refund = AggregateType(context, "refund")
    private val documents = MongoLogDocuments(context)

    @Test
    fun `on a replica set stepping over a final seal placeholder starts no session and sends no confirmation`() {
        val harness = Harness(mongos = false)
        harness.counter = counter(reserved = 5)
        harness.orderDocs = listOf(sealedDoc(sequence = 2))
        val batch = harness.reads.read(0, 1)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(2)
        verify(exactly = 0) { harness.client.startSession(any<ClientSessionOptions>()) }
        harness.confirmFinds.assert().isEmpty()
    }

    @Test
    fun `on a replica set a read whose primary changed steps over no seal placeholder, and the next read delivers`() {
        val old = ElectedPrimary(ServerAddress("a"), ObjectId())
        val elected = ElectedPrimary(ServerAddress("b"), ObjectId())
        mapOf(
            "another member was elected" to listOf(old, elected),
            "the same member was elected again" to listOf(old, old.copy(election = ObjectId())),
            "no primary is known after the read" to listOf(old, null),
            "no primary was known before the read" to listOf(null, elected),
            "no primary was known before or after" to listOf(null, null),
        ).forEach { (row, known) ->
            val harness = Harness(mongos = false)
            // The old primary's counter no longer lists the block; the new one's majority snapshot, older than it,
            // holds the placeholder in order but not yet the stream at the same sequence in refund.
            val answers = known.iterator()
            harness.primary = { answers.next() }
            harness.counter = counter(reserved = 5)
            harness.orderDocs = listOf(streamDoc(1, "o-1", order), sealedDoc(sequence = 2))

            val stale = harness.reads.read(0, 0)
            stale.entries.map { it.stream.ref.id }.assert().describedAs(row).containsExactly("o-1")
            stale.through.assert().describedAs(row).isEqualTo(1)
            stale.missing.assert().describedAs(row).isEqualTo(2L)
            stale.sealing.assert().describedAs(row).isTrue()

            harness.primary = { elected }
            harness.refundDocs = listOf(streamDoc(2, "r-2", refund))
            val next = harness.reads.read(0, stale.through)
            next.entries.map { it.position.sequence to it.stream.ref.id }.assert().describedAs(row)
                .containsExactly(2L to "r-2")
            verify(exactly = 0) { harness.client.startSession(any<ClientSessionOptions>()) }
        }
    }

    @Test
    fun `on a mongos a read with no final seal placeholder to step over sends no confirmation`() {
        val harness = Harness(mongos = true)
        // 1. Streams only.
        harness.counter = counter(reserved = 5)
        harness.orderDocs = listOf(streamDoc(1, "o-1", order))
        harness.reads.read(0, 0).entries.map { it.stream.ref.id }.assert().containsExactly("o-1")
        harness.confirmFinds.assert().isEmpty()

        // 2. Non-final seal placeholder (its block is still listed on the counter).
        harness.counter =
            counter(reserved = 5, blocks = listOf(MongoSequencer.OpenBlock("z", 1, 5, listOf(harness.orderName))))
        harness.orderDocs = listOf(sealedDoc(sequence = 2))
        harness.reads.read(0, 1).through.assert().isEqualTo(1)
        harness.confirmFinds.assert().isEmpty()

        // 3. Final seal placeholder whose sequence already has a stream in the main read.
        harness.counter = counter(reserved = 5)
        harness.orderDocs = listOf(sealedDoc(sequence = 2))
        harness.refundDocs = listOf(streamDoc(2, "r-1", refund))
        harness.reads.read(0, 1).entries.map { it.stream.ref.id }.assert().containsExactly("r-1")
        harness.confirmFinds.assert().isEmpty()

        // 4. Final seal placeholder past a missing sequence (run stops at 2, does not step over 3).
        harness.orderDocs = listOf(sealedDoc(sequence = 3))
        harness.refundDocs = emptyList()
        harness.reads.read(0, 1).through.assert().isEqualTo(1)
        harness.confirmFinds.assert().isEmpty()
    }

    @Test
    fun `on a mongos stepping over a final seal placeholder sends one confirmation in the same causal session`() {
        val harness = Harness(mongos = true)
        harness.counter = counter(reserved = 5)
        harness.orderDocs = listOf(sealedDoc(sequence = 2), streamDoc(3, "o-3", order))

        val batch = harness.reads.read(0, 1)
        batch.entries.map { it.stream.ref.id }.assert().containsExactly("o-3")
        batch.through.assert().isEqualTo(3)
        harness.confirmFinds.map { it.first }.assert().containsExactly(harness.orderName, harness.refundName)
        verify(exactly = 1) {
            harness.client.startSession(match<ClientSessionOptions> { it.isCausallyConsistent == true })
        }
        verify(exactly = 1) { harness.session.close() }
        // The counter and each confirmation share the causal session; window finds stay session-free (no afterClusterTime).
        verify(exactly = 1) { harness.committedCounters.find(harness.session, any<Bson>()) }
        verify(exactly = 1) { harness.committedOrder.find(any<Bson>()) }
        verify(exactly = 1) { harness.committedRefund.find(any<Bson>()) }
        verify(exactly = 1) { harness.committedOrder.find(harness.session, any<Bson>()) }
        verify(exactly = 1) { harness.committedRefund.find(harness.session, any<Bson>()) }
        verify(exactly = 0) { harness.committedCounters.find(any<Bson>()) }
    }

    @Test
    fun `on a mongos a stream the confirmation finds is delivered in sequence order and respects tailBatch`() {
        val harness = Harness(mongos = true, tailBatch = 2)
        // Sequence 1 is a stream, sequence 2 is a final seal placeholder hiding refund stream r-2.
        harness.counter = counter(reserved = 5)
        harness.orderDocs = listOf(streamDoc(1, "o-1", order), sealedDoc(sequence = 2))
        harness.refundConfirmed = listOf(streamDoc(2, "r-2", refund))

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "o-1", 2L to "r-2")
        batch.through.assert().isEqualTo(2)
        harness.confirmFinds.map { it.first }.assert().containsExactly(harness.orderName, harness.refundName)
    }

    @Test
    fun `on a mongos the confirmation asks no further collection once each sequence has its stream`() {
        val harness = Harness(mongos = true)
        harness.counter = counter(reserved = 5)
        harness.refundDocs = listOf(sealedDoc(sequence = 2))
        harness.orderConfirmed = listOf(streamDoc(2, "o-2", order))

        harness.reads.read(0, 1).entries.map { it.stream.ref.id }.assert().containsExactly("o-2")
        harness.confirmFinds.map { it.first }.assert().containsExactly(harness.orderName)
    }

    @Test
    fun `a contiguous sealed span confirms by id range while non-contiguous sealed sequences confirm by id in`() {
        val harness = Harness(mongos = true)
        // Contiguous sealed span 2..4 -> $gte / $lte filter.
        harness.counter = counter(reserved = 10)
        harness.orderDocs = listOf(sealedDoc(sequence = 2), sealedDoc(sequence = 3), sealedDoc(sequence = 4))
        harness.reads.read(0, 1)
        harness.confirmFinds.map { it.second }.distinct().single().assert()
            .contains("\"\$gte\": ${positionId(0, 2)}")
            .contains("\"\$lte\": ${positionId(0, 4)}")
            .contains("\"\$exists\": true")

        // Non-contiguous sealed sequences 2 and 4 with stream at 3 -> $in filter (does not re-fetch sequence 3).
        harness.confirmFinds.clear()
        harness.orderDocs = listOf(sealedDoc(sequence = 2), streamDoc(3, "o-3", order), sealedDoc(sequence = 4))
        harness.reads.read(0, 1)
        harness.confirmFinds.map { it.second }.distinct().single().assert()
            .contains("\"\$in\": [${positionId(0, 2)}, ${positionId(0, 4)}]")
            .contains("\"\$exists\": true")
    }

    @Test
    fun `read refuses a partition whose counter document is missing on replica set and mongos`() {
        val expected = "The log of $context has no counter of partition 0."
        // Replica set: entries exist in collections, counter document is absent.
        val replica = Harness(mongos = false)
        replica.orderDocs = listOf(streamDoc(1, "o-1", order))
        assertThrownBy<IllegalStateException> { replica.reads.read(0, 0) }.hasMessage(expected)

        // Mongos: counter document is absent; refusal still closes the causal session without confirming.
        val sharded = Harness(mongos = true)
        sharded.orderDocs = listOf(sealedDoc(sequence = 2))
        assertThrownBy<IllegalStateException> { sharded.reads.read(0, 1) }.hasMessage(expected)
        verify(exactly = 1) { sharded.session.close() }
        sharded.confirmFinds.assert().isEmpty()
    }

    @Test
    fun `read treats a counter document without a sequence field as zero reserved`() {
        val harness = Harness(mongos = false, tailBatch = 2)
        // Counter document is present, but lacks the `sequence` field.
        harness.counter = Document()
        harness.orderDocs = listOf(sealedDoc(sequence = 2))
        val batch = harness.reads.read(0, 1)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(1)
        batch.missing.assert().isEqualTo(2L)
        batch.sealing.assert().isTrue()

        // Counter without sequence also triggers unread=false when nothing is past run.
        harness.orderDocs = emptyList()
        val empty = harness.reads.read(0, 0)
        empty.entries.assert().isEmpty()
        empty.through.assert().isEqualTo(0)
        empty.missing.assert().isNull()

        // Counter with sequence past end exercises the non-null sequence path of unread/pastWindow.
        harness.counter = counter(reserved = 10)
        val beyond = harness.reads.read(0, 0)
        beyond.through.assert().isEqualTo(0)
        beyond.missing.assert().isNull()
    }

    @Test
    fun `MongoEventLog wires electedPrimary so a primary failover mid-window does not step over a seal placeholder`(): Unit =
        runBlocking {
            val primaryA = replicaPrimary("a", ObjectId())
            val primaryB = replicaPrimary("b", ObjectId())
            var cluster = primaryA
            var orderReads = 0
            var refundReads = 0
            val client = failoverClient(
                cluster = { cluster },
                onOrderFind = {
                    if (++orderReads == 1) cluster = primaryB
                    listOf(sealedDoc(sequence = 2), streamDoc(3, "o-3", order))
                },
                onRefundFind = {
                    if (++refundReads == 1) emptyList() else listOf(streamDoc(2, "r-2", refund))
                },
            )
            val log = MongoEventLog(
                client = client,
                databaseName = "wow",
                context = context,
                partitions = 1,
                options = MongoEventLogOptions(
                    pollInterval = 1.milliseconds,
                    maxPollInterval = 1.milliseconds,
                    ddl = Ddl.NONE,
                ),
            )

            // If MongoEventLog did not wire client::electedPrimary, poll 1 would step over seq 2 and emit o-3 first.
            val delivered = log.tail(0, after = 1L).take(2).toList()
            delivered.map { it.position.sequence to it.stream.ref.id }.assert()
                .containsExactly(2L to "r-2", 3L to "o-3")
            orderReads.assert().isEqualTo(2)
            refundReads.assert().isEqualTo(2)
        }

    private fun failoverClient(
        cluster: () -> ClusterDescription,
        onOrderFind: () -> List<Document>,
        onRefundFind: () -> List<Document>,
    ): MongoClient {
        val orderName = MongoNames.of(MongoEventLog.PREFIX, context, order.name)
        val refundName = MongoNames.of(MongoEventLog.PREFIX, context, refund.name)
        val countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
        val committedCounters = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } answers { foundOf(listOf(counter(reserved = 5))) }
        }
        val registryCol = mockk<MongoCollection<Document>>(relaxed = true) {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { withReadConcern(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { find(any<Bson>()) } answers {
                foundOf(
                    listOf(
                        Document(ID, orderName).append(MongoEventLog.CONTEXT, context)
                            .append(MongoEventLog.AGGREGATE, order.name),
                        Document(ID, refundName).append(MongoEventLog.CONTEXT, context)
                            .append(MongoEventLog.AGGREGATE, refund.name),
                    ),
                )
            }
        }
        val formatCol = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } answers {
                foundOf(
                    listOf(
                        Document(ID, orderName).append(VERSION, MongoEventLog.FORMAT),
                        Document(ID, refundName).append(VERSION, MongoEventLog.FORMAT),
                    ),
                )
            }
        }
        val countersRaw = mockk<MongoCollection<Document>>(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns committedCounters
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withCodecRegistry(any()) } returns this
            every { getCollection(countersName) } returns countersRaw
            every { getCollection(MongoEventLog.REGISTRY) } returns registryCol
            every { getCollection(MongoFormat.COLLECTION) } returns formatCol
            every { getCollection(orderName) } returns majorityCollection(onOrderFind)
            every { getCollection(refundName) } returns majorityCollection(onRefundFind)
        }
        val adminDb = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { runCommand(any<Bson>()) } returns Document("ok", 1.0).append("setName", "rs0")
        }
        return mockk {
            every { getDatabase("admin") } returns adminDb
            every { getDatabase("wow") } returns database
            every { clusterDescription } answers { cluster() }
        }
    }

    private fun majorityCollection(onFind: () -> List<Document>): MongoCollection<Document> {
        val committed = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } answers { foundOf(onFind()) }
        }
        return mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns committed
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
    }

    private fun replicaPrimary(host: String, election: ObjectId): ClusterDescription = ClusterDescription(
        ClusterConnectionMode.MULTIPLE,
        ClusterType.REPLICA_SET,
        listOf(
            ServerDescription.builder()
                .address(ServerAddress(host))
                .ok(true)
                .state(ServerConnectionState.CONNECTED)
                .type(ServerType.REPLICA_SET_PRIMARY)
                .electionId(election)
                .build(),
        ),
    )

    private fun counter(reserved: Long, blocks: List<MongoSequencer.OpenBlock> = emptyList()): Document {
        val encoded = blocks.map { block ->
            Document("node", block.node)
                .append("from", block.from)
                .append("to", block.to)
                .append("collections", block.collections)
        }
        return Document(SEQUENCE, reserved).append(MongoSequencer.BLOCKS, encoded)
    }

    private fun sealedDoc(sequence: Long): Document =
        Document(ID, positionId(0, sequence))
            .append(PARTITION, 0)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_SEALED)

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

    private inner class Harness(mongos: Boolean, tailBatch: Int = 10) {
        val orderName: String = MongoNames.of(MongoEventLog.PREFIX, context, order.name)
        val refundName: String = MongoNames.of(MongoEventLog.PREFIX, context, refund.name)

        /** The partition's counter, null for a store that lost it. */
        var counter: Document? = null

        /** What each collection's window holds, and what a confirming read (its filter asks for a `version`) finds. */
        var orderDocs: List<Document> = emptyList()
        var refundDocs: List<Document> = emptyList()
        var orderConfirmed: List<Document> = emptyList()
        var refundConfirmed: List<Document> = emptyList()

        /** The confirming reads sent: the collection and the filter, as JSON. */
        val confirmFinds = ArrayList<Pair<String, String>>()

        /** What the driver answers each time it is asked for the replica set's primary. */
        var primary: () -> ElectedPrimary? = { ElectedPrimary(ServerAddress(), election = null) }

        val session: ClientSession = mockk(relaxed = true)
        val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers { foundOf(listOfNotNull(counter)) }
            every { find(any<ClientSession>(), any<Bson>()) } answers { foundOf(listOfNotNull(counter)) }
        }
        val committedOrder = committed(orderName, { orderDocs }, { orderConfirmed })
        val committedRefund = committed(refundName, { refundDocs }, { refundConfirmed })
        private val claimsRaw: MongoCollection<Document> = mockk(relaxed = true) {
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
        private val orderRaw = raw(committedOrder)
        private val refundRaw = raw(committedRefund)
        private val database: MongoDatabase = mockk {
            every { getCollection(orderName) } returns orderRaw
            every { getCollection(refundName) } returns refundRaw
            every { getCollection(match { it.startsWith("wow_claim__") }) } returns claimsRaw
        }
        private val known = listOf(
            AggregateCollection(order.name, orderName, database, 5_000L, context),
            AggregateCollection(refund.name, refundName, database, 5_000L, context),
        )
        private val collections: MongoLogCollections = mockk {
            every { known() } returns known
            every { register() } returns known
        }
        private val sequencer = MongoSequencer(mockk(relaxed = true), "reader", MongoEventLog.BLOCK, 1)
        val reads = MongoTailReads(
            client,
            committedCounters,
            collections,
            sequencer,
            documents,
            tailBatch,
            mockk(relaxed = true),
            context,
            DoneBlocks(),
            mongos,
            primary = { primary() },
        )

        /** A collection's majority reads: strict, so that any read but a `find` by a filter fails the test. */
        private fun committed(
            name: String,
            window: () -> List<Document>,
            confirmed: () -> List<Document>,
        ): MongoCollection<Document> {
            fun answer(filter: Bson): List<Document> {
                val json = filter.toBsonDocument().toJson()
                if (VERSION !in json) return window()
                confirmFinds += name to json
                return confirmed()
            }
            return mockk {
                every { find(any<Bson>()) } answers { foundOf(answer(firstArg())) }
                every { find(any<ClientSession>(), any<Bson>()) } answers { foundOf(answer(secondArg())) }
            }
        }

        private fun raw(committed: MongoCollection<Document>): MongoCollection<Document> = mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns committed
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
    }
}
