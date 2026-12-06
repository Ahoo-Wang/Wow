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

import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.atomic.AtomicInteger

/**
 * #8088 on MongoDB, for a store's account that lacks an action while the store makes sure of a type's collection
 * (`13`, `Unauthorized`): that type alone is refused, thrown by an append of it and answered
 * [AppendOutcome.Unwritable] for its streams in a group, whose other types commit.
 *
 * A standalone `mongod` with authorization on, as `MongoLogInsertGrantTest` runs; each test has a database and an
 * account of its own, whose role a root `ddl: auto` log's collections decide.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoTypeGrantRefusalTest {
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
    fun `a new type whose indexes the account may not create under ddl auto is refused alone`(): Unit =
        withAccount(made = listOf(ORDER), read = true, actions = { WRITES + "createIndex" }) { client, database ->
            runBlocking {
                val log = log(client, database, Ddl.AUTO)
                val group = listOf(stream(ORDER, "a"), stream(REFUND, "x"))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> { runBlocking { log.append(stream(REFUND, "z")) } }
                alone.assertUnauthorizedFor(REFUND)
                outcomes[1].assertRefusedAs(alone)
                (outcomes[1] as AppendOutcome.Unwritable).cause.unauthorized().assert().isTrue()
                admin.getDatabase(database).getCollection(collectionOf(REFUND)).countDocuments().assert().isEqualTo(0)
            }
        }

    @Test
    fun `a type whose indexes the account may not list under ddl validate is refused alone`(): Unit =
        withAccount(
            made = listOf(ORDER, REFUND),
            read = false,
            actions = { collection -> if (collection == collectionOf(REFUND)) WRITES else WRITES + "listIndexes" },
        ) { client, database ->
            runBlocking {
                val log = log(client, database, Ddl.VALIDATE)
                val group = listOf(stream(ORDER, "a"), stream(REFUND, "x"), stream(ORDER, "b"))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                listOf(0, 2).forEach { at ->
                    outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                val alone = assertThrows<IllegalStateException> { runBlocking { log.append(stream(REFUND, "z")) } }
                alone.assertUnauthorizedFor(REFUND)
                alone.message.assert().contains("(MongoDB answered listIndexes with 13, Unauthorized)")
                outcomes[1].assertRefusedAs(alone)
                (outcomes[1] as AppendOutcome.Unwritable).cause.unauthorized().assert().isTrue()
                // Only the root log's first stream: nothing of the refused type written.
                admin.getDatabase(database).getCollection(collectionOf(REFUND))
                    .countDocuments(Document(MongoEventLog.AGGREGATE_ID, Document("\$in", listOf("x", "z"))))
                    .assert().isEqualTo(0)
            }
        }

    /**
     * Runs [block] with the client of an account of a database of its own, where a root `ddl: auto` log appended a
     * stream to each of [made] and handed its partition off. The account's role has, on each collection there, the
     * [actions] it is given, and the `read` role of the database when [read], else `listCollections` on it.
     */
    private fun withAccount(
        made: List<String>,
        read: Boolean,
        actions: (collection: String) -> List<String>,
        block: (client: MongoClient, database: String) -> Unit,
    ) {
        val name = "wow_type_grant_${databases.incrementAndGet()}"
        val root = log(admin, name, Ddl.AUTO)
        runBlocking {
            made.forEach { aggregate ->
                root.append(stream(aggregate, "w")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            root.handedOff(0)
        }
        val database = admin.getDatabase(name)
        val privileges = database.listCollectionNames().toList().map { privilege(name, it, actions(it)) } +
            listOfNotNull(
                Document("resource", Document("db", name).append("collection", ""))
                    .append("actions", listOf("listCollections"))
                    .takeUnless { read },
            )
        database.runCommand(
            Document("createRole", WRITER).append("privileges", privileges).append("roles", emptyList<Document>()),
        )
        val roles = listOfNotNull(
            Document("role", WRITER).append("db", name),
            Document("role", "read").append("db", name).takeIf { read },
        )
        database.runCommand(Document("createUser", ACCOUNT).append("pwd", PASSWORD).append("roles", roles))
        MongoClients.create("mongodb://$ACCOUNT:$PASSWORD@$address/?authSource=$name").use { client ->
            block(client, name)
        }
    }

    private fun IllegalStateException.assertUnauthorizedFor(aggregate: String) {
        message.assert().startsWith(
            "The store's account may not make sure of the log collection ${collectionOf(aggregate)} of the " +
                "aggregate $aggregate in $CONTEXT ("
        )
        unauthorized().assert().isTrue()
        // Neither the session nor the time left, which differ from call to call: the group's answer is the alone's.
        message.assert().contains("with 13, Unauthorized)").doesNotContain("lsid", "maxTimeMS")
        message.assert().doesNotContain("r-$aggregate-x", "r-$aggregate-z")
    }

    /** Whether a [MongoException] of code 13 (`Unauthorized`) caused this failure. */
    private fun Throwable.unauthorized(): Boolean =
        causesOf(this).filterIsInstance<MongoException>().any { it.code == UNAUTHORIZED }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private fun privilege(database: String, collection: String, actions: List<String>) =
        Document("resource", Document("db", database).append("collection", collection)).append("actions", actions)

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
            "r-$aggregate-$id",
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
        const val PARTITIONS = 1
        const val UNAUTHORIZED = 13
        val WRITES = listOf("find", "insert", "update", "remove")
    }
}
