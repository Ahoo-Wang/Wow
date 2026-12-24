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

package me.ahoo.wow.mongo.subscription

import com.mongodb.ExplainVerbosity
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.subscription.CheckpointStoreSpec
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MongoCheckpointStoreTest : CheckpointStoreSpec() {
    override fun createStore(): CheckpointStore = store

    @Test
    fun `creating the schema twice keeps the checkpoints`(): Unit = runBlocking {
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "schema-twice"))
        store.saveAll(group, listOf(Checkpoint.of("projection", 0, 7)))
        MongoCheckpointStore(MongoLogFixture.client, MongoLogFixture.DATABASE).createSchema()
        store.loadCheckpoint(group, "projection", 0)?.position.assert().isEqualTo(7L)
    }

    @Test
    fun `the checkpoint and lease collections record their format`() {
        // Finding A2-13: a layout change went unnoticed until a read failed.
        val name = MongoLogFixture.newContext("checkpoint-format")
        val database = MongoLogFixture.client.getDatabase(name)
        MongoCheckpointStore(MongoLogFixture.client, name).createSchema()
        MongoLeaseStore(MongoLogFixture.client, name).createSchema()
        val formats = database.getCollection(MongoFormat.COLLECTION)
        listOf("wow_checkpoint", "wow_lease", "wow_lease_member").forEach { structure ->
            formats.find(Filters.eq("_id", structure)).first()?.getInteger("version").assert().isEqualTo(1)
        }
        database.listCollectionNames().toList().assert().doesNotContain("wow_topic_incarnation")
        formats.find(Filters.eq("_id", "wow_topic_incarnation")).first().assert().isNull()
    }

    @Test
    fun `saving the checkpoints of a tick is one round trip`(): Unit = runBlocking {
        // B.D diagnostics: a runtime's periodic save, one update command for all its subscriptions and partitions.
        val counted = MongoCheckpointStore(CountedMongo.client, MongoLogFixture.DATABASE)
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "one-round-trip"))
        counted.saveAll(group, listOf(Checkpoint.of("saga", 0, 9)))
        val tick = (0 until 8).map { Checkpoint.of(if (it % 2 == 0) "saga" else "projection", it / 2, it + 1L) }
        val sent = CountedMongo.commandsOf { runBlocking { counted.saveAll(group, tick) } }.second
        // Saga 0 is stored at 9, ahead of the 1 saved now: its upsert is refused and written again without upsert.
        sent.assert().containsExactly(
            CountedMongo.Sent("update", "wow_checkpoint"),
            CountedMongo.Sent("update", "wow_checkpoint"),
        )
        counted.loadCheckpoint(group, "saga", 0)?.position.assert().isEqualTo(9L)
        CountedMongo.commandsOf {
            runBlocking {
                counted.saveAll(
                    group,
                    tick.map { Checkpoint.of(it.subscription, it.partition, it.position + 10) }
                )
            }
        }
            .second.assert().containsExactly(CountedMongo.Sent("update", "wow_checkpoint"))
        tick.forEach {
            counted.loadCheckpoint(group, it.subscription, it.partition)?.position.assert().isEqualTo(it.position + 10)
        }
    }

    @Test
    fun `a subscription's checkpoints are one read of the key's prefix, not of the group's other subscriptions`():
        Unit = runBlocking {
        // A count's validator on a group of 20 subscriptions and 64 partitions: one subscription's 64 keys, of 1,280.
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "prefix-${System.nanoTime()}"))
        store.saveAll(group, (0 until 20).flatMap { s -> (0 until 64).map { Checkpoint.of("s$s", it, 1) } })
        store.list(group, "s7").size.assert().isEqualTo(64)

        val ofOne = explained(store.subscriptionFilter(group, "s7"))
        ofOne.toJson().let {
            it.assert().contains("\"indexName\": \"checkpoint_key\"")
            it.assert().doesNotContain("COLLSCAN")
        }
        val stats = ofOne.get("executionStats", Document::class.java)
        stats.getInteger("totalKeysExamined").assert().isEqualTo(64)
        stats.getInteger("totalDocsExamined").assert().isEqualTo(64)
        stats.getInteger("nReturned").assert().isEqualTo(64)
        // What a count read before: the whole group's documents.
        explained(store.groupFilter(group)).get("executionStats", Document::class.java)
            .getInteger("totalDocsExamined").assert().isEqualTo(1_280)
    }

    @Test
    fun `the checkpoints of a lease group by incarnation are one read of the key's prefix, not of other groups'`():
        Unit = runBlocking {
        val base = LeaseGroup.of("svc", "incarnations-${System.nanoTime()}")
        fun some(of: LeaseGroup, incarnation: String) = CheckpointGroup.of(of, incarnation)
        listOf("", "i-1", "i-2").forEach { incarnation ->
            store.saveAll(some(base, incarnation), (0 until 8).map { Checkpoint.of("s", it, 1) })
        }
        store.saveAll(some(LeaseGroup.of("svc", base.name + "-other"), "i-1"), listOf(Checkpoint.of("s", 0, 1)))

        val (listed, sent) = CountedMongo.commandsOf {
            runBlocking {
                MongoCheckpointStore(CountedMongo.client, MongoLogFixture.DATABASE).listByIncarnation(base)
            }
        }
        listed.mapValues { (_, kept) -> kept.size }.assert().isEqualTo(mapOf("" to 8, "i-1" to 8, "i-2" to 8))
        sent.assert().containsExactly(CountedMongo.Sent("find", "wow_checkpoint"))
        val plan = explained(store.leaseFilter(base))
        plan.toJson().let {
            it.assert().contains("\"indexName\": \"checkpoint_key\"")
            it.assert().doesNotContain("COLLSCAN")
        }
        plan.get("executionStats", Document::class.java).getInteger("totalKeysExamined").assert().isEqualTo(24)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a database that still has the collection of topic incarnations and its format record starts and runs as one without`(
        ddl: Ddl
    ): Unit =
        runBlocking {
            // #10978: earlier versions created wow_topic_incarnation; it stays where it is, and nothing reads it.
            val name = MongoLogFixture.newContext("dropped-incarnations")
            val database = MongoLogFixture.client.getDatabase(name)
            MongoCheckpointStore(MongoLogFixture.client, name).createSchema()
            val left = Document("service", "svc").append("lease_group", "topic:t").append("incarnation", "i-0")
                .append("recorded_at", 1L)
            val incarnations = database.getCollection("wow_topic_incarnation")
            incarnations.createIndex(
                Indexes.ascending("service", "lease_group", "incarnation"),
                IndexOptions().unique(true).name("topic_incarnation_key"),
            )
            incarnations.insertOne(left)
            val record = Document("_id", "wow_topic_incarnation").append("version", 1)
            database.getCollection(MongoFormat.COLLECTION).insertOne(record)

            repeat(2) { start ->
                val config = StoreConfig.of("main", MongoStoreProvider.TYPE, ddl = ddl)
                val opened = MongoStore(config, MongoLogFixture.client, name)
                val checkpoints = opened.checkpoints
                opened.createSchemas()
                val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:t"), "i-1")
                checkpoints.begin(group, listOf(Checkpoint.of("saga", start, 0)))
                checkpoints.saveAll(group, listOf(Checkpoint.of("saga", start, 7)))
                checkpoints.loadCheckpoint(group, "saga", start).assert().isEqualTo(Checkpoint.of("saga", start, 7))
                // The incarnation recorded there alone is none the group has read: only checkpoints tell.
                checkpoints.listByIncarnation(group.group).keys.assert().containsExactly("i-1")
            }
            incarnations.find().toList().assert().containsExactly(left)
            database.getCollection(MongoFormat.COLLECTION).find(Filters.eq("_id", "wow_topic_incarnation")).toList()
                .assert().containsExactly(record)
        }

    /** The executed plan of a find of the checkpoints by [filter]. */
    private fun explained(filter: Bson): Document =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection("wow_checkpoint")
            .find(filter).explain(ExplainVerbosity.EXECUTION_STATS)

    private companion object {
        val store by lazy {
            MongoCheckpointStore(MongoLogFixture.client, MongoLogFixture.DATABASE).also { it.createSchema() }
        }
    }
}
