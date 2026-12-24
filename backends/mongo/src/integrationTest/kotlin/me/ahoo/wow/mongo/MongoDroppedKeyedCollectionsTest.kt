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

import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The conditional-upsert stores' share of #8171: each store's collection that a unique key keeps one document per key,
 * dropped under a running store, which MongoDB would otherwise recreate at the next upsert with `_id` alone. Each case
 * writes once, drops the collection, then writes as a hand-over or retry does; the first write after the drop is
 * refused naming the key, and under `ddl: auto` the next write recreates the key so only one document is kept.
 */
class MongoDroppedKeyedCollectionsTest {
    private val database = MongoNoneFixtures.newDatabase()
    private val client = MongoLogFixture.client
    private val group = LeaseGroup.of("svc", "group")

    @Test
    fun `a checkpoint save after a drop keeps one checkpoint a key`(): Unit = runBlocking {
        val store = MongoCheckpointStore(client, database).also { it.createSchema() }
        val checkpoints = CheckpointGroup.of(group)
        holds("wow_checkpoint", "checkpoint_key", { store.save(checkpoints, "s", 0, 7) }) {
            store.save(checkpoints, "s", 0, 7)
            store.save(checkpoints, "s", 0, 3)
        }
    }

    @Test
    fun `a checkpoint save of several after a drop keeps one checkpoint a key`(): Unit = runBlocking {
        val store = MongoCheckpointStore(client, database).also { it.createSchema() }
        val checkpoints = CheckpointGroup.of(group)
        holds("wow_checkpoint", "checkpoint_key", { store.saveAll(checkpoints, listOf(Checkpoint.of("s", 0, 7))) }) {
            store.saveAll(checkpoints, listOf(Checkpoint.of("s", 0, 7)))
            store.saveAll(checkpoints, listOf(Checkpoint.of("s", 0, 3)))
        }
    }

    @Test
    fun `first checkpoints stored after a drop keep one checkpoint a key`(): Unit = runBlocking {
        val store = MongoCheckpointStore(client, database).also { it.createSchema() }
        val checkpoints = CheckpointGroup.of(group)
        holds("wow_checkpoint", "checkpoint_key", { store.begin(checkpoints, listOf(Checkpoint.of("s", 0, 7))) }) {
            store.begin(checkpoints, listOf(Checkpoint.of("s", 0, 7)))
            store.begin(checkpoints, listOf(Checkpoint.of("s", 0, 3)))
        }
    }

    @Test
    fun `a topic incarnation recorded after a drop stands on its key again`(): Unit = runBlocking {
        val store = MongoCheckpointStore(client, database).also { it.createSchema() }
        holds("wow_topic_incarnation", "topic_incarnation_key", { store.recordIncarnation(group, "i", 1) }) {
            store.recordIncarnation(group, "i", 2)
        }
    }

    @Test
    fun `a lease acquired after a drop is held by one owner`(): Unit = runBlocking {
        val store = MongoLeaseStore(client, database).also { it.createSchema() }
        holds("wow_lease", "lease_key", { store.acquire(group, 0, "a", TTL) }) {
            store.acquire(group, 0, "b", TTL)
            store.acquire(group, 0, "a", TTL)
        }
    }

    @Test
    fun `a member's heartbeat after a drop stands on its key again`(): Unit = runBlocking {
        val store = MongoLeaseStore(client, database).also { it.createSchema() }
        holds("wow_lease_member", "member_key", { store.heartbeat("svc", "n", "addr", TTL, setOf("group"), "m") }) {
            store.heartbeat("svc", "n", "addr", TTL, setOf("group"), "m")
        }
    }

    @Test
    fun `a park after a drop keeps one parked entry an aggregate`(): Unit = runBlocking {
        val ledger = MongoFailureLedger(client, database).also { it.createSchema() }
        holds(MongoNoneFixtures.LEDGER, "ledger_key", { ledger.park(parked(fromVersion = 3)) }) {
            ledger.park(parked(fromVersion = 3))
            ledger.park(parked(fromVersion = 9))
        }
    }

    @Test
    fun `a timer put after a drop keeps one timer a key`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("dropped")
        val store = MongoNoneFixtures.timers(database, context, Ddl.AUTO)
        val timer = MongoNoneFixtures.timer(AggregateType(context, MongoNoneFixtures.ORDER).ref("t", "a"))
        holds(store.collectionName(MongoNoneFixtures.ORDER), "timer_key", { store.put(timer) }) {
            store.put(timer)
        }
    }

    @Test
    fun `under ddl none and validate a write after a drop is refused, naming the key, until the key is made`(): Unit =
        runBlocking {
            for (ddl in listOf(Ddl.NONE, Ddl.VALIDATE)) {
                val database = MongoNoneFixtures.newDatabase()
                MongoCheckpointStore(client, database).createSchema()
                val store = MongoCheckpointStore(client, database, ddl = ddl)
                val checkpoints = CheckpointGroup.of(group)
                store.save(checkpoints, "s", 0, 7)
                val saved = client.getDatabase(database).getCollection("wow_checkpoint")
                saved.drop()
                repeat(2) {
                    runCatching { store.save(checkpoints, "s", 0, 8) }.exceptionOrNull()
                        .assert().describedAs("$ddl").isInstanceOf(IllegalStateException::class.java)
                        .hasMessageContaining("checkpoint_key")
                }
                saved.countDocuments().assert().isEqualTo(0L)
                // An operator makes the key as the refusal writes it: the next save goes on, without a restart.
                saved.createIndex(
                    Indexes.ascending("service", "lease_group", "incarnation", "subscription", "partition"),
                    IndexOptions().unique(true).name("checkpoint_key"),
                )
                store.save(checkpoints, "s", 0, 8)
                store.save(checkpoints, "s", 0, 3)
                saved.countDocuments().assert().describedAs("$ddl").isEqualTo(1L)
            }
        }

    /**
     * [first] writes, [name] is dropped, and [after] writes three times over, as many times as the rows need, each
     * write allowed to be refused: then [name] holds one document and its [key].
     */
    private suspend fun holds(name: String, key: String, first: suspend () -> Unit, after: suspend () -> Unit) {
        first()
        collection(name).drop()
        // The first write after the drop is refused, naming the key; the next ones make sure of the collection again.
        runCatching { after() }.exceptionOrNull().assert().describedAs("the first write after the drop")
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining(key)
        repeat(AFTER) { runCatching { after() } }
        collection(name).countDocuments().assert().describedAs("documents of $name").isEqualTo(1L)
        collection(name).listIndexes().map { it.getString("name") }.toList()
            .assert().describedAs("indexes of $name").contains(key)
    }

    private fun parked(fromVersion: Int) = ParkedAggregate(
        SubscriptionId("none", "projection"),
        AggregateType("none", MongoNoneFixtures.ORDER).ref("t", "a"),
        0,
        fromVersion,
        "boom",
        7,
    )

    private fun collection(name: String) = client.getDatabase(database).getCollection(name, Document::class.java)

    private companion object {
        val TTL = 30.seconds
        const val AFTER = 3
    }
}
