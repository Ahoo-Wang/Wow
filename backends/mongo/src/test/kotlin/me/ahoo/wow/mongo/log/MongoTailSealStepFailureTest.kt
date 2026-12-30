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
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoFrozenShapeSupport
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Verifies [MongoTailReads] emits [NodeStepFailed.Step.TAIL_SEAL] when finishing a half-sealed block fails
 * ([MongoHalfSealedBlocks]).
 */
class MongoTailSealStepFailureTest {
    private val seen = mutableListOf<NodeStepFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) seen += event
        }
    }

    @Test
    fun `a half-sealed block whose seal fails emits TAIL_SEAL with exception class name only`() {
        val context = "shop"
        val time = TestTimeSource()
        val reads = failingSealReads(context, time, MongoException("secret-replica-address"))

        reads.read(0, 3)
        time += 30.seconds
        reads.read(0, 3)

        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.TAIL_SEAL, "$context:0", MongoException::class.java.name),
        )
    }

    /** What the look before the seal could not read is no proof either way (#11581): it is told as the seal's failure. */
    @Test
    fun `a failed look for a lost entry emits TAIL_SEAL, and a lost entry found none`() {
        val time = TestTimeSource()
        val lostEntries: MongoLostEntries = mockk {
            every { provenIn(any(), any()) } returns true
        }
        val reads = failingSealReads("shop", time, MongoException("never sealed"), lostEntries)

        reads.read(0, 3)
        time += 30.seconds
        reads.read(0, 3)
        seen.assert().isEmpty()

        every { lostEntries.provenIn(any(), any()) } throws MongoException("secret-replica-address")
        time += 30.seconds
        reads.read(0, 3)
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.TAIL_SEAL, "shop:0", MongoException::class.java.name),
        )
    }

    @Test
    fun `an error fatal to the JVM that a MongoException wraps escapes the read, untold`() {
        val time = TestTimeSource()
        val reads = failingSealReads("shop", time, MongoException("boom", OutOfMemoryError("oom")))

        reads.read(0, 3)
        time += 30.seconds
        assertThrows<OutOfMemoryError> { reads.read(0, 3) }.message.assert().isEqualTo("oom")

        seen.assert().isEmpty()
    }

    /** A store's log leaves a done block 30 seconds before it finishes its seal: the wiring is read, not waited for. */
    @Test
    fun `a MongoStore threads its StoreConfig observer into the tail reads of its log`() {
        val (client, _) = MongoFrozenShapeSupport.recordingMongo(mutableMapOf())
        val store = MongoStore(
            StoreConfig.of("main", "mongo", ddl = Ddl.NONE, development = true, observer = observer),
            client,
            MongoFrozenShapeSupport.DB,
            sharding = MongoSharding.NONE,
        )

        val tailReads = fieldOf(store.log("shop", 1), "tailReads")

        tailReads.assert().isInstanceOf(MongoTailReads::class.java)
        fieldOf(tailReads, "observer").assert().isSameAs(observer)
    }

    private fun fieldOf(owner: Any, name: String): Any =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    /** Reads that finish the seal of a done block, which fails with [failure] unless [lostEntries] keeps the block. */
    private fun failingSealReads(
        context: String,
        time: TestTimeSource,
        failure: MongoException,
        lostEntries: MongoLostEntries = mockk { every { provenIn(any(), any()) } returns false },
    ): MongoTailReads {
        val orderName = MongoNames.of(MongoEventLog.PREFIX, context, "order")
        val block = MongoSequencer.OpenBlock("stopped", 1L, 3L, listOf(orderName))
        val encoded = listOf(
            Document("node", block.node).append("from", block.from).append("to", block.to)
                .append("collections", block.collections),
        )
        val counterDoc = Document(SEQUENCE, 5L).append(MongoSequencer.BLOCKS, encoded)
        val sealedDoc = Document(ID, positionId(0, 1L)).append(PARTITION, 0).append(SEQUENCE, 1L)
            .append(GAP, GAP_SEALED)
        var calls = 0
        var docs = listOf(counterDoc)
        val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                docs = if (++calls >= 3 && calls % 2 == 1) listOf(counterDoc, sealedDoc) else listOf(counterDoc)
                foundOf(docs.take(1))
            }
        }
        val orderRaw: MongoCollection<Document> = mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns this
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
            every { find(any<Bson>()) } answers { foundOf(docs.drop(1)) }
        }
        val database: MongoDatabase = mockk {
            every { getCollection(orderName) } returns orderRaw
            every { getCollection(match { it != orderName }) } returns mockk(relaxed = true)
        }
        val known = listOf(AggregateCollection("order", orderName, database, 5_000L, context))
        val collections: MongoLogCollections = mockk {
            every { known() } returns known
            every { register() } returns known
            every { lists(any()) } returns true
            every { sealRefusal(any()) } returns null
        }
        val sequencer: MongoSequencer = mockk(relaxed = true) {
            every { openBlocks(any()) } answers {
                firstArg<Document?>()?.getList(MongoSequencer.BLOCKS, Document::class.java)
                    ?.map(MongoSequencer.OpenBlock::of).orEmpty()
            }
        }
        val placeholders: MongoLogPlaceholders = mockk {
            every { sealCollections(any(), any()) } throws failure
        }
        return MongoTailReads(
            mockk<MongoClient>(relaxed = true), committedCounters, collections, sequencer, MongoLogDocuments(context),
            tailBatch = 10, committedRegistry = mockk(relaxed = true), context = context,
            doneBlocks = DoneBlocks(30.seconds, time), mongos = false, placeholders = placeholders,
            primary = { FIXED_PRIMARY }, observer = observer, lostEntries = lostEntries,
        )
    }
}
