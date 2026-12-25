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
import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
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
 * A MongoDB log store needs on its registry `wow_log_aggregate` only what Operate › MongoDB says (#7230): `find`,
 * and `insert` to write a record that is missing. The partition count `createSchema` records under every `ddl` and
 * the record of each collection are read first and written only when missing, as the timer store's records are
 * (#7127): MongoDB checks an account's privilege before the key, so an insert or an upsert of a document already there
 * by an account that may only read the registry is refused as `Unauthorized` (13), not answered as a duplicate. A
 * record the store must write and may not is refused, naming the grant, with which the store writes it (#10350).
 *
 * A standalone `mongod` with authorization on, as `MongoTimerRegistryGrantTest` runs; each test has a database and an
 * account of its own. A root `ddl: auto` log makes the context's `order` collection, records it and appends to it; the
 * account may read the database, write every collection that log made but the registry and the log collections, and
 * take its test's actions on the registry and on the log collections (#7474: every stamp updates a log collection).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoLogRegistryGrantTest {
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
    fun `an account granted insert, update and find on the registry runs the log under validate`(): Unit =
        withAccount(listOf("insert", "update", "find")) { _, account ->
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `an account granted insert and find on the registry runs the log, and writes a record that is missing, under validate`(): Unit =
        withAccount(listOf("insert", "find")) { database, account ->
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // A restore that lost the record of order's collection: the next use records it again.
            registry(database).deleteOne(Filters.eq("_id", collectionOf(ORDER)))
            account.append(ORDER, "o-3").assert().isInstanceOf(AppendOutcome.Committed::class.java)
            registry(database).find(Filters.eq("_id", collectionOf(ORDER))).first()!!.getString("aggregate")
                .assert().isEqualTo(ORDER)
        }

    @Test
    fun `an account that may only read the registry runs a log whose count and collections are all recorded`(): Unit =
        withAccount(listOf("find")) { _, account ->
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `an account that may update but not insert into the registry runs a log whose collections are all recorded`(): Unit =
        withAccount(listOf("find", "update")) { _, account ->
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `a missing record the account may not insert is refused by name, and the grant it names lets the store write it`(): Unit =
        withAccount(listOf("find")) { database, account ->
            // A restore that lost the record of order's collection.
            registry(database).deleteOne(Filters.eq("_id", collectionOf(ORDER)))
            account.append(ORDER, "o-2").unwritten<IllegalStateException>().assert()
                .hasMessageContaining("The registry wow_log_aggregate has no record of the log collection")
                .message().contains(collectionOf(ORDER)).endsWith(
                    "Grant the store's account insert on wow_log_aggregate: the store then writes the record itself.",
                )

            grantInsertOnRegistry(database)
            account.append(ORDER, "o-3").assert().isInstanceOf(AppendOutcome.Committed::class.java)
            registry(database).find(Filters.eq("_id", collectionOf(ORDER))).first()!!.getString("aggregate")
                .assert().isEqualTo(ORDER)
        }

    @Test
    fun `a missing partition count the account may not insert is refused by name, and the grant it names starts the log`(): Unit =
        withAccount(listOf("find")) { database, account ->
            val marker = "${MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT)}#partitions"
            registry(database).deleteOne(Filters.eq("_id", marker))
            assertThrownBy<IllegalStateException> { account.append(ORDER, "o-2") }
                .hasMessageContaining("The registry wow_log_aggregate has no record of the partition count")
                .message().endsWith(
                    "Grant the store's account insert on wow_log_aggregate: the store then writes the record itself.",
                )

            grantInsertOnRegistry(database)
            account.append(ORDER, "o-3").assert().isInstanceOf(AppendOutcome.Committed::class.java)
            registry(database).find(Filters.eq("_id", marker)).first()!!.getInteger("partitions")
                .assert().isEqualTo(PARTITIONS)
        }

    @Test
    fun `an account without update on the registry is refused at the start of a log whose node walks types`(): Unit =
        withAccount(listOf("insert", "find")) { database, account ->
            val before = registry(database).countDocuments()
            assertThrownBy<IllegalStateException> { account.open(walking = true) }
                .hasMessageContaining("This store's account may not update the registry wow_log_aggregate")
                .hasMessageContaining("where the access walks of [$CONTEXT.$ORDER, $CONTEXT.$CART] record their claim")
                .hasMessageContaining("Grant the store's account update on wow_log_aggregate.")
            registry(database).countDocuments().assert().isEqualTo(before)
            // A log no node told what it walks, an importer's or a tool's, verifies nothing, and writes as before.
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `an account granted update starts a log whose node walks types, and the check writes nothing`(): Unit =
        withAccount(listOf("insert", "update", "find")) { database, account ->
            val before = registry(database).find().toList()
            account.open(walking = true)
            registry(database).find().toList().assert().isEqualTo(before)
            // The check of the log collections creates none: cart has had no append.
            admin.getDatabase(database).listCollectionNames().toList().assert().doesNotContain(collectionOf(CART))
        }

    @Test
    fun `an account that may only append to the log collections is refused at the start of a log whose node walks types`(): Unit =
        withAccount(listOf("insert", "update", "find"), logActions = listOf("insert", "find")) { database, account ->
            val before = registry(database).find().toList()
            // #7474: every stamp updates the log collection of its type, which the check now covers.
            assertThrownBy<IllegalStateException> { account.open(walking = true) }
                .hasMessageContaining("This store's account may not update the log collection ${collectionOf(ORDER)}")
                .hasMessageContaining("where the access walk of $CONTEXT.$ORDER and the subscription wow.access stamp")
                .hasMessageContaining("Grant the store's account update on ${collectionOf(ORDER)}")
            // It wrote nothing, and created no collection of the type its node has not appended to.
            registry(database).find().toList().assert().isEqualTo(before)
            admin.getDatabase(database).listCollectionNames().toList().assert().doesNotContain(collectionOf(CART))
            // A log no node told what it walks appends as before.
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `replacing a walk the account may not update is refused by name`(): Unit =
        withAccount(listOf("insert", "find")) { _, account ->
            val log = account.open(walking = false)
            val type = AggregateType(CONTEXT, ORDER)
            val refused = "This store's account may not update the registry wow_log_aggregate"
            val first = AccessWalk.first("s", emptyMap())
            assertThrownBy<IllegalStateException> {
                runBlocking {
                    log.accessWalks.replace(
                        type,
                        before = null,
                        after = first
                    )
                }
            }
                .hasMessageContaining(refused).hasMessageContaining("[$CONTEXT.$ORDER]")
            assertThrownBy<IllegalStateException> {
                runBlocking { log.accessWalks.replace(type, before = first, after = first.copy(walked = 1)) }
            }.hasMessageContaining(refused).hasMessageContaining("[$CONTEXT.$ORDER]")
        }

    /**
     * An account of a database of its own, taking [actions] on the registry and [logActions] on the context's log
     * collections, the `cart` one its node walks before its first append included: [block] gets the database's name.
     */
    private fun withAccount(
        actions: List<String>,
        logActions: List<String> = WRITES,
        block: (database: String, account: Account) -> Unit,
    ) {
        val name = "wow_log_grant_${databases.incrementAndGet()}"
        runBlocking { log(admin, name, Ddl.AUTO).append(stream(ORDER, "o-1")) }
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val database = admin.getDatabase(name)
        val written = database.listCollectionNames().toList().filter { it != MongoEventLog.REGISTRY }
        val logs = listOf(collectionOf(ORDER), collectionOf(CART))
        val privileges = (written - logs.toSet()).map { collection -> privilege(name, collection, WRITES) } +
            logs.map { collection -> privilege(name, collection, logActions) } +
            privilege(name, MongoEventLog.REGISTRY, actions)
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
            if ("insert" !in actions) {
                // The control: the account may not insert into the registry.
                assertThrows<MongoException> {
                    client.getDatabase(name).getCollection(MongoEventLog.REGISTRY).insertOne(Document("_id", "probe"))
                }.code.assert().isEqualTo(UNAUTHORIZED)
            }
            block(name, Account(client, name))
        }
    }

    /** Gives the account of [database] what the refusal of a missing record asks for. */
    private fun grantInsertOnRegistry(database: String) {
        admin.getDatabase(database).runCommand(
            Document("grantPrivilegesToRole", WRITER)
                .append("privileges", listOf(privilege(database, MongoEventLog.REGISTRY, listOf("insert")))),
        )
    }

    /** The service's account: each append opens the log again under `ddl: validate`, as a node starting does. */
    private inner class Account(private val client: MongoClient, private val database: String) {
        fun append(aggregate: String, id: String): AppendOutcome =
            runBlocking { log(client, database, Ddl.VALIDATE).append(stream(aggregate, id)) }

        /**
         * Opens the log under `ddl: validate` as a node starts it: its schema created, after the node told it the types
         * it walks when [walking] ([MongoEventLog.serve]).
         */
        fun open(walking: Boolean): MongoEventLog =
            MongoEventLog(client, database, CONTEXT, PARTITIONS, options = MongoEventLogOptions(ddl = Ddl.VALIDATE))
                .also { log ->
                    if (walking) {
                        log.accessWalks.serve(
                            listOf(ORDER, CART).associate { AggregateType(CONTEXT, it) to "" }
                        )
                    }
                    log.createSchema()
                }
    }

    private fun privilege(database: String, collection: String, actions: List<String>) =
        Document("resource", Document("db", database).append("collection", collection)).append("actions", actions)

    private fun registry(database: String) = admin.getDatabase(database).getCollection(MongoEventLog.REGISTRY)

    private fun collectionOf(aggregate: String) = MongoNames.of("wow_log", CONTEXT, aggregate)

    private fun log(client: MongoClient, database: String, ddl: Ddl) =
        MongoEventLog(client, database, CONTEXT, PARTITIONS, options = MongoEventLogOptions(ddl = ddl))
            .also { it.createSchema() }

    private fun stream(aggregate: String, id: String): EventStreamRecord {
        val ref: AggregateRef = AggregateType(CONTEXT, aggregate).ref("t", id)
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
        const val CART = "cart"
        const val PARTITIONS = 1
        const val UNAUTHORIZED = 13
        val WRITES = listOf("find", "insert", "update", "remove")
    }
}
