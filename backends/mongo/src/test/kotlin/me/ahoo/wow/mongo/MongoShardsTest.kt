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

package me.ahoo.wow.mongo

import com.mongodb.MongoCommandException
import com.mongodb.MongoNamespace
import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.ListCollectionNamesIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * The shard commands a store sends a mongos (decision D277), against a driver that records them: the real cluster
 * runs them in `MongoShardingTest` (`test/mongo-cluster/cluster.sh test sharded`).
 */
class MongoShardsTest {
    /** The commands the admin database received, by name, and how each is answered. */
    private val commands = mutableListOf<Document>()
    private val refused = mutableSetOf<String>()
    private var shards = listOf("sh1", "sh2")
    private var hello = Document("msg", "isdbgrid")
    private var documents = 0L
    private var chunks = 1L

    private val admin: MongoDatabase = mockk {
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { runCommand(any<Bson>()) } answers {
            val command = firstArg<Document>()
            commands += command
            val name = command.keys.first()
            if (name in refused) throw MongoCommandException(error(name), ServerAddress())
            when (name) {
                "hello" -> hello
                "listShards" -> Document("shards", shards.map { Document("_id", it) })
                else -> Document("ok", 1)
            }
        }
    }
    private val config: MongoDatabase = mockk {
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { getCollection("collections") } returns mockk {
            every { find(any<Bson>()) } returns mockk<FindIterable<Document>> {
                every { first() } returns Document("_id", NAMESPACE).append("uuid", "uuid-1")
            }
        }
        every { getCollection("chunks") } returns mockk {
            every { countDocuments(any<Bson>()) } answers { chunks }
        }
    }
    private val client = mockk<MongoClient> {
        every { getDatabase("admin") } returns admin
        every { getDatabase("config") } returns config
    }
    private var collectionExists = true
    private val database: MongoDatabase = mockk {
        every { name } returns "wow"
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { listCollectionNames() } answers {
            mockk<ListCollectionNamesIterable> {
                every { filter(any()) } returns this
                every { first() } answers { if (collectionExists) "wow_log__shop__order" else null }
            }
        }
    }
    private val index = slot<Bson>()
    private var listedIndexes: List<Document>? = null
    private var createConflict: Int? = null
    private val collection: MongoCollection<Document> = mockk {
        every { withTimeout(any(), any()) } answers { self as MongoCollection<Document> }
        every { namespace } returns MongoNamespace(NAMESPACE)
        every { createIndex(capture(index), any<IndexOptions>()) } answers {
            createConflict?.let { code ->
                throw MongoCommandException(
                    BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(code))
                        .append("errmsg", BsonString("index conflict")),
                    ServerAddress(),
                )
            }
            MongoShards.SHARD_KEY
        }
        every { listIndexes() } answers {
            val docs = listedIndexes ?: listOf(
                Document("name", "_id_").append("key", Document("_id", 1)),
                Document("name", MongoShards.SHARD_KEY).append("key", Document.parse(index.captured.toBsonDocument().toJson())),
            )
            mockk<ListIndexesIterable<Document>> {
                every { into(any<ArrayList<Document>>()) } answers {
                    firstArg<ArrayList<Document>>().apply { addAll(docs) }
                }
            }
        }
        every { estimatedDocumentCount() } answers { documents }
    }

    @Test
    fun `a mongos is told by its hello, and sharding auto asks only with ddl auto`() {
        MongoShards.isMongos(client).assert().isTrue()
        MongoSharding.AUTO.shards(client, Ddl.AUTO).assert().isTrue()
        hello = Document("isWritablePrimary", true)
        MongoShards.isMongos(client).assert().isFalse()
        MongoSharding.AUTO.shards(client, Ddl.AUTO).assert().isFalse()
    }

    @Test
    fun `a new log collection is sharded by partition, split into ranges and its chunks spread in turn`() {
        MongoShards.shardLog(client, database, collection, 4)
        index.captured.toBsonDocument().assert().isEqualTo(
            BsonDocument("partition", BsonInt32(1)).append("_id", BsonInt32(1))
        )
        commands.first { it.containsKey("shardCollection") }.assert()
            .isEqualTo(Document("shardCollection", NAMESPACE).append("key", Document("partition", 1)))
        commands.filter { it.containsKey("split") }.map { it["middle"] }.assert()
            .containsExactly(Document("partition", 1), Document("partition", 2), Document("partition", 3))
        commands.filter { it.containsKey("moveChunk") }.map { it["find"] to it["to"] }.assert().containsExactly(
            Document("partition", 0) to "sh1",
            Document("partition", 1) to "sh2",
            Document("partition", 2) to "sh1",
            Document("partition", 3) to "sh2",
        )
    }

    @Test
    fun `a 64-partition log collection splits into roughly 2 contiguous ranges per shard instead of 64 chunks`() {
        MongoShards.shardLog(client, database, collection, 64)
        commands.filter { it.containsKey("split") }.map { it["middle"] }.assert().containsExactly(
            Document("partition", 16),
            Document("partition", 32),
            Document("partition", 48),
        )
        commands.filter { it.containsKey("moveChunk") }.map { it["find"] to it["to"] }.assert().containsExactly(
            Document("partition", 0) to "sh1",
            Document("partition", 16) to "sh2",
            Document("partition", 32) to "sh1",
            Document("partition", 48) to "sh2",
        )
    }

    @Test
    fun `a 64-partition log collection on 3 shards splits into 6 balanced contiguous ranges`() {
        shards = listOf("sh1", "sh2", "sh3")
        MongoShards.shardLog(client, database, collection, 64)
        commands.filter { it.containsKey("split") }.map { it["middle"] }.assert().containsExactly(
            Document("partition", 11),
            Document("partition", 22),
            Document("partition", 33),
            Document("partition", 44),
            Document("partition", 54),
        )
        commands.filter { it.containsKey("moveChunk") }.map { it["find"] to it["to"] }.assert().containsExactly(
            Document("partition", 0) to "sh1",
            Document("partition", 11) to "sh2",
            Document("partition", 22) to "sh3",
            Document("partition", 33) to "sh1",
            Document("partition", 44) to "sh2",
            Document("partition", 54) to "sh3",
        )
    }

    @Test
    fun `a log collection of one partition is sharded, its chunks and the shards never asked about`() {
        MongoShards.shardLog(client, database, collection, 1)
        commands.assert()
            .containsExactly(Document("shardCollection", NAMESPACE).append("key", Document("partition", 1)))
        verify(exactly = 0) { client.getDatabase("config") }
    }

    @Test
    fun `the ranges of a log's partitions should be two a shard, no more than the partitions`() {
        MongoShards.logChunkBounds(64, 2).assert().containsExactly(0, 16, 32, 48)
        MongoShards.logChunkBounds(64, 3).assert().containsExactly(0, 11, 22, 33, 44, 54)
        MongoShards.logChunkBounds(8, 2).assert().containsExactly(0, 2, 4, 6)
        MongoShards.logChunkBounds(4, 2).assert().containsExactly(0, 1, 2, 3)
        MongoShards.logChunkBounds(4, 3).assert().containsExactly(0, 1, 2, 3)
        MongoShards.logChunkBounds(2, 2).assert().containsExactly(0, 1)
        // More shards than partitions, and a count of shards whose ranges pass an Int.
        MongoShards.logChunkBounds(2, 5).assert().containsExactly(0, 1)
        MongoShards.logChunkBounds(4, Int.MAX_VALUE).assert().containsExactly(0, 1, 2, 3)
    }

    @Test
    fun `there should be no ranges to split into for one partition, or without a second shard`() {
        listOf(0, 1, 2, 64).forEach { shards ->
            MongoShards.logChunkBounds(1, shards).assert().describedAs("1 partition, $shards shards").isEmpty()
        }
        listOf(2, 4, 8, 16, 64, 4096).forEach { partitions ->
            MongoShards.logChunkBounds(partitions, 0).assert().describedAs("$partitions partitions, 0 shards").isEmpty()
            MongoShards.logChunkBounds(partitions, 1).assert().describedAs("$partitions partitions, 1 shard").isEmpty()
        }
    }

    @Test
    fun `the ranges should cover every partition once and leave the shards within one partition of each other`() {
        for (partitions in listOf(2, 4, 8, 16, 64, 4096)) {
            for (shardCount in listOf(2, 3, 4, 5, 7, 8, 16, 31, 32, 33, 64, 65, 100, 5000)) {
                val case = "$partitions partitions, $shardCount shards"
                val bounds = MongoShards.logChunkBounds(partitions, shardCount)
                bounds.size.assert().describedAs(case).isEqualTo(minOf(partitions, shardCount * 2))
                bounds.first().assert().describedAs(case).isZero()
                // Each range runs to the next one's first partition, the last to the end: contiguous, none empty.
                val sizes = bounds.zip(bounds.drop(1) + partitions) { from, until -> until - from }
                sizes.min().assert().describedAs(case).isPositive()
                (sizes.max() - sizes.min()).assert().describedAs(case).isLessThanOrEqualTo(1)
                sizes.sum().assert().describedAs(case).isEqualTo(partitions)
                val held = IntArray(shardCount)
                sizes.forEachIndexed { index, size -> held[index % shardCount] += size }
                (held.max() - held.min()).assert().describedAs(case).isLessThanOrEqualTo(1)
            }
        }
    }

    @Test
    fun `a snapshot collection is sharded by tenant and the aggregate id's hash, and left to the balancer`() {
        MongoShards.shardSnapshots(client, database, collection)
        index.captured.toBsonDocument().assert()
            .isEqualTo(BsonDocument("tenant_id", BsonInt32(1)).append("aggregate_id", BsonString("hashed")))
        commands.single { it.containsKey("shardCollection") }["key"].assert()
            .isEqualTo(Document("tenant_id", 1).append("aggregate_id", "hashed"))
        commands.filter { it.containsKey("split") || it.containsKey("moveChunk") }.assert().isEmpty()
    }

    @Test
    fun `a reservation collection is sharded by tenant and the hash of the key's digest, and left to the balancer`() {
        MongoShards.shardReservations(client, database, collection)
        index.captured.toBsonDocument().assert()
            .isEqualTo(BsonDocument("tenant_id", BsonInt32(1)).append("key_digest", BsonString("hashed")))
        commands.single { it.containsKey("shardCollection") }["key"].assert()
            .isEqualTo(Document("tenant_id", 1).append("key_digest", "hashed"))
        commands.filter { it.containsKey("split") || it.containsKey("moveChunk") }.assert().isEmpty()
    }

    @Test
    fun `a claims collection is sharded by tenant and the request id's hash, and left to the balancer`() {
        MongoShards.shardClaims(client, database, collection)
        index.captured.toBsonDocument().assert()
            .isEqualTo(BsonDocument("tenant_id", BsonInt32(1)).append("request_id", BsonString("hashed")))
        commands.single { it.containsKey("shardCollection") }["key"].assert()
            .isEqualTo(Document("tenant_id", 1).append("request_id", "hashed"))
        commands.filter { it.containsKey("split") || it.containsKey("moveChunk") }.assert().isEmpty()
    }

    @Test
    fun `a collection with documents, chunks already or one shard is not spread again`() {
        documents = 5
        MongoShards.shardLog(client, database, collection, 4)
        documents = 0
        chunks = 4
        MongoShards.shardLog(client, database, collection, 4)
        chunks = 1
        shards = listOf("sh1")
        MongoShards.shardLog(client, database, collection, 4)
        commands.filter { it.containsKey("split") || it.containsKey("moveChunk") }.assert().isEmpty()
        verify(exactly = 3) { admin.runCommand(match<Document> { it.containsKey("shardCollection") }) }
    }

    @Test
    fun `a split or a move refused is left to the balancer, the others still run`() {
        refused += "split"
        MongoShards.shardLog(client, database, collection, 2)
        commands.count { it.containsKey("moveChunk") }.assert().isEqualTo(2)
    }

    @Test
    fun `a collection sharded by another key is refused`() {
        refused += "shardCollection"
        assertThrownBy<IllegalStateException> { MongoShards.shardLog(client, database, collection, 2) }
            .message().contains("cannot be sharded by")
    }

    @Test
    fun `shard refuses an existing shard_key index with wrong keys or options before calling shardCollection`() {
        createConflict = INDEX_OPTIONS_CONFLICT
        listedIndexes = listOf(
            Document("name", MongoShards.SHARD_KEY)
                .append("key", Document("tenant_id", 1).append("aggregate_id", 1))
                .append("unique", true),
        )
        assertThrownBy<IllegalStateException> { MongoShards.shardSnapshots(client, database, collection) }
            .message()
            .contains("The index shard_key of wow_log__shop__order is not the one this version of Wow creates")
            .contains("its key is")
            .contains("it is unique, and Wow's is not")
        commands.filter { it.containsKey("shardCollection") }.assert().isEmpty()
    }

    @Test
    fun `check helpers pass when collection or shard_key is absent or matches, and refuse when it differs`() {
        collectionExists = false
        MongoShards.checkReservations(database, collection)
        MongoShards.checkClaims(database, collection)
        verify(exactly = 0) { collection.listIndexes() }

        collectionExists = true
        listedIndexes = listOf(Document("name", "_id_").append("key", Document("_id", 1)))
        MongoShards.checkLog(collection)
        MongoShards.checkTimers(collection)
        MongoShards.checkSnapshots(collection)
        MongoShards.checkReservations(database, collection)
        MongoShards.checkClaims(database, collection)

        listedIndexes = listOf(
            Document("name", MongoShards.SHARD_KEY).append("key", Document("partition", 1).append("_id", 1)),
        )
        MongoShards.checkLog(collection)
        MongoShards.checkTimers(collection)

        listedIndexes = listOf(
            Document("name", MongoShards.SHARD_KEY).append("key", Document("partition", 1)),
        )
        assertThrownBy<IllegalStateException> { MongoShards.checkLog(collection) }
            .message().contains(
                "The index shard_key of wow_log__shop__order is not the one this version of Wow creates",
            )
        assertThrownBy<IllegalStateException> { MongoShards.checkTimers(collection) }
            .message().contains("its key is")

        listedIndexes = listOf(
            Document("name", MongoShards.SHARD_KEY).append("key", Document("tenant_id", 1).append("aggregate_id", 1)),
        )
        assertThrownBy<IllegalStateException> { MongoShards.checkSnapshots(collection) }
            .message().contains("its key is")

        listedIndexes = listOf(
            Document("name", MongoShards.SHARD_KEY).append("key", Document("tenant_id", 1).append("key_digest", 1)),
        )
        assertThrownBy<IllegalStateException> { MongoShards.checkReservations(database, collection) }
            .message().contains("its key is")

        listedIndexes = listOf(
            Document("name", MongoShards.SHARD_KEY).append("key", Document("tenant_id", 1).append("request_id", 1)),
        )
        assertThrownBy<IllegalStateException> { MongoShards.checkClaims(database, collection) }
            .message().contains("its key is")
    }

    @Test
    fun `shard and check accept pre-created shard indexes with matching keys under MongoDB default names (#11545)`() {
        createConflict = INDEX_OPTIONS_CONFLICT

        listedIndexes = listOf(
            Document("name", "_id_").append("key", Document("_id", 1)),
            Document("name", "tenant_id_1_key_digest_hashed")
                .append("key", Document("tenant_id", 1).append("key_digest", "hashed")),
        )
        MongoShards.shardReservations(client, database, collection)
        MongoShards.checkReservations(database, collection)

        listedIndexes = listOf(
            Document("name", "_id_").append("key", Document("_id", 1)),
            Document("name", "partition_1__id_1").append("key", Document("partition", 1).append("_id", 1)),
        )
        MongoShards.shardLog(client, database, collection, 2)
        MongoShards.checkLog(collection)
        MongoShards.checkTimers(collection)

        listedIndexes = listOf(
            Document("name", "_id_").append("key", Document("_id", 1)),
            Document("name", "tenant_id_1_aggregate_id_hashed")
                .append("key", Document("tenant_id", 1).append("aggregate_id", "hashed")),
        )
        MongoShards.shardSnapshots(client, database, collection)
        MongoShards.checkSnapshots(collection)

        listedIndexes = listOf(
            Document("name", "_id_").append("key", Document("_id", 1)),
            Document("name", "tenant_id_1_request_id_hashed")
                .append("key", Document("tenant_id", 1).append("request_id", "hashed")),
        )
        MongoShards.shardClaims(client, database, collection)
        MongoShards.checkClaims(database, collection)
    }

    @Test
    fun `shard and check refuse a key-matched shard index under another name when its options differ (#11545)`() {
        createConflict = INDEX_OPTIONS_CONFLICT
        listedIndexes = listOf(
            Document("name", "_id_").append("key", Document("_id", 1)),
            Document("name", "tenant_id_1_key_digest_hashed")
                .append("key", Document("tenant_id", 1).append("key_digest", "hashed"))
                .append("sparse", true),
        )
        assertThrownBy<IllegalStateException> { MongoShards.shardReservations(client, database, collection) }
            .message()
            .contains("The index tenant_id_1_key_digest_hashed of wow_log__shop__order")
            .contains("it is sparse, and Wow's is not")
            .contains("Drop it and start once with ddl auto")
        commands.filter { it.containsKey("shardCollection") }.assert().isEmpty()

        assertThrownBy<IllegalStateException> { MongoShards.checkReservations(database, collection) }
            .message()
            .contains("tenant_id_1_key_digest_hashed")
            .contains("it is sparse, and Wow's is not")
    }

    @Test
    fun `an index named shard_key is the one compared, whatever other index has its keys (#11545)`() {
        createConflict = INDEX_OPTIONS_CONFLICT
        listedIndexes = listOf(
            Document("name", "partition_1__id_1").append("key", Document("partition", 1).append("_id", 1)),
            Document("name", MongoShards.SHARD_KEY).append("key", Document("partition", 1)),
        )
        listOf(
            { MongoShards.shardLog(client, database, collection, 2) },
            { MongoShards.checkLog(collection) },
            { MongoShards.checkTimers(collection) },
        ).forEach { check ->
            assertThrownBy<IllegalStateException> { check() }.message()
                .contains("The index shard_key of wow_log__shop__order is not the one this version of Wow creates")
                .contains("its key is")
        }
        commands.assert().isEmpty()
    }

    @Test
    fun `sharding a collection whose shard key's index is still missing after its creation is refused`() {
        createConflict = INDEX_OPTIONS_CONFLICT
        listedIndexes = listOf(Document("name", "_id_").append("key", Document("_id", 1)))
        assertThrownBy<IllegalStateException> { MongoShards.shardLog(client, database, collection, 2) }
            .message().contains("The index shard_key of wow_log__shop__order does not exist after its creation.")
        commands.assert().isEmpty()
    }

    private fun error(name: String) = BsonDocument("ok", BsonInt32(0))
        .append("code", BsonInt32(ALREADY_INITIALIZED))
        .append("errmsg", BsonString("$name refused"))

    private companion object {
        const val NAMESPACE = "wow.wow_log__shop__order"
        const val ALREADY_INITIALIZED = 23
        const val INDEX_OPTIONS_CONFLICT = 85
    }
}
