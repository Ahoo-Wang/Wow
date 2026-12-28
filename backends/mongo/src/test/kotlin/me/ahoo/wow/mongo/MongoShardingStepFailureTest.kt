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
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/** Verifies [MongoShards.shardLog] emits [NodeStepFailed.Step.SHARD_SPREAD] once per spread, not per chunk. */
class MongoShardingStepFailureTest {
    private val seen = mutableListOf<NodeStepFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) seen += event
        }
    }

    /** The names of the commands the admin database of the mongos received, which refuses every split and move. */
    private val commands = mutableListOf<String>()
    private val admin: MongoDatabase = mockk {
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { runCommand(any<Bson>()) } answers {
            val name = firstArg<Document>().keys.first()
            commands += name
            when (name) {
                "hello" -> Document("msg", "isdbgrid")
                "listShards" -> Document("shards", listOf(Document("_id", "sh1"), Document("_id", "sh2")))
                "split", "moveChunk" -> throw MongoCommandException(
                    BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(23))
                        .append("errmsg", BsonString("secret-shard-error-$name")),
                    ServerAddress("secret-mongos", 27017),
                )
                else -> Document("ok", 1)
            }
        }
    }

    /** The config database, which holds one chunk of the log collection: it is new. */
    private val config: MongoDatabase = mockk {
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { getCollection("collections") } returns mockk {
            every { find(any<Bson>()) } returns mockk<FindIterable<Document>> {
                every { first() } returns Document("_id", NAMESPACE).append("uuid", "uuid-1")
            }
        }
        every { getCollection("chunks") } returns mockk { every { countDocuments(any<Bson>()) } returns 1L }
    }

    @Test
    fun `multiple split and moveChunk refusals during one spread emit SHARD_SPREAD exactly once`() {
        val client = mockk<MongoClient> {
            every { getDatabase("admin") } returns admin
            every { getDatabase("config") } returns config
        }
        val database = mockk<MongoDatabase> { every { name } returns "wow" }

        MongoShards.shardLog(client, database, newLogCollection(), partitions = 4, observer = observer)

        assertSpreadRefusedOnce()
    }

    @Test
    fun `a MongoStore tells its StoreConfig observer once of the refused spread of a new log collection`() {
        val store = MongoStore(
            StoreConfig.of("main", "mongo", ddl = Ddl.AUTO, development = true, observer = observer),
            clientOfNewDatabase(),
            "wow",
            sharding = MongoSharding.AUTO,
        )

        (store.log("shop", 4) as MongoEventLog).createCollection("order")

        assertSpreadRefusedOnce()
    }

    /** All 3 splits and 4 moveChunks were attempted and refused, yet SHARD_SPREAD is emitted once. */
    private fun assertSpreadRefusedOnce() {
        commands.count { it == "split" }.assert().isEqualTo(3)
        commands.count { it == "moveChunk" }.assert().isEqualTo(4)
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.SHARD_SPREAD, NAMESPACE, MongoCommandException::class.java.name),
        )
    }

    private fun newLogCollection(): MongoCollection<Document> {
        val listedIndexes = listOf(
            Document("name", "_id_").append("key", Document("_id", 1)),
            Document("name", MongoShards.SHARD_KEY).append("key", Document("partition", 1).append("_id", 1)),
        )
        return mockk {
            every { withTimeout(any(), any()) } answers { self as MongoCollection<Document> }
            every { namespace } returns MongoNamespace(NAMESPACE)
            every { createIndex(any<Bson>(), any<IndexOptions>()) } returns MongoShards.SHARD_KEY
            every { listIndexes() } returns mockk<ListIndexesIterable<Document>> {
                every { into(any<ArrayList<Document>>()) } answers {
                    firstArg<ArrayList<Document>>().apply { addAll(listedIndexes) }
                }
            }
            every { estimatedDocumentCount() } returns 0L
        }
    }

    /** The mongos' client over a database that keeps the format records and indexes a store creates in it. */
    private fun clientOfNewDatabase(): MongoClient {
        val (client, database) = MongoFrozenShapeSupport.recordingMongo(mutableMapOf())
        every { client.getDatabase("admin") } returns admin
        every { client.getDatabase("config") } returns config
        every { client.getDatabase("wow") } returns database
        val log = database.getCollection(COLLECTION)
        every { log.namespace } returns MongoNamespace(NAMESPACE)
        val registry = database.getCollection(MongoEventLog.REGISTRY)
        every { registry.find(any<Bson>()) } returns MongoFrozenShapeSupport.findIterableOf(
            listOf(Document("_id", COLLECTION).append("context", "shop").append("aggregate", "order")),
        )
        return client
    }

    private companion object {
        const val COLLECTION = "wow_log__shop__order"
        const val NAMESPACE = "wow.$COLLECTION"
    }
}
