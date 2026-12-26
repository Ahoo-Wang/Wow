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
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandSucceededEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
    fun `first checkpoints are one read, then one write of those that do not stand, in one transaction`(): Unit =
        runBlocking {
            val counted = MongoCheckpointStore(CountedMongo.client, database)
            suspend fun begin(first: List<Checkpoint>): Pair<List<Checkpoint>, List<String>> =
                CountedMongo.commandsOf { counted.begin(group, first) }.let { (stands, sent) ->
                    stands to sent.map { it.name }
                }
            // The first call also asks the server whether it has transactions, which is not counted (hello).
            begin(asked).let { (stands, sent) ->
                stands.assert().containsExactlyInAnyOrderElementsOf(asked)
                sent.assert().containsExactly("find", "update", "commitTransaction")
            }
            // One stands, further on and with an epoch, and one does not.
            val stands = Checkpoint.of("s", 1, 5, leaderEpoch = 2)
            store.saveAll(group, listOf(stands))
            val added = Checkpoint.of("s", 3, 7, leaderEpoch = 1)
            begin(listOf(Checkpoint.of("s", 1, 0), added)).let { (answered, sent) ->
                answered.assert().containsExactlyInAnyOrder(stands, added)
                sent.assert().containsExactly("find", "update", "commitTransaction")
            }
            // All of them stand: nothing is written.
            begin(asked).let { (answered, sent) ->
                answered.assert().containsExactlyInAnyOrder(stands, Checkpoint.of("s", 2, 0))
                sent.assert().containsExactly("find", "commitTransaction")
            }
            begin(emptyList()).let { (answered, sent) ->
                answered.assert().isEmpty()
                sent.assert().isEmpty()
            }
            store.list(group).assert().containsExactlyInAnyOrder(stands, Checkpoint.of("s", 2, 0), added)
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

    /**
     * What a [MongoCheckpointStore.begin] of [first] on the server at [url] answers when [between] runs after the server
     * answered its first [command] and before it sends its next one: the driver tells a listener of an answer on the
     * thread that made the call, which waits there.
     */
    private suspend fun beginHeldAfter(
        command: String,
        url: String,
        first: List<Checkpoint>,
        between: suspend () -> Unit,
    ): List<Checkpoint> = coroutineScope {
        val answered = CompletableDeferred<Unit>()
        val goOn = CountDownLatch(1)
        val listener = object : CommandListener {
            override fun commandSucceeded(event: CommandSucceededEvent) {
                if (event.commandName == command && answered.complete(Unit)) goOn.await()
            }
        }
        val settings = MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(url))
            .addCommandListener(listener)
            .build()
        MongoClients.create(settings).use { held ->
            val beginning = async(Dispatchers.IO) {
                MongoCheckpointStore(held, database, operationTimeout = BOUND).begin(group, first)
            }
            try {
                withTimeout(BOUND) {
                    answered.await()
                    between()
                }
            } finally {
                goOn.countDown()
            }
            beginning.await()
        }
    }

    @Test
    fun `a first checkpoint another node stores between the read and the write is answered as it stands`(): Unit =
        runBlocking {
            beginHeldAfter("find", WowContainers.mongoUrl, asked) {
                store.saveAll(group, listOf(Checkpoint.of("s", 1, 9)))
            }
                .assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 9), Checkpoint.of("s", 2, 0))
            store.list(group).assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 9), Checkpoint.of("s", 2, 0))
        }

    /**
     * Issue #11014. A save whose insert meets the transaction's uncommitted one is run again inside the server until the
     * transaction ends, and keeps its write ticket all the while (SERVER-66751). Once saves hold every ticket, a
     * transaction that has written gets none for another statement: it and they wait for each other until the operation
     * timeout, and every other write of the server with them. A commit needs no ticket.
     *
     * On a server of its own, whose tickets are few and fixed, so that a few saves hold them all.
     */
    @Test
    fun `first checkpoints are stored though saves of the same key hold every write ticket of the server`(): Unit =
        runBlocking {
            val server = WowContainers.newMongo().withCommand(
                "--replSet",
                "docker-rs",
                "--setParameter",
                "storageEngineConcurrencyAdjustmentAlgorithm=fixedConcurrentTransactions",
                "--setParameter",
                "storageEngineConcurrentWriteTransactions=$TICKETS",
            )
            server.use {
                server.start()
                MongoClients.create(server.replicaSetUrl).use { other ->
                    val saving = MongoCheckpointStore(other, database, operationTimeout = BOUND)
                    saving.createSchema()
                    val first = Checkpoint.of("s", 1, 0)
                    coroutineScope {
                        val start = CompletableDeferred<Unit>()
                        val saved = (1..SAVES).map { position ->
                            async(Dispatchers.IO) {
                                start.await()
                                saving.saveAll(group, listOf(Checkpoint.of("s", 1, position)))
                            }
                        }
                        beginHeldAfter("update", server.replicaSetUrl, listOf(first)) {
                            start.complete(Unit)
                            while (freeWriteTickets(other) > 0) delay(POLL)
                        }.assert().containsExactly(first)
                        saved.awaitAll()
                    }
                    saving.list(group).assert().containsExactly(Checkpoint.of("s", 1, SAVES))
                }
            }
        }

    /** How many more writes the server would let into its storage engine now (MongoDB 8.0 and 7.0 paths). */
    private fun freeWriteTickets(server: MongoClient): Int {
        val status = server.getDatabase("admin").runCommand(Document("serverStatus", 1))
        val available = status.getEmbedded(listOf("queues", "execution", "write", "available"), Number::class.java)
            ?: status.getEmbedded(
                listOf("wiredTiger", "concurrentTransactions", "write", "available"),
                Number::class.java,
            )
        return checkNotNull(available) { "serverStatus reported no write ticket count." }.toInt()
    }

    private companion object {
        val HELD = 300.milliseconds
        val TIMEOUT = 1_500.milliseconds

        /** The operation timeout of a held [MongoCheckpointStore.begin] and of the saves beside it. */
        val BOUND = 10.seconds
        val POLL = 10.milliseconds
        const val TICKETS = 8

        /** More than there are [TICKETS]. */
        const val SAVES = 12L
    }
}
