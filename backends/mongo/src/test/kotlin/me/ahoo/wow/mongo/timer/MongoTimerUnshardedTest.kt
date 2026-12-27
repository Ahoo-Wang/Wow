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

package me.ahoo.wow.mongo.timer

import com.mongodb.MongoNamespace
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.result.InsertOneResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoFrozenShapeSupport
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.recordedFormats
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The timers of a store that shards its collections (`sharding: auto`, `ddl: auto`) on a mongos: no timer collection is
 * sharded, split or moved, while the `shard_key` index of one its operators sharded is still checked.
 */
class MongoTimerUnshardedTest {
    /** The commands the admin database received: `shardCollection`, `split` and `moveChunk` would be among them. */
    private val commands = CopyOnWriteArrayList<Document>()

    /** The indexes of the timer collection, as `listIndexes` reports them. */
    private val indexes = CopyOnWriteArrayList<Document>()

    /** The records of the registry of timer collections. */
    private val records = CopyOnWriteArrayList<Document>()

    private val admin: MongoDatabase = mockk {
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { runCommand(any<Bson>()) } answers {
            commands += firstArg<Document>()
            Document("msg", "isdbgrid")
        }
    }
    private val timers: MongoCollection<Document> = mockk(relaxed = true) {
        every { namespace } returns MongoNamespace(DATABASE, TIMERS)
        every { withTimeout(any(), any()) } returns this
        every { createIndex(any<Bson>(), any<IndexOptions>()) } answers {
            val definition = MongoIndexDefinition(firstArg(), secondArg())
            indexes += MongoFrozenShapeSupport.indexDocumentOf(definition)
            definition.name
        }
        every { listIndexes() } answers { MongoFrozenShapeSupport.listIndexesOf(indexes.toList()) }
        every { find(any<Bson>()) } returns MongoFrozenShapeSupport.findIterableOf(emptyList())
    }
    private val registry: MongoCollection<Document> = mockk(relaxed = true) {
        every { insertOne(any<Document>()) } answers {
            records += firstArg<Document>()
            mockk<InsertOneResult>(relaxed = true)
        }
        every { find(any<Bson>()) } answers { MongoFrozenShapeSupport.findIterableOf(records.toList()) }
    }
    private val database: MongoDatabase = mockk(relaxed = true) {
        every { withCodecRegistry(any()) } returns this
        every { withWriteConcern(any()) } returns this
        every { withReadPreference(any()) } returns this
        every { withTimeout(any(), any()) } returns this
        every { getCollection(MongoFormat.COLLECTION) } returns recordedFormats(TIMERS)
        every { getCollection(MongoTimerStore.REGISTRY) } returns registry
        every { getCollection(TIMERS) } returns timers
    }
    private val client: MongoClient = mockk {
        every { getDatabase("admin") } returns admin
        every { getDatabase(DATABASE) } returns database
    }

    private fun store() =
        MongoStore(StoreConfig("main", "mongo", ddl = Ddl.AUTO), client, DATABASE, sharding = MongoSharding.AUTO)
            .timers("shop", 64)

    @Test
    fun `a timer collection gets its indexes and its record, and is not sharded`(): Unit = runBlocking {
        store().find(OWNER, "remind").assert().isNull()

        indexes.map { it.getString("name") }.assert().containsExactly(
            MongoTimerStore.TIMER_KEY,
            MongoTimerStore.DUE_INDEX,
            MongoTimerStore.PARKED_INDEX,
        )
        records.map { it.getString("_id") }.assert().containsExactly(TIMERS)
        commands.assert().isEmpty()
        verify(exactly = 0) { client.getDatabase("config") }
    }

    @Test
    fun `a timer collection its operators sharded by partition is served, its index of the shard key left as it is`(): Unit =
        runBlocking {
            indexes += shardKey(Document("partition", 1).append("_id", 1))
            store().find(OWNER, "remind").assert().isNull()
            indexes.count { it.getString("name") == MongoShards.SHARD_KEY }.assert().isOne()
            records.assert().hasSize(1)
            commands.assert().isEmpty()
        }

    @Test
    fun `a timer collection whose index of the shard key differs is refused, and not recorded`() {
        indexes += shardKey(Document("partition", 1))
        assertThrownBy<IllegalStateException> { runBlocking { store().find(OWNER, "remind") } }
            .message()
            .contains("The index shard_key of $TIMERS is not the one this version of Wow creates")
            .contains("its key is")
        records.assert().isEmpty()
        commands.assert().isEmpty()
    }

    private fun shardKey(key: Document) = Document("name", MongoShards.SHARD_KEY).append("key", key)

    private companion object {
        const val DATABASE = "wow"
        const val TIMERS = "wow_timer__shop__order"
        val OWNER = AggregateType("shop", "order").ref("t", "o-1")
    }
}
