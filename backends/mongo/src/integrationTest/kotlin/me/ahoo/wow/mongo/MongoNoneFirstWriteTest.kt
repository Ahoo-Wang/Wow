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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.LEDGER
import me.ahoo.wow.mongo.MongoNoneFixtures.ORDER
import me.ahoo.wow.mongo.MongoNoneFixtures.collectionExists
import me.ahoo.wow.mongo.MongoNoneFixtures.createByHand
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
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Under `ddl: none` a missing structure fails at its first use (#7545): MongoDB creates a collection that does not
 * exist on its first insert with the `_id` index alone, so each store's first write to a collection whose writes stand
 * on a unique key is refused, naming the collection and the key, when the collection does not exist or lacks the key;
 * nothing is written. A void of a request (#8491) is such a first write too.
 */
class MongoNoneFirstWriteTest {
    private val client = MongoLogFixture.client

    @Test
    fun `a first append to a log collection that does not exist is refused, naming it and its keys`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val log = log(database, context, Ddl.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { log.append(stream(AggregateType(context, ORDER).ref("t", "a"))) }
            }.hasMessageContaining("The collection ${logName(context)} does not exist")
                .hasMessageContaining("version_key")
                .hasMessageContaining("request_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, logName(context)).assert().isFalse()
        }

    @Test
    fun `a first append to a log collection without its version key is refused, naming the key`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            createByHand(database, logName(context))
            val log = log(database, context, Ddl.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { log.append(stream(AggregateType(context, ORDER).ref("t", "a"))) }
            }.hasMessageContaining("The index version_key of ${logName(context)} is missing")
                .hasMessageContaining("ddl none")
            client.getDatabase(database).getCollection(logName(context)).countDocuments().assert().isZero()
        }

    @Test
    fun `a first append to a log collection without its request key is refused, naming the key`(): Unit =
        runBlocking {
            // The collection and its version key made, its request key not: a retried request would commit twice.
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            log(database, context, Ddl.AUTO, listOf(ORDER))
            client.getDatabase(database).getCollection(logName(context)).dropIndex("request_key")
            val log = log(database, context, Ddl.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { log.append(stream(AggregateType(context, ORDER).ref("t", "a"))) }
            }.hasMessageContaining("The index request_key of ${logName(context)} is missing")
                .hasMessageContaining("ddl none")
        }

    @Test
    fun `a first void into a log collection that does not exist, or without its request key, is refused`(): Unit =
        runBlocking {
            // A void stands on the request key alone: inserted with no key, it would hold nothing.
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val ref = AggregateType(context, ORDER).ref("t", "a")
            assertThrownBy<IllegalStateException> {
                runBlocking { log(database, context, Ddl.NONE).voidRequest(ref, "voided") }
            }.hasMessageContaining("The collection ${logName(context)} does not exist")
                .hasMessageContaining("request_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, logName(context)).assert().isFalse()

            val keyless = newDatabase()
            log(keyless, context, Ddl.AUTO, listOf(ORDER))
            client.getDatabase(keyless).getCollection(logName(context)).dropIndex("request_key")
            assertThrownBy<IllegalStateException> {
                runBlocking { log(keyless, context, Ddl.NONE).voidRequest(ref, "voided") }
            }.hasMessageContaining("The index request_key of ${logName(context)} is missing")
                .hasMessageContaining("ddl none")
            client.getDatabase(keyless).getCollection(logName(context)).countDocuments().assert().isZero()
        }

    @Test
    fun `a first timer put to a collection that does not exist, or without its key, is refused`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val timers = timers(database, context, Ddl.NONE)
            val name = timers.collectionName(ORDER)
            val ref = AggregateType(context, ORDER).ref("t", "o-1")
            assertThrownBy<IllegalStateException> { runBlocking { timers.put(timer(ref)) } }
                .hasMessageContaining("The collection $name does not exist")
                .hasMessageContaining("timer_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, name).assert().isFalse()

            createByHand(database, name)
            assertThrownBy<IllegalStateException> { runBlocking { timers.put(timer(ref)) } }
                .hasMessageContaining("The index timer_key of $name is missing")
                .hasMessageContaining("ddl none")
        }

    @Test
    fun `a first lease acquire on a database without the lease collection, or without its key, is refused`(): Unit =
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
                .hasMessageContaining("The collection wow_lease does not exist")
                .hasMessageContaining("lease_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, "wow_lease").assert().isFalse()

            createByHand(database, "wow_lease")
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
                .hasMessageContaining("The index lease_key of wow_lease is missing")
                .hasMessageContaining("ddl none")
        }

    @Test
    fun `a first heartbeat on a database without the member collection, or without its key, is refused`(): Unit =
        runBlocking {
            val database = newDatabase()
            val leases = MongoLeaseStore(client, database, ddl = Ddl.NONE).also { it.createSchema() }
            assertThrownBy<IllegalStateException> {
                runBlocking { leases.heartbeat("svc", "n-1", "10.0.0.1:8080", TTL, setOf("g")) }
            }.hasMessageContaining("The collection wow_lease_member does not exist")
                .hasMessageContaining("member_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, "wow_lease_member").assert().isFalse()

            createByHand(database, "wow_lease_member")
            assertThrownBy<IllegalStateException> {
                runBlocking { leases.heartbeat("svc", "n-1", "10.0.0.1:8080", TTL, setOf("g")) }
            }.hasMessageContaining("The index member_key of wow_lease_member is missing")
                .hasMessageContaining("ddl none")
        }

    @Test
    fun `a first checkpoint save on a database without the collection, or without its key, is refused`(): Unit =
        runBlocking {
            val database = newDatabase()
            val checkpoints = MongoCheckpointStore(client, database, ddl = Ddl.NONE).also { it.createSchema() }
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "g"))
            assertThrownBy<IllegalStateException> { runBlocking { checkpoints.save(group, "s", 0, 5) } }
                .hasMessageContaining("The collection wow_checkpoint does not exist")
                .hasMessageContaining("checkpoint_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, "wow_checkpoint").assert().isFalse()

            createByHand(database, "wow_checkpoint")
            assertThrownBy<IllegalStateException> {
                runBlocking { checkpoints.saveAll(group, listOf(Checkpoint.of("s", 0, 5))) }
            }.hasMessageContaining("The index checkpoint_key of wow_checkpoint is missing")
                .hasMessageContaining("ddl none")
            assertThrownBy<IllegalStateException> {
                runBlocking { checkpoints.begin(group, listOf(Checkpoint.of("s", 0, 0))) }
            }.hasMessageContaining("The index checkpoint_key of wow_checkpoint is missing")
                .hasMessageContaining("ddl none")
        }

    @Test
    fun `a first incarnation record on a database without the collection, or without its key, is refused`(): Unit =
        runBlocking {
            val database = newDatabase()
            val checkpoints = MongoCheckpointStore(client, database, ddl = Ddl.NONE).also { it.createSchema() }
            val group = LeaseGroup.of("svc", "topic:t")
            assertThrownBy<IllegalStateException> { runBlocking { checkpoints.recordIncarnation(group, "i-1", 1) } }
                .hasMessageContaining("The collection wow_topic_incarnation does not exist")
                .hasMessageContaining("topic_incarnation_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, "wow_topic_incarnation").assert().isFalse()

            createByHand(database, "wow_topic_incarnation")
            assertThrownBy<IllegalStateException> {
                runBlocking { checkpoints.recordIncarnation(group, "i-1", 1) }
            }.hasMessageContaining("The index topic_incarnation_key of wow_topic_incarnation is missing")
                .hasMessageContaining("ddl none")
        }

    @Test
    fun `a first park on a database without the ledger collection, or without its key, is refused`(): Unit =
        runBlocking {
            val database = newDatabase()
            val ledger = ledger(client, database, Ddl.NONE)
            assertThrownBy<IllegalStateException> { runBlocking { ledger.park(parked()) } }
                .hasMessageContaining("The collection $LEDGER does not exist")
                .hasMessageContaining("ledger_key")
                .hasMessageContaining("ddl none")
            collectionExists(database, LEDGER).assert().isFalse()

            createByHand(database, LEDGER)
            assertThrownBy<IllegalStateException> { runBlocking { ledger.park(parked()) } }
                .hasMessageContaining("The index ledger_key of $LEDGER is missing")
                .hasMessageContaining("ddl none")
        }

    private companion object {
        val TTL = 10.seconds
    }
}
