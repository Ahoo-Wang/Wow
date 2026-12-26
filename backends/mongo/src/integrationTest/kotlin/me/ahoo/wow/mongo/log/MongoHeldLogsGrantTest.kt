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

package me.ahoo.wow.mongo.log

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName

/**
 * What a MongoDB store's account needs to say which logs the store holds ([HeldLogs], #10783): `find` on the registry,
 * and, where that lists the type, `find` on its log collection and `listCollections` on the database. MongoDB checks a
 * privilege before it looks for the collection, so an account scoped to the snapshots is refused (`13`) where no log
 * ever was too; each refusal names its grant.
 *
 * A standalone `mongod` with authorization on, as `MongoNoneGrantTest` runs.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoHeldLogsGrantTest : MongoLogFixtures() {
    private val mongo = GenericContainer(DockerImageName.parse(WowContainers.MONGO_IMAGE))
        .withEnv("MONGO_INITDB_ROOT_USERNAME", ROOT)
        .withEnv("MONGO_INITDB_ROOT_PASSWORD", PASSWORD)
        .withExposedPorts(PORT)
        .waitingFor(Wait.forLogMessage("(?i).*waiting for connections.*", 2))
        .also { it.start() }
    private val address = "${mongo.host}:${mongo.getMappedPort(PORT)}"
    private val admin = MongoClients.create("mongodb://$ROOT:$PASSWORD@$address/?authSource=admin")
    private val order = AggregateType(CONTEXT, "order")
    private val collection = MongoNames.of(MongoEventLog.PREFIX, CONTEXT, "order")

    @AfterAll
    fun close() {
        admin.close()
        mongo.stop()
    }

    @Test
    fun `an account scoped to the snapshots is refused by name until it has each grant, on a database without a log too`() {
        val registry = MongoEventLog.REGISTRY
        admin.getDatabase(DATABASE).runCommand(
            Document("createRole", ROLE)
                .append("privileges", listOf(privilege("wow_snapshot__held__order", "find", "insert", "update")))
                .append("roles", emptyList<Document>()),
        )
        admin.getDatabase(DATABASE).runCommand(
            Document("createUser", ACCOUNT).append("pwd", PASSWORD)
                .append("roles", listOf(Document("role", ROLE).append("db", DATABASE))),
        )
        MongoClients.create("mongodb://$ACCOUNT:$PASSWORD@$address/?authSource=$DATABASE").use { client ->
            admin.getDatabase(DATABASE).listCollectionNames().toList().assert().doesNotContain(registry)
            assertThrownBy<IllegalStateException> { placeOf(client) }
                .hasMessageContaining("This store's account may not read the registry $registry")
                .hasMessageContaining(order.toString())
                .hasMessageContaining("Grant the store's account find on $registry")
            assertThrownBy<IllegalStateException> { types(client) }
                .hasMessageContaining("This store's account may not read the registry $registry")
                .hasMessageContaining("Grant the store's account find on $registry")
            assertThrownBy<IllegalStateException> { outside(client, "shared") }
                .hasMessageContaining("This store's account may not read the registry $registry")
                .hasMessageContaining("commits of $order outside the tenant shared")
                .hasMessageContaining("Grant the store's account find on $registry")
            grant(privilege(registry, "find"))
            placeOf(client).assert().isNull()
            types(client).assert().isEmpty()
            outside(client, "shared").assert().isNull()

            runBlocking {
                MongoEventLog(admin, DATABASE, CONTEXT, 1).also { it.createSchema() }
                    .append(stream("o-1", 1, aggregate = order))
            }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
            assertThrownBy<IllegalStateException> { placeOf(client) }
                .hasMessageContaining("This store's account may not read the log collection $collection")
                .hasMessageContaining("Grant the store's account find on $collection")
            assertThrownBy<IllegalStateException> { outside(client, "shared") }
                .hasMessageContaining("This store's account may not read the log collection $collection")
                .hasMessageContaining("Grant the store's account find on $collection")
            grant(privilege(collection, "find"))
            // The two finds are all it asks: it lists no collections.
            outside(client, "shared").assert().isEqualTo(order.ref("tenant", "o-1"))
            outside(client, "tenant").assert().isNull()
            assertThrownBy<IllegalStateException> { placeOf(client) }
                .hasMessageContaining("This store's account may not list the collections of the database $DATABASE")
                .hasMessageContaining("Grant the store's account listCollections on the database $DATABASE")
            grant(privilege("", "listCollections"))
            placeOf(client).assert().isNotNull().isEqualTo(placeOf(admin))
            types(client).assert().containsExactly(order)
        }
    }

    private fun placeOf(client: MongoClient): Any? {
        val store = MongoStore(StoreConfig.of("snapshots", MongoStoreProvider.TYPE), client, DATABASE)
        return runBlocking { checkNotNull(store.facet(HeldLogs::class.java)).placeOf(order) }
    }

    private fun types(client: MongoClient): Set<AggregateType> {
        val store = MongoStore(StoreConfig.of("snapshots", MongoStoreProvider.TYPE), client, DATABASE)
        return runBlocking { checkNotNull(store.facet(HeldLogs::class.java)).types() }
    }

    private fun outside(client: MongoClient, tenant: String): AggregateRef? {
        val store = MongoStore(StoreConfig.of("main", MongoStoreProvider.TYPE), client, DATABASE)
        return runBlocking { checkNotNull(store.facet(HeldLogs::class.java)).outside(order, tenant) }
    }

    private fun privilege(collection: String, vararg actions: String) =
        Document("resource", Document("db", DATABASE).append("collection", collection))
            .append("actions", actions.toList())

    private fun grant(privilege: Document) {
        admin.getDatabase(DATABASE)
            .runCommand(Document("grantPrivilegesToRole", ROLE).append("privileges", listOf(privilege)))
    }

    private companion object {
        const val PORT = 27017
        const val ROOT = "root"
        const val ACCOUNT = "snapshots"
        const val PASSWORD = "grant-test-only"
        const val ROLE = "snapshot_writer"
        const val DATABASE = "wow_held_grant"
        const val CONTEXT = "held"
    }
}
