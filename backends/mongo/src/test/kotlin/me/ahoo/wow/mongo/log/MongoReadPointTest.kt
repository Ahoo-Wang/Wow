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
import com.mongodb.ReadConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.model.Filters
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import org.bson.BsonDocument
import org.bson.BsonTimestamp
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Verifies the MongoDB causal read seam ([MongoReadPoint] + [MongoClaimedLog]): a linearizable claim read captures
 * an immutable cluster and operation time and threads it explicitly through [MongoClaimedLog] into [MongoLogAccess.aggregates],
 * [MongoAggregateReads.read], and [MongoAggregateReads.positionOf] across suspension and dispatcher hops, while
 * falling back cleanly on a standalone development server or when read outside a claim.
 */
class MongoReadPointTest {
    private val context = "shop"
    private val type = AggregateType(context, "order")
    private val ref = type.ref("tenant", "o-1")
    private val documents = MongoLogDocuments(context)

    @Test
    fun `MongoClaimedLog propagates immutable claimPoint explicitly to aggregates, read, and positionOf`(): Unit =
        runBlocking {
            val clusterTime = BsonDocument("clusterTime", BsonTimestamp(1_700_000_000, 7))
            val operationTime = BsonTimestamp(1_700_000_000, 5)
            val claimSession = mockk<ClientSession>(relaxed = true) {
                every { this@mockk.clusterTime } returns clusterTime
                every { this@mockk.operationTime } returns operationTime
            }
            val aggregatesSession = mockk<ClientSession>(relaxed = true)
            val readSession = mockk<ClientSession>(relaxed = true)
            val positionSession = mockk<ClientSession>(relaxed = true)
            val client = mockk<MongoClient> {
                every { startSession(any<ClientSessionOptions>()) } returnsMany
                    listOf(claimSession, aggregatesSession, readSession, positionSession)
            }
            val walk = AccessWalk.first("region:string", mapOf(0 to 4L))
            val (access, reads) = replicatedHarness(
                client,
                walk,
                claimSession,
                aggregatesSession,
                readSession,
                positionSession,
            )

            val (claimedWalk, point) = access.claimPoint(type)
            claimedWalk.assert().isEqualTo(walk)
            checkNotNull(point)
            verify(exactly = 1) { claimSession.close() }

            // Mutating the source BsonDocument after capture must not mutate the immutable MongoReadPoint.
            clusterTime.append("clusterTime", BsonTimestamp(999, 1))
            val expectedCluster = BsonDocument("clusterTime", BsonTimestamp(1_700_000_000, 7))
            point.clusterTime.assert().isEqualTo(expectedCluster)

            val claimed = MongoClaimedLog(type, claimedWalk, point, reads, access)
            val gate = suspend { block: suspend () -> List<EventStreamRecord> ->
                delay(5)
                withContext(Dispatchers.Default) { block() }
            }
            claimed.aggregates(after = null, limit = 10).refs.assert().containsExactly(ref)
            gate { claimed.read(ref).toList() }.map { it.version }.assert().containsExactly(1)
            claimed.positionOf(ref, 1).assert().isEqualTo(LogPosition(0, 1L))

            verify(exactly = 4) {
                client.startSession(match<ClientSessionOptions> { it.isCausallyConsistent == true })
            }
            listOf(aggregatesSession, readSession, positionSession).forEach { session ->
                verify(exactly = 1) {
                    session.advanceClusterTime(expectedCluster)
                    session.advanceOperationTime(operationTime)
                    session.close()
                }
            }
        }

