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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.atomic.AtomicInteger

/**
 * A log collection the store's account may not insert into (#7598): a grant taken away under a running node. A
 * stream's insert the server refused cannot be written late, so its sequence's placeholder goes into another listed
 * collection that takes it, and the partition's tails go on, as do a group's refused sequences and a refused closing;
 * a placeholder, a closing or a seal the server refuses warns, naming the collection and the grant, and a refused seal
 * does not end the tail.
 *
 * A standalone `mongod` with authorization on, as `MongoLogRegistryGrantTest` runs; each test has a database and an
 * account of its own, granted every write on the collections a root `ddl: auto` log made (`order` and `refund`), until
 * the test takes `insert` on one log collection away.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoLogInsertGrantTest {
    private val mongo = GenericContainer(DockerImageName.parse(WowContainers.MONGO_IMAGE))
        .withEnv("MONGO_INITDB_ROOT_USERNAME", ROOT)
        .withEnv("MONGO_INITDB_ROOT_PASSWORD", PASSWORD)
        .withExposedPorts(PORT)
        .waitingFor(Wait.forLogMessage("(?i).*waiting for connections.*", 2))
        .also { it.start() }
    private val address = "${mongo.host}:${mongo.getMappedPort(PORT)}"
    private val admin = MongoClients.create("mongodb://$ROOT:$PASSWORD@$address/?authSource=admin")
    private val databases = AtomicInteger()

    @AfterAll
    fun close() {
        admin.close()
        mongo.stop()
    }

    @Test
    fun `a refused stream's sequence is filled in another listed collection, and the tails go on`(): Unit =
        withAccount(handOff = true) { granted ->
            val log = granted.log()
            granted.revokeInsert(REFUND)
            warnings { logged ->
                // Unknown, not thrown: the refusal may hide an applied attempt (#8079).
                log.append(stream(REFUND, "r-2")).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                log.append(stream(ORDER, "o-2")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.append(stream(ORDER, "o-3")).assert().isInstanceOf(AppendOutcome.Committed::class.java)

                withTimeout(WAIT) { log.tail(0, granted.last).take(2).toList() }.map { it.stream.ref.id }
                    .assert().containsExactly("o-2", "o-3")
                logged().any { "may not write into the log collection ${collectionOf(REFUND)}" in it }
                    .assert().isTrue()
            }
        }

    @Test
    fun `appends refused while the grant is missing are each unknown, warn once, and commit once it is given`(): Unit =
        withAccount(handOff = true) { granted ->
            // #8079: main failed each at once; each costs the kernel one majority read of its version now.
            val log = granted.log()
            granted.revokeInsert(REFUND)
            warnings { logged ->
                // Three on one stream, then one on each of two others: every one unknown, none of them written.
                (List(3) { "r-2" } + listOf("r-3", "r-4")).forEach { id ->
                    log.append(stream(REFUND, id)).assert().describedAs(id)
                        .isInstanceOf(AppendOutcome.Unknown::class.java)
                }
                granted.documents(REFUND).filter { it.getString(MongoEventLog.GAP) == null }
                    .map { it.getString(MongoEventLog.AGGREGATE_ID) }.assert().doesNotContain("r-2", "r-3", "r-4")
                // Each refused sequence is moved by the tail once no attempt can apply: nothing stays to wait at.
                log.append(stream(ORDER, "o-2")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                withTimeout(WAIT) { log.tail(0, granted.last).take(1).toList() }.map { it.stream.ref.id }
                    .assert().containsExactly("o-2")
                // None is left unfilled: each of the five refused sequences has its placeholder in order's collection,
                // which settled it, so the partition's lane holds no entry for it, however many appends were refused.
                granted.documents(ORDER).count { it.getString(MongoEventLog.GAP) == MongoEventLog.GAP_UNKNOWN }
                    .assert().isEqualTo(5)
                logged().count { "(code 13)" in it && collectionOf(REFUND) in it }.assert().isEqualTo(1)
            }
            granted.grantInsert(REFUND)
            runBlocking { log.append(stream(REFUND, "r-2")) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `an account that may not update a log collection is refused before its first append, naming the grant`(): Unit =
        withAccount(handOff = false) { granted ->
            granted.revoke(REFUND, "update")
            val log = granted.log()
            log.verifyAppendGrant(listOf(ORDER))
            runCatching { log.verifyAppendGrant(listOf(ORDER, REFUND)) }.exceptionOrNull()
                .assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining(collectionOf(REFUND)).hasMessageContaining("update and insert")
            // An append is an upsert (#8171): without update, none is written.
            runBlocking { log.append(stream(REFUND, "r-2")) }.assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            granted.documents(REFUND).map { it.getString(MongoEventLog.AGGREGATE_ID) }.assert().doesNotContain("r-2")
        }

    @Test
    fun `a seal refused in one collection warns by name, and the tail goes on waiting`(): Unit =
        withAccount(handOff = false) { granted ->
            // The root log's block lists order and refund, and is left open: the account's tail seals it.
            val log = granted.log()
            granted.revokeInsert(REFUND)
            runBlocking { log.append(stream(ORDER, "o-2")) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
            warnings { logged ->
                val tailing = launch(Dispatchers.IO) { log.tail(0, granted.last).collect {} }
                try {
                    withTimeout(WAIT) {
                        while (logged().none { "may not insert into the log collection ${collectionOf(REFUND)}" in it }) {
                            check(!tailing.isCompleted) { "The tail ended: ${tailing.isCancelled}" }
                            delay(POLL)
                        }
                    }
                    tailing.isActive.assert().isTrue()
                } finally {
                    tailing.cancelAndJoin()
                }
                logged().any { "Grant the store's account insert on ${collectionOf(REFUND)}" in it }.assert().isTrue()
            }
        }

    @Test
    fun `under ddl none a refused sequence is not filled in a listed collection that does not exist`(): Unit =
        withAccount(handOff = true, unmade = ITEM) { granted ->
            // The registry lists item first, before order: a placeholder there would create it without its keys.
            val log = granted.log(Ddl.NONE)
            granted.revokeInsert(REFUND)
            runBlocking {
                log.append(stream(REFUND, "r-2")).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                log.append(stream(ORDER, "o-2")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                withTimeout(WAIT) { log.tail(0, granted.last).take(1).toList() }.map { it.stream.ref.id }
                    .assert().containsExactly("o-2")
            }
            granted.exists(ITEM).assert().isFalse()
        }

    @Test
    fun `a refused sequence no collection took is filled elsewhere by the tail once one takes it`(): Unit =
        withAccount(handOff = true) { granted ->
            val log = granted.log()
            granted.revokeInsert(REFUND)
            granted.revokeInsert(ORDER)
            // Its placeholder finds no collection: the sequence is left to the tail, until no stream can land there.
            runBlocking { log.append(stream(REFUND, "r-2")) }.assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            granted.grantInsert(ORDER)
            runBlocking {
                log.append(stream(ORDER, "o-2")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                withTimeout(WAIT) { log.tail(0, granted.last).take(1).toList() }.map { it.stream.ref.id }
                    .assert().containsExactly("o-2")
            }
        }

    @Test
    fun `a group's refused sequences are filled in another listed collection, and the tails go on`(): Unit =
        withAccount(handOff = true) { granted ->
            val log = granted.log()
            granted.revokeInsert(REFUND)
            warnings { logged ->
                // Order's members go first and commit; refund's are refused, and their two sequences lie before o-3's.
                val group = listOf("o-2", "r-2", "r-3", "o-3").map { Append(stream(aggregateOf(it), it)) }
                val outcomes = log.appendAll(group)
                outcomes.map { it::class }.assert().containsExactly(
                    AppendOutcome.Committed::class,
                    AppendOutcome.Unknown::class,
                    AppendOutcome.Unknown::class,
                    AppendOutcome.Committed::class,
                )

                withTimeout(WAIT) { log.tail(0, granted.last).take(2).toList() }.map { it.stream.ref.id }
                    .assert().containsExactly("o-2", "o-3")
                logged().any { "may not insert into the log collection ${collectionOf(REFUND)}" in it }
                    .assert().isTrue()
            }
        }

    @Test
    fun `a closing refused warns by name and is written into another listed collection`(): Unit =
        withAccount(handOff = true) { granted ->
            val log = granted.log()
            runBlocking { log.append(stream(ORDER, "o-2")) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // The closing of the account's block goes into the collection it was reserved for, order's.
            granted.revokeInsert(ORDER)
            val before = granted.closings(REFUND)
            warnings { logged ->
                log.handedOff(0)
                logged().any { "may not insert into the log collection ${collectionOf(ORDER)}" in it }.assert().isTrue()
            }
            granted.closings(REFUND).assert().isEqualTo(before + 1)
        }

    @Test
    fun `a closing whose own collection refuses it moves, though the first listed one would take it`(): Unit =
        withAccount(handOff = true) { granted ->
            // Worse than writing it into the first collection the registry lists, which takes it: one refused insert
            // more and a warning, and within an append the closing is left to the tail (#8067).
            val log = granted.log()
            runBlocking { log.append(stream(REFUND, "r-2")) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
            granted.revokeInsert(REFUND)
            val before = granted.closings(ORDER) to granted.closings(REFUND)
            warnings { logged ->
                log.handedOff(0)
                logged().any { "may not insert into the log collection ${collectionOf(REFUND)}" in it }
                    .assert().isTrue()
                logged().any { "is sent to ${collectionOf(ORDER)} instead" in it }.assert().isTrue()
            }
            (granted.closings(ORDER) to granted.closings(REFUND)).assert().isEqualTo(before.first + 1 to before.second)
        }

    /** Runs [block] with what the log's category warns of meanwhile, read through the function it is given. */
    private fun warnings(block: suspend kotlinx.coroutines.CoroutineScope.(logged: () -> List<String>) -> Unit) {
        val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            runBlocking { block { synchronized(appender.list) { appender.list.map { it.formattedMessage } } } }
        } finally {
            logger.detachAppender(appender)
        }
    }

    /**
     * An account of a database of its own, granted every write on the collections a root `ddl: auto` log made, which
     * appended `o-1` to order and `r-1` to refund and handed its partition off when [handOff], else left its block
     * open. [unmade], when given, is an aggregate whose log collection the registry lists and that does not exist,
     * which the account may create.
     */
    private fun withAccount(handOff: Boolean, unmade: String? = null, block: (Granted) -> Unit) {
        val name = "wow_log_insert_${databases.incrementAndGet()}"
        val root = log(admin, name, Ddl.AUTO)
        val last = runBlocking {
            root.append(stream(ORDER, "o-1"))
            (root.append(stream(REFUND, "r-1")) as AppendOutcome.Committed).position.sequence
                .also { if (handOff) root.handedOff(0) }
        }
        val database = admin.getDatabase(name)
        val privileges = database.listCollectionNames().toList().map { privilege(name, it, WRITES) } +
            listOfNotNull(unmade?.let { privilege(name, collectionOf(it), WRITES + "createCollection") })
        unmade?.let {
            database.getCollection("wow_log_aggregate").insertOne(
                Document("_id", collectionOf(it)).append("context", CONTEXT).append("aggregate", it),
            )
        }
        database.runCommand(
            Document("createRole", WRITER).append("privileges", privileges).append("roles", emptyList<Document>()),
        )
        database.runCommand(
            Document("createUser", ACCOUNT).append("pwd", PASSWORD).append(
                "roles",
                listOf(Document("role", "read").append("db", name), Document("role", WRITER).append("db", name)),
            ),
        )
        MongoClients.create("mongodb://$ACCOUNT:$PASSWORD@$address/?authSource=$name").use { client ->
            block(Granted(client, name, last))
        }
    }

    /** The account's client on [database], where the root log's last stream is at [last]. */
    private inner class Granted(private val client: MongoClient, private val database: String, val last: Long) {
        /** The log as a node opens it under [ddl] (`validate` by default), its collections made sure of. */
        fun log(ddl: Ddl = Ddl.VALIDATE): MongoEventLog = log(client, database, ddl).also { log ->
            log.createCollection(ORDER)
            log.createCollection(REFUND)
        }

        /** Whether [aggregate]'s log collection exists. */
        fun exists(aggregate: String): Boolean =
            collectionOf(aggregate) in admin.getDatabase(database).listCollectionNames().toList()

        /** The documents of [aggregate]'s log collection, as root reads them. */
        fun documents(aggregate: String): List<Document> =
            admin.getDatabase(database).getCollection(collectionOf(aggregate)).find().toList()

        /** How many closings [aggregate]'s log collection holds. */
        fun closings(aggregate: String): Int =
            documents(aggregate).count { it.getString(MongoEventLog.GAP) == MongoEventLog.GAP_CLOSED }

        /** Gives `insert` on [aggregate]'s log collection back to the account. */
        fun grantInsert(aggregate: String) {
            admin.getDatabase(database).runCommand(
                Document("grantPrivilegesToRole", WRITER)
                    .append("privileges", listOf(privilege(database, collectionOf(aggregate), listOf("insert")))),
            )
        }

        /** Takes `insert` on [aggregate]'s log collection away from the account. */
        fun revokeInsert(aggregate: String) = revoke(aggregate, "insert")

        /** Takes [action] on [aggregate]'s log collection away from the account. */
        fun revoke(aggregate: String, action: String) {
            admin.getDatabase(database).runCommand(
                Document("revokePrivilegesFromRole", WRITER)
                    .append("privileges", listOf(privilege(database, collectionOf(aggregate), listOf(action)))),
            )
        }
    }

    private fun privilege(database: String, collection: String, actions: List<String>) =
        Document("resource", Document("db", database).append("collection", collection)).append("actions", actions)

    private fun aggregateOf(id: String) = if (id.startsWith("o-")) ORDER else REFUND

    private fun collectionOf(aggregate: String) = MongoNames.of("wow_log", CONTEXT, aggregate)

    private fun log(client: MongoClient, database: String, ddl: Ddl) =
        MongoEventLog(client, database, CONTEXT, PARTITIONS, options = MongoEventLogOptions(ddl = ddl))
            .also { it.createSchema() }

    private fun stream(aggregate: String, id: String): EventStreamRecord {
        val ref = AggregateType(CONTEXT, aggregate).ref("t", id)
        return EventStreamRecord(
            ref,
            1,
            "c-$id",
            "r-$id",
            "${ref.type}.Act",
            1,
            listOf(EventRecord("${ref.type}.Acted", 1, "{}")),
            Scope.NONE,
        )
    }

    private companion object {
        const val PORT = 27017
        const val ROOT = "root"
        const val ACCOUNT = "logs"
        const val PASSWORD = "grant-test-only"
        const val WRITER = "log_writer"
        const val CONTEXT = "grant"
        const val ORDER = "order"
        const val REFUND = "refund"
        const val ITEM = "item"
        const val PARTITIONS = 1

        /**
         * Tail wait bound for the 5-refused-sequence test under default options (`appendTimeout = 5 s`,
         * `pollInterval = 50 ms`, `maxPollInterval = 1 s`, `STALL_GRACE = 1 s`): 1.55 s backoff
         * (50+100+200+400+800 ms) + 4 × 1 s polls to pass `appendTimeout` + 1 s post-resolve poll +
         * 4 × (1 s `STALL_GRACE` + 1 s `maxPollInterval`) = 14.55 s deterministic sleep floor before the 19th poll
         * emits `o-2`, plus headroom for MongoDB round trips and CI/JaCoCo load (#8166).
         */
        const val WAIT = 30_000L
        const val POLL = 50L
        val WRITES = listOf("find", "insert", "update", "remove")
    }
}
