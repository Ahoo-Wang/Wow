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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.LEDGER
import me.ahoo.wow.mongo.MongoNoneFixtures.ORDER
import me.ahoo.wow.mongo.MongoNoneFixtures.ledger
import me.ahoo.wow.mongo.MongoNoneFixtures.log
import me.ahoo.wow.mongo.MongoNoneFixtures.logName
import me.ahoo.wow.mongo.MongoNoneFixtures.newDatabase
import me.ahoo.wow.mongo.MongoNoneFixtures.parked
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.MongoNoneFixtures.timer
import me.ahoo.wow.mongo.MongoNoneFixtures.timers
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.bson.Document
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Under `ddl: none` a schema made by `ddl: auto`, by hand or by a migration tool, holding each unique key as the store
 * creates it, is taken (#7545): each collection's indexes are listed once a process, at its first write, and no later
 * write sends that command again. A refusal is not remembered, an index of another name or definition is refused as
 * `ddl: validate` refuses it, and the store's indexes that are not unique keys are not looked for. On a sharded
 * cluster the schema `auto` made is sharded, and its indexes are listed through the mongos.
 */
class MongoNoneKeysTest {
    private val client = MongoLogFixture.client
    private val counted = CountedMongo.client

    @Test
    fun `the log lists a collection's indexes at its first append alone`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("none")
        log(database, context, Ddl.AUTO, listOf(ORDER))
        val mark = CountedMongo.begin()
        val log = log(database, context, Ddl.NONE, on = counted)
        // No key is looked for as the store starts.
        listed(mark).assert().isEmpty()
        checkedOnce(logName(context)) {
            log.append(stream(AggregateType(context, ORDER).ref("t", "a-$it")))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    @Test
    fun `the timer store lists a collection's indexes at its first put alone`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("none")
        val type = AggregateType(context, ORDER)
        timers(database, context, Ddl.AUTO).put(timer(type.ref("t", "made"))).assert().isTrue()
        val timers = timers(database, context, Ddl.NONE, on = counted)
        checkedOnce(timers.collectionName(ORDER)) { timers.put(timer(type.ref("t", "o-$it"))).assert().isTrue() }
    }

    @Test
    fun `the lease store lists each collection's indexes at its first acquire and first heartbeat alone`(): Unit =
        runBlocking {
            val database = newDatabase()
            MongoLeaseStore(client, database).createSchema()
            val leases = MongoLeaseStore(counted, database, ddl = Ddl.NONE).also { it.createSchema() }
            checkedOnce("wow_lease") { leases.acquire(LeaseGroup.of("", "g"), it, "n-1", TTL).assert().isNotNull() }
            checkedOnce("wow_lease_member") { leases.heartbeat("svc", "n-$it", "10.0.0.1:8080", TTL, setOf("g")) }
        }

    @Test
    fun `the checkpoint store lists its collection's indexes at its first save alone`(): Unit = runBlocking {
        val database = newDatabase()
        MongoCheckpointStore(client, database).createSchema()
        val checkpoints = MongoCheckpointStore(counted, database, ddl = Ddl.NONE).also { it.createSchema() }
        checkedOnce("wow_checkpoint") {
            checkpoints.saveAll(
                CheckpointGroup.of(LeaseGroup.of("svc", "g")),
                listOf(Checkpoint.of("s", it, 5)),
            )
        }
        // Listed before the transaction of a first checkpoint, which may not list them, and once too.
        val beginning = MongoCheckpointStore(counted, database, ddl = Ddl.NONE).also { it.createSchema() }
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "g"))
        checkedOnce("wow_checkpoint") {
            val first = Checkpoint.of("first", it, 0)
            beginning.begin(group, listOf(first)).assert().containsExactly(first)
        }
    }

    @Test
    fun `the failure ledger lists its collection's indexes at its first park alone`(): Unit = runBlocking {
        val database = newDatabase()
        ledger(client, database, Ddl.AUTO)
        val ledger = ledger(counted, database, Ddl.NONE)
        checkedOnce(LEDGER) { ledger.replace(null, parked("a-$it")).assert().isTrue() }
    }

    @Test
    fun `a refused first write is not remembered, so a schema made after it is taken without a restart`(): Unit =
        runBlocking {
            val database = newDatabase()
            val leases = MongoLeaseStore(client, database, ddl = Ddl.NONE).also { it.createSchema() }
            assertThrownBy<IllegalStateException> {
                runBlocking {
                    leases.acquire(
                        LeaseGroup.of("", "g"),
                        0,
                        "n-1",
                        TTL
                    )
                }
            }
            MongoLeaseStore(client, database).createSchema()
            leases.acquire(LeaseGroup.of("", "g"), 0, "n-1", TTL).assert().isNotNull()

            // The log's registry and counters made by `auto`, as a migration makes them; its collection after the
            // refusal.
            val context = MongoLogFixture.newContext("none")
            val auto = log(database, context, Ddl.AUTO)
            val log = log(database, context, Ddl.NONE)
            val ref = AggregateType(context, ORDER).ref("t", "a")
            log.append(stream(ref)).unwritten<IllegalStateException>()
            auto.createCollection(ORDER)
            log.append(stream(ref)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `an index holding a unique key under another name is refused, naming it`(): Unit = runBlocking {
        // The appender tells a duplicate request from a version conflict by the key's name in the server's refusal.
        val database = newDatabase()
        val context = MongoLogFixture.newContext("none")
        log(database, context, Ddl.AUTO, listOf(ORDER))
        client.getDatabase(database).getCollection(logName(context)).apply {
            dropIndex("version_key")
            createIndex(
                Document(LOG_VERSION_KEY),
                IndexOptions().name("by_version").unique(true)
                    .partialFilterExpression(Document("version", Document("\$exists", true))),
            )
        }
        val log = log(database, context, Ddl.NONE)
        log.append(stream(AggregateType(context, ORDER).ref("t", "a"))).unwritten<IllegalStateException>().assert()
            .hasMessageContaining(
                "The index version_key of ${logName(context)} is missing: its keys are the index by_version's"
            )
    }

    @Test
    fun `a unique key of another definition is refused, naming the difference`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("none")
        val type = AggregateType(context, ORDER)
        val auto = timers(database, context, Ddl.AUTO)
        auto.put(timer(type.ref("t", "made"))).assert().isTrue()
        val name = auto.collectionName(ORDER)
        client.getDatabase(database).getCollection(name).apply {
            dropIndex("timer_key")
            createIndex(Document(TIMER_KEY), IndexOptions().name("timer_key"))
        }
        val timers = timers(database, context, Ddl.NONE)
        assertThrownBy<IllegalStateException> { runBlocking { timers.put(timer(type.ref("t", "o-1"))) } }
            .hasMessageContaining("The index timer_key of $name is not the one this version of Wow creates")
            .hasMessageContaining("it is not unique")
    }

    @Test
    fun `the store's indexes that are not unique keys are not looked for`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("none")
        val type = AggregateType(context, ORDER)
        val auto = timers(database, context, Ddl.AUTO)
        auto.put(timer(type.ref("t", "made"))).assert().isTrue()
        client.getDatabase(database).getCollection(auto.collectionName(ORDER)).apply {
            dropIndex("timer_due")
            dropIndex("timer_parked")
        }
        timers(database, context, Ddl.NONE).put(timer(type.ref("t", "o-1"))).assert().isTrue()
    }

    /**
     * Runs [write] once, which lists [collection]'s indexes exactly once, then three times more, which list no
     * collection's indexes: the tests run one at a time, and only [CountedMongo.client]'s commands are counted.
     */
    private suspend fun checkedOnce(collection: String, write: suspend (Int) -> Unit) {
        val first = CountedMongo.begin()
        write(0)
        listed(first).assert().containsExactly(collection)
        val later = CountedMongo.begin()
        for (n in 1..3) write(n)
        listed(later).assert().isEmpty()
    }

    /** The collections whose indexes [CountedMongo.client] listed since [mark]. */
    private fun listed(mark: Int): List<String?> =
        CountedMongo.since(mark).filter { it.name == LIST_INDEXES }.map { it.collection }

    private companion object {
        const val LIST_INDEXES = "listIndexes"
        val TTL = 10.seconds

        /** The log's version key and the timers' key, as Wow creates them: their fields in order. */
        val LOG_VERSION_KEY: Map<String, Any> =
            linkedMapOf("partition" to 1, "aggregate_id" to 1, "tenant_id" to 1, "version" to 1)
        val TIMER_KEY: Map<String, Any> =
            linkedMapOf("partition" to 1, "aggregate.tenant_id" to 1, "aggregate.id" to 1, "key" to 1)
    }
}
