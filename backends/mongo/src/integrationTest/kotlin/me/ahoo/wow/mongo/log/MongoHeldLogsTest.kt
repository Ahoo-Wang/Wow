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

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.UuidRepresentation
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.mongodb.MongoDBContainer
import java.util.UUID

/**
 * Where a MongoDB store holds the streams of a type ([HeldLogs], #10783): its collection, the same one for every client
 * of one database and no other's. The answer creates nothing, whatever the store holds and whatever its `ddl`.
 */
class MongoHeldLogsTest : MongoLogFixtures() {
    private val client = MongoLogFixture.client
    private val database = "held_" + UUID.randomUUID().toString().take(DATABASE_MARK)
    private val order = AggregateType(CONTEXT, "order")

    @AfterEach
    fun dropDatabases() = listOf(database, "${database}_b").forEach { client.getDatabase(it).drop() }

    private fun store(database: String = this.database, ddl: Ddl = Ddl.AUTO, client: MongoClient = this.client) =
        MongoStore(StoreConfig.of("main", MongoStoreProvider.TYPE, ddl), client, database)

    private fun MongoStore.placeOf(type: AggregateType): Any? =
        runBlocking { checkNotNull(facet(HeldLogs::class.java)).placeOf(type) }

    private fun MongoStore.recordedTypes(): Set<AggregateType> =
        runBlocking { checkNotNull(facet(HeldLogs::class.java)).types() }

    /** The log of [context] in [database], its registry made, and the collections of [aggregates]. */
    private fun log(vararg aggregates: String, database: String = this.database, context: String = CONTEXT) =
        MongoEventLog(client, database, context, PARTITIONS).also { log ->
            log.createSchema()
            aggregates.forEach { log.createCollection(it) }
        }

    private fun MongoEventLog.commit(type: AggregateType): Unit = runBlocking {
        append(stream("a-1", 1, aggregate = type)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private fun collections(): List<String> = client.getDatabase(database).listCollectionNames().toList().sorted()

    /** The registered types: the registry also records each log's partition count, which names none. */
    private fun registered(): List<String> = client.getDatabase(database).getCollection(MongoEventLog.REGISTRY).find()
        .toList().mapNotNull { it.getString(MongoEventLog.AGGREGATE) }

    @Test
    fun `an empty database holds none and stays empty, whatever the store's ddl`() {
        Ddl.entries.forEach { ddl ->
            store(ddl = ddl).placeOf(order).assert().describedAs("$ddl").isNull()
            store(ddl = ddl).recordedTypes().assert().describedAs("$ddl").isEmpty()
        }
        collections().assert().isEmpty()
    }

    @Test
    fun `a type registered without a commit is held nowhere, nor is one the store never had, and nothing is made`() {
        val log = log("order")
        val before = collections()
        registered().assert().containsExactly("order")

        store().placeOf(order).assert().isNull()
        store().placeOf(AggregateType(CONTEXT, "cart")).assert().isNull()
        collections().assert().isEqualTo(before)
        registered().assert().containsExactly("order")

        // A void is no commit: its request was given up before it had one.
        runBlocking { log.voidRequest(order.ref("tenant", "a-1"), "given-up") }
            .assert().isEqualTo(RequestLookup.Voided)
        store().placeOf(order).assert().isNull()
    }

    @Test
    fun `a committed type is held at one place, whichever client asks, and at another in another database`() {
        log("order", "cart").commit(order)
        val place = store().placeOf(order)
        place.assert().isNotNull()
        store(ddl = Ddl.NONE).placeOf(order).assert().isEqualTo(place)
        store().placeOf(AggregateType(CONTEXT, "cart")).assert().isNull()
        store().placeOf(AggregateType("other", "order")).assert().isNull()

        // A client decodes a UUID as its settings say, and by default not at all: the place is the same.
        UuidRepresentation.entries.forEach { representation ->
            val settings = MongoClientSettings.builder().applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .uuidRepresentation(representation).build()
            MongoClients.create(settings).use { again ->
                store(client = again).placeOf(order).assert().describedAs("$representation").isEqualTo(place)
            }
        }

        log("order", database = "${database}_b").commit(order)
        store("${database}_b").placeOf(order).assert().isNotNull().isNotEqualTo(place)
    }

    @Test
    fun `a dropped collection is no place, though its registry record stands`() {
        log("order").commit(order)
        client.getDatabase(database).getCollection(MongoNames.of(MongoEventLog.PREFIX, CONTEXT, "order")).drop()
        registered().assert().containsExactly("order")
        store().placeOf(order).assert().isNull()
    }

    @Test
    fun `a context whose name makes the same collection is not answered with another's commits`() {
        val holder = AggregateType("shop_a", "order")
        log("order", context = holder.context).commit(holder)
        store().placeOf(holder).assert().isNotNull()
        store().placeOf(AggregateType("shop-a", "order")).assert().isNull()
    }

    @Test
    fun `a type a store holds none of costs one read, and a held one three`() {
        log("order").commit(order)
        val store = store(client = CountedMongo.client)
        fun readsOf(type: AggregateType) = CountedMongo.commandsOf { store.placeOf(type) }.second.map { it.name }

        readsOf(AggregateType(CONTEXT, "cart")).assert().containsExactly("find")
        readsOf(order).assert().containsExactly("find", "find", "listCollections")
    }

    @Test
    fun `types lists every registered aggregate type across contexts and skips partition markers`() {
        log("order", "cart", context = "shop").commit(AggregateType("shop", "order"))
        log("account", context = "bank")
        val before = collections()
        store(ddl = Ddl.NONE).recordedTypes().assert().containsExactlyInAnyOrder(
            AggregateType("shop", "order"),
            AggregateType("shop", "cart"),
            AggregateType("bank", "account"),
        )
        collections().assert().isEqualTo(before)
    }

    @Test
    fun `asking a standalone server does not refuse it as a log would`() {
        MongoDBContainer(WowContainers.MONGO_IMAGE).use { standalone ->
            standalone.start()
            MongoClients.create(standalone.connectionString).use { alone ->
                val store = store(client = alone)
                store.placeOf(order).assert().isNull()
                store.recordedTypes().assert().isEmpty()
                assertThrows<IllegalStateException> { store.log(CONTEXT, PARTITIONS) }
            }
        }
    }

    private companion object {
        const val CONTEXT = "held"
        const val PARTITIONS = 2
        const val DATABASE_MARK = 8
    }
}
