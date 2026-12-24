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

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoNoneFixtures
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * First checkpoints on MongoDB ([MongoCheckpointStore.begin], #10764): one transaction, all or none of it, on a replica
 * set and behind a mongos alike.
 */
class MongoFirstCheckpointsTest {
    private val client = MongoLogFixture.client
    private val database = MongoNoneFixtures.newDatabase()
    private val store = MongoCheckpointStore(client, database).also { it.createSchema() }
    private val group = CheckpointGroup.of(LeaseGroup.of("svc", "first"))
    private val collection = client.getDatabase(database).getCollection("wow_checkpoint")
    private val asked = listOf(Checkpoint.of("s", 1, 0), Checkpoint.of("s", 2, 0))

    @Test
    fun `first checkpoints are one write and one read in one transaction`(): Unit = runBlocking {
        val counted = MongoCheckpointStore(CountedMongo.client, database)
        val sent = CountedMongo.commandsOf { counted.begin(group, asked) }.second
        sent.map { it.name }.assert().containsExactly("update", "find", "commitTransaction")
        // All of them stand: nothing is written, and the same is sent.
        CountedMongo.commandsOf { counted.begin(group, asked) }.let { (standing, again) ->
            standing.assert().containsExactlyInAnyOrderElementsOf(asked)
            again.map { it.name }.assert().containsExactly("update", "find", "commitTransaction")
        }
        CountedMongo.commandsOf { counted.begin(group, emptyList()) }.second.assert().isEmpty()
    }

    @Test
    fun `first checkpoints of which the server refuses one are none of them stored, where a save stores the others`():
        Unit = runBlocking {
        client.getDatabase(database).runCommand(
            Document("collMod", "wow_checkpoint").append("validator", Document("partition", Document("\$ne", 2))),
        )
        assertThrownBy<MongoException> { runBlocking { store.begin(group, asked) } }
        store.list(group).assert().isEmpty()

        // The control: a save stores the one the server takes.
        assertThrownBy<MongoException> { runBlocking { store.saveAll(group, asked) } }
        store.list(group).assert().containsExactly(Checkpoint.of("s", 1, 0))
    }

    @Test
    fun `a first checkpoint is the document a save writes, one with an epoch and one without`(): Unit = runBlocking {
        store.begin(group, listOf(Checkpoint.of("first", 0, 3), Checkpoint.of("first", 1, 4, leaderEpoch = 2)))
        store.saveAll(group, listOf(Checkpoint.of("saved", 0, 3), Checkpoint.of("saved", 1, 4, leaderEpoch = 2)))
        fun documents(subscription: String) = collection.find(Filters.eq("subscription", subscription)).toList()
            .map { stored -> (stored.toMap() - "_id" - "subscription").toSortedMap() }
            .sortedBy { it["partition"] as Int }
        documents("first").assert().isEqualTo(documents("saved")).hasSize(2)
    }

    @Test
    fun `first checkpoints are a majority's and read from the primary, whatever the client's defaults`(): Unit =
        runBlocking {
            // A transaction may not read from a secondary, and takes its concerns from the client unless told others.
            val settings = MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .readPreference(ReadPreference.secondaryPreferred())
                .readConcern(ReadConcern.LOCAL)
                .writeConcern(WriteConcern.W1)
                .build()
            MongoClients.create(settings).use { other ->
                MongoCheckpointStore(other, database).begin(group, asked)
                    .assert().containsExactlyInAnyOrderElementsOf(asked)
            }
            store.list(group).assert().containsExactlyInAnyOrderElementsOf(asked)
        }

    /** Runs [block] while a transaction holds the first checkpoint of `s` in partition 1 at 9, uncommitted. */
    private suspend fun <T> whileHeld(commit: Boolean, block: suspend (release: () -> Unit) -> T): T =
        client.startSession().use { session ->
            session.startTransaction()
            collection.insertOne(
                session,
                Document("service", "svc").append("lease_group", "first").append("incarnation", "")
                    .append("subscription", "s").append("partition", 1).append("position", 9L),
            )
            block { if (commit) session.commitTransaction() else session.abortTransaction() }
        }

    @Test
    fun `first checkpoints wait for a transaction that stores one of them, and are answered the one it stored`(): Unit =
        runBlocking {
            whileHeld(commit = true) { release ->
                val beginning = async(Dispatchers.IO) { store.begin(group, asked) }
                // Whichever comes first, the commit or the first attempt: the answer is the one committed.
                delay(HELD)
                release()
                beginning.await()
            }.assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 9), Checkpoint.of("s", 2, 0))
        }

    @Test
    fun `first checkpoints that cannot be stored within the operation timeout fail as unavailable, none stored`(): Unit =
        runBlocking {
            val bounded = MongoCheckpointStore(client, database, operationTimeout = TIMEOUT)
            // Asked once, so what follows is the transaction's timeout alone.
            bounded.begin(group, listOf(Checkpoint.of("other", 0, 0)))
            whileHeld(commit = false) { release ->
                assertThrownBy<StorageUnavailableException> { runBlocking { bounded.begin(group, asked) } }
                release()
            }
            store.list(group, "s").assert().isEmpty()
            bounded.begin(group, asked).assert().containsExactlyInAnyOrderElementsOf(asked)
        }

    private companion object {
        val HELD = 300.milliseconds
        val TIMEOUT = 1_500.milliseconds
    }
}
