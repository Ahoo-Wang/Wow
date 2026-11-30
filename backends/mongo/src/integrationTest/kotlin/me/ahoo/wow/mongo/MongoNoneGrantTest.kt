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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName

/**
 * Under `ddl: none` a store lists a collection's indexes before its first write (#7545), so its account needs
 * `listIndexes` on the collections it writes: one without it is refused at that write, naming the collection and the
 * grant, as a missing registry or walk grant is; once given, the next write goes on without a restart.
 *
 * A standalone `mongod` with authorization on, as `MongoLogRegistryGrantTest` runs. A root `ddl: auto` log makes the
 * context's `order` collection with its keys; the account may find and write every collection of the database, and
 * list none's indexes (no `read` role, which grants `listIndexes`).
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

    @AfterAll
    fun close() {
        admin.close()
        mongo.stop()
    }

    @Test
    fun `an account that may not list a collection's indexes is refused at its first write, naming the grant`() {
        val order = AggregateType(CONTEXT, ORDER)
        runBlocking { log(admin, Ddl.AUTO).append(stream(order.ref("t", "o-1"))) }
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val database = admin.getDatabase(DATABASE)
        val privileges = database.listCollectionNames().toList().map { collection ->
            Document("resource", Document("db", DATABASE).append("collection", collection))
                .append("actions", listOf("find", "insert", "update", "remove"))
        }
        database.runCommand(
            Document("createRole", WRITER).append("privileges", privileges).append("roles", emptyList<Document>()),
        )
        database.runCommand(
            Document("createUser", ACCOUNT).append("pwd", PASSWORD)
                .append("roles", listOf(Document("role", WRITER).append("db", DATABASE))),
        )
        val collection = MongoNames.of("wow_log", CONTEXT, ORDER)
        MongoClients.create("mongodb://$ACCOUNT:$PASSWORD@$address/?authSource=$DATABASE").use { client ->
            val log = log(client, Ddl.NONE)
            assertThrownBy<IllegalStateException> { runBlocking { log.append(stream(order.ref("t", "o-2"))) } }
                .hasMessageContaining("This store's account may not list the indexes of the collection $collection")
                .hasMessageContaining("Grant the store's account listIndexes on $collection.")

            database.runCommand(
                Document("grantPrivilegesToRole", WRITER).append(
                    "privileges",
                    listOf(
                        Document("resource", Document("db", DATABASE).append("collection", collection))
                            .append("actions", listOf("listIndexes")),
                    ),
                ),
            )
            runBlocking { log.append(stream(order.ref("t", "o-2"))) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    private fun log(client: MongoClient, ddl: Ddl) =
        MongoEventLog(client, DATABASE, CONTEXT, 1, options = MongoEventLogOptions(ddl = ddl))
            .also { it.createSchema() }

    private companion object {
        const val PORT = 27017
        const val ROOT = "root"
        const val ACCOUNT = "logs"
        const val PASSWORD = "grant-test-only"
        const val WRITER = "log_writer"
        const val DATABASE = "wow_none_grant"
        const val CONTEXT = "grant"
        const val ORDER = "order"
    }
}