    private fun replicatedHarness(
        client: MongoClient,
        walk: AccessWalk,
        claimSession: ClientSession,
        aggregatesSession: ClientSession,
        readSession: ClientSession,
        positionSession: ClientSession,
    ): Pair<MongoLogAccess, MongoAggregateReads> {
        val walkDoc = Document(MongoEventLog.ACCESS_WALK, MongoLogAccess.documentOf(walk))
        val linearizableWalks = mockk<MongoCollection<Document>> {
            every { find(claimSession, any<Bson>()) } returns findIterableOf(listOf(walkDoc))
        }
        val walks = mockk<MongoCollection<Document>> {
            every { withReadConcern(ReadConcern.LINEARIZABLE) } returns linearizableWalks
        }
        val keyDoc = Document(MongoEventLog.TENANT_ID, ref.tenantId).append(MongoEventLog.AGGREGATE_ID, ref.id)
        val posDoc = Document(MongoEventLog.PARTITION, 0).append(MongoEventLog.SEQUENCE, 1L)
        val streamDoc = documents.documentOf(
            0,
            EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Place",
                commitTime = 1_700_000_000_000L,
                events = listOf(EventRecord("shop.order.Placed", 1, "{}")),
                scope = Scope.NONE,
                appendId = "append-1",
            ),
            transport = null,
        )
        val committed = mockk<MongoCollection<Document>> {
            every { find(aggregatesSession, any<Bson>()) } returns findIterableOf(listOf(keyDoc))
            every { find(readSession, any<Bson>()) } returns findIterableOf(listOf(streamDoc))
            every { find(positionSession, any<Bson>()) } returns findIterableOf(listOf(posDoc))
        }
        val aggCollection = mockk<AggregateCollection> {
            every { aggregate } returns type.name
            every { this@mockk.committed } returns committed
        }
        val collections = mockk<MongoLogCollections> {
            every { registryOf(type) } returns Filters.eq("_id", "wow_log__shop__order")
            every { existing(type) } returns aggCollection
            every { of(type) } returns aggCollection
        }
        val lookups = MongoLogLookups(1, documents)
        val access = MongoLogAccess(client, standalone = false, Dispatchers.Default, collections, lookups, walks, 1)
        val reads = MongoAggregateReads(
            client,
            standalone = false,
            Dispatchers.Default,
            collections,
            documents,
            lookups,
            LastSequences(16),
            1,
        )
        return access to reads
    }

    @Test
    fun `standalone server skips linearizable concern and causal sessions`(): Unit = runBlocking {
        val client = mockk<MongoClient>()
        val walk = AccessWalk.first("region:string", mapOf(0 to 2L))
        val walkDoc = Document(MongoEventLog.ACCESS_WALK, MongoLogAccess.documentOf(walk))
        val walks = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns findIterableOf(listOf(walkDoc))
        }
        val collections = mockk<MongoLogCollections> {
            every { registryOf(type) } returns Filters.eq("_id", "wow_log__shop__order")
        }
        val access = MongoLogAccess(client, standalone = true, Dispatchers.Unconfined, collections, mockk(), walks, 1)

        access.walk(type).assert().isEqualTo(walk)
        val (claimed, point) = access.claimPoint(type)
        claimed.assert().isEqualTo(walk)
        point.assert().isNull()
        verify(exactly = 0) { client.startSession(any<ClientSessionOptions>()) }
    }

    @Test
    fun `withCausalSession skips session when point is null, empty, or standalone`() {
        val client = mockk<MongoClient>()
        val nonEmpty = MongoReadPoint(BsonDocument("clusterTime", BsonTimestamp(1, 1)), BsonTimestamp(1, 1))
        val empty = MongoReadPoint(clusterTime = null, operationTime = null)

        (null as MongoReadPoint?).withCausalSession(client, standalone = false) { it != null }.assert().isFalse()
        empty.withCausalSession(client, standalone = false) { it != null }.assert().isFalse()
        nonEmpty.withCausalSession(client, standalone = true) { it != null }.assert().isFalse()
        verify(exactly = 0) { client.startSession(any<ClientSessionOptions>()) }
    }

    private fun findIterableOf(docs: List<Document>): FindIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val iterator = docs.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { iterator.hasNext() }
                every { next() } answers { iterator.next() }
            }
        }
        return mockk(relaxed = true) {
            every { projection(any<Bson>()) } returns this
            every { sort(any<Bson>()) } returns this
            every { limit(any()) } returns this
            every { batchSize(any()) } returns this
            every { first() } answers { docs.firstOrNull() }
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }
}
