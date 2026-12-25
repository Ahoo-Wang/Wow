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

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName

/**
 * Under `ddl: none` a store lists a collection's indexes before its first write (#7545), so its account needs
 * `listIndexes` on the collections it writes: one without it is refused at that write, naming the collection and the
 * grant, as a missing registry or walk grant is; once given, the next write goes on without a restart. A start that
 * finds no partition counter looks for the context's log collections (#11102): an account that may not list them, or not
 * read one, is refused there, never answered that no entry survives.
 *
 * A standalone `mongod` with authorization on, as `MongoLogRegistryGrantTest` runs. In a database of its test's own, a
 * root `ddl: auto` log makes the context's `order` collection with its keys; the account may find and write every
 * collection of the database, and list neither them nor their indexes (no `read` role, which grants both).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoNoneGrantTest {
    private val mongo = GenericContainer(DockerImageName.parse(WowContainers.MONGO_IMAGE))
        .withEnv("MONGO_INITDB_ROOT_USERNAME", ROOT)
        .withEnv("MONGO_INITDB_ROOT_PASSWORD", PASSWORD)
        .withExposedPorts(PORT)
        .waitingFor(Wait.forLogMessage("(?i).*waiting for connections.*", 2))
        .also { it.start() }
    private val address = "${mongo.host}:${mongo.getMappedPort(PORT)}"
    private val admin = MongoClients.create("mongodb://$ROOT:$PASSWORD@$address/?authSource=admin")

    private val order = AggregateType(CONTEXT, ORDER)
    private val collection = MongoNames.of("wow_log", CONTEXT, ORDER)

    @AfterAll
    fun close() {
        admin.close()
        mongo.stop()
    }

    @Test
    fun `an account that may not list a collection's indexes is refused at its first write, naming the grant`() =
        withAccount("wow_none_grant_keys") { database, client ->
            val log = log(client, database.name, Ddl.NONE)
            runBlocking { log.append(stream(order.ref("t", "o-2"))) }.unwritten<IllegalStateException>().assert()
                .hasMessageContaining("This store's account may not list the indexes of the collection $collection")
                .hasMessageContaining("Grant the store's account listIndexes on $collection.")

            database.change("grantPrivilegesToRole", collection, "listIndexes")
            runBlocking { log.append(stream(order.ref("t", "o-2"))) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `a start without counters is refused to an account that may not list the collections, or not read one`() =
        withAccount("wow_none_grant_counters") { database, client ->
            // A restore that lost the counters and the registry's documents, and kept the log's collection.
            val counters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT)
            listOf(counters, MongoEventLog.REGISTRY).forEach {
                database.getCollection(it).deleteMany(Document()).deletedCount.assert().isPositive()
            }
            fun refusal(): String =
                assertThrows<IllegalStateException> { log(client, database.name, Ddl.NONE) }.message!!

            refusal().assert().contains(CONTEXT, counters, "code 13, Unauthorized", "listCollections")
            database.change("grantPrivilegesToRole", "", "listCollections")
            refusal().assert().contains(CONTEXT, counters, collection, "sequence 1")
            database.change("revokePrivilegesFromRole", collection, "find")
            refusal().assert().contains(CONTEXT, counters, "code 13, Unauthorized", "find on $collection")

            listOf(counters, MongoEventLog.REGISTRY).forEach {
                database.getCollection(it).countDocuments().assert().describedAs(it).isZero()
            }
        }

    @Test
    fun `a start with fewer partitions without a partition marker is refused without listCollections or find`() =
        withAccount("wow_none_grant_trailing", partitions = 2) { database, client ->
            val counters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT)
            val marker = "$counters${MongoEventLog.PARTITIONS_MARKER}"
            database.getCollection(counters).deleteOne(Document("_id", 1)).deletedCount.assert().isOne()
            database.getCollection(MongoEventLog.REGISTRY).deleteOne(Document("_id", marker)).deletedCount.assert()
                .isOne()
            fun refusal(): String =
                assertThrows<IllegalStateException> { log(client, database.name, Ddl.NONE, partitions = 1) }.message!!

            refusal().assert()
                .contains(CONTEXT, counters, MongoEventLog.REGISTRY, "code 13, Unauthorized", "listCollections")
                .contains("refusing to start with 1 partitions")
                .doesNotContain("lacks partition counters")
            database.change("grantPrivilegesToRole", "", "listCollections")
            refusal().assert()
                .contains(CONTEXT, counters, "partition 1", collection, "sequence 1")
                .contains("refusing to start with 1 partitions")
            database.change("revokePrivilegesFromRole", collection, "find")
            refusal().assert()
                .contains(CONTEXT, counters, MongoEventLog.REGISTRY, "code 13, Unauthorized", "find on $collection")
                .contains("refusing to start with 1 partitions")

            database.getCollection(MongoEventLog.REGISTRY).find(Document("_id", marker)).first().assert().isNull()
        }

    @Test
    fun `a start with intact counters and a missing partition marker checks grants only when counts match`() =
        withAccount("wow_none_grant_marker", partitions = 4) { database, client ->
            val counters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT)
            val marker = "$counters${MongoEventLog.PARTITIONS_MARKER}"
            database.getCollection(MongoEventLog.REGISTRY).deleteOne(Document("_id", marker)).deletedCount.assert()
                .isOne()

            // Intact counters {0..3} with a misconfigured lower count refuse as repartition without listCollections.
            assertThrows<IllegalStateException> { log(client, database.name, Ddl.NONE, partitions = 2) }.message!!
                .assert().contains(CONTEXT, "4 partitions, not 2")
            database.getCollection(MongoEventLog.REGISTRY).find(Document("_id", marker)).first().assert().isNull()

            // Matching count with only the marker missing still checks beyond 4 and needs listCollections first.
            assertThrows<IllegalStateException> { log(client, database.name, Ddl.NONE, partitions = 4) }.message!!
                .assert()
                .contains(CONTEXT, counters, MongoEventLog.REGISTRY, "code 13, Unauthorized", "listCollections")
                .contains("refusing to start with 4 partitions")
                .doesNotContain("lacks partition counters")
            database.change("grantPrivilegesToRole", "", "listCollections")
            log(client, database.name, Ddl.NONE, partitions = 4)
            database.getCollection(MongoEventLog.REGISTRY).find(Document("_id", marker)).first()!!
                .getInteger(MongoEventLog.PARTITIONS).assert().isEqualTo(4)
        }

    /** Runs [block] with the database [name], as root has it, and the client of its account. */
    private fun withAccount(
        name: String,
        partitions: Int = 1,
        block: (database: MongoDatabase, client: MongoClient) -> Unit,
    ) {
        val root = log(admin, name, Ddl.AUTO, partitions)
        for (partition in 0 until partitions) {
            val ref = generateSequence(0) { it + 1 }.map { order.ref("t", "o-$partition-$it") }
                .first { Partitioner.partitionOf(it, partitions) == partition }
            runBlocking { root.append(stream(ref)) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        val database = admin.getDatabase(name)
        val privileges = database.listCollectionNames().toList()
            .map { privilege(name, it, "find", "insert", "update", "remove") }
        database.runCommand(
            Document("createRole", WRITER).append("privileges", privileges).append("roles", emptyList<Document>()),
        )
        database.runCommand(
            Document("createUser", ACCOUNT).append("pwd", PASSWORD)
                .append("roles", listOf(Document("role", WRITER).append("db", name))),
        )
        MongoClients.create("mongodb://$ACCOUNT:$PASSWORD@$address/?authSource=$name").use { block(database, it) }
    }

    /** Runs [command], which grants or revokes, for the account's role: [action] on [collection], `""` the database. */
    private fun MongoDatabase.change(command: String, collection: String, action: String) {
        runCommand(Document(command, WRITER).append("privileges", listOf(privilege(name, collection, action))))
    }

    private fun privilege(database: String, collection: String, vararg actions: String) =
        Document("resource", Document("db", database).append("collection", collection))
            .append("actions", actions.toList())

    private fun log(client: MongoClient, database: String, ddl: Ddl, partitions: Int = 1) =
        MongoEventLog(client, database, CONTEXT, partitions, options = MongoEventLogOptions(ddl = ddl))
            .also { it.createSchema() }

    private companion object {
        const val PORT = 27017
        const val ROOT = "root"
        const val ACCOUNT = "logs"
        const val PASSWORD = "grant-test-only"
        const val WRITER = "log_writer"
        const val CONTEXT = "grant"
        const val ORDER = "order"
    }
}
