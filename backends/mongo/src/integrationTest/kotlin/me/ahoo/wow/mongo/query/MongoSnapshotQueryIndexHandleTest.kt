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

package me.ahoo.wow.mongo.query

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClients
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.BsonArray
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds

/**
 * The index management of a store's snapshot queries reads the snapshot tables' records and makes the collections
 * through the database as the stores read and write it (#7354), whatever the client's own read preference and write
 * concern, each call within the store's operation timeout.
 */
class MongoSnapshotQueryIndexHandleTest {
    /** One command a client sent: its name, the collection it names, its read preference, write concern and bound. */
    private data class Sent(
        val name: String,
        val collection: String?,
        val readPreference: String?,
        val w: String?,
        val maxTimeMs: Long?,
        val indexes: List<String>,
    )

    @Test
    fun `a store's query indexes should be managed from the primary at majority, within its operation timeout`():
        Unit = runBlocking {
        val sent = ConcurrentLinkedQueue<Sent>()
        val settings = MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
            // The client a host may be given: reads from secondaries, writes acknowledged by one member.
            .readPreference(ReadPreference.secondaryPreferred())
            .writeConcern(WriteConcern.W1)
            .addCommandListener(
                object : CommandListener {
                    override fun commandStarted(event: CommandStartedEvent) {
                        val command = event.command
                        val target = command[event.commandName]
                        sent += Sent(
                            event.commandName,
                            target?.takeIf { it.isString }?.asString()?.value,
                            command.getDocument("\$readPreference", null)?.getString("mode")?.value,
                            command.getDocument("writeConcern", null)?.get("w")?.let { w ->
                                if (w.isString) w.asString().value else w.asNumber().intValue().toString()
                            },
                            command["maxTimeMS"]?.asNumber()?.longValue(),
                            command.getArray("indexes", BsonArray()).map { it.asDocument().getString("name").value },
                        )
                    }
                },
            )
            .build()
        MongoClients.create(settings).use { client ->
            val type = AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")
            // The table is claimed, by a node of the store: its record and its collection exist.
            MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
                .claim(type, 1, SnapshotFill.SUBSCRIPTION, lower = false)
            val store = MongoStore(
                StoreConfig.of("main", MongoStoreProvider.TYPE),
                client,
                MongoLogFixture.DATABASE,
                operationTimeout = TIMEOUT,
            )
            val queries = MongoQueries(store).snapshots(StoreQueryOptions.DEFAULT)
            val schema = QueryFixtures.schema(type, queries.binding(type)!!.storage)
            val plan = QueryIndexPlan.of(schema, listOf(STATUS_INDEX))
            sent.clear()
            queries.manageIndexes(type, plan).created.assert().contains(STATUS_INDEX.name)
            // The record is read as the index listing is: from the primary, not from a secondary.
            val record = sent.first { it.name == "find" && it.collection == MongoSnapshotStore.TABLES }
            val listing = sent.first { it.name == "listIndexes" }
            record.readPreference.assert().isEqualTo(listing.readPreference)
            record.readPreference.assert().isNotEqualTo(ReadPreference.secondaryPreferred().name)
            // Within the store's operation timeout, which bounds each call of its own.
            record.maxTimeMs.assert().isNotNull()
            checkNotNull(record.maxTimeMs).assert().isLessThanOrEqualTo(TIMEOUT.inWholeMilliseconds)
            // Its writes, the collection's making and the declared index, are acknowledged by a majority.
            val writes = sent.filter { it.name in setOf("insert", "update", "createIndexes") }
            writes.assert().isNotEmpty()
            writes.map { it.w }.distinct().assert().containsExactly("majority")
            // A query index's build is waited for as long as it takes: one over a large collection outlasts any bound.
            sent.single { STATUS_INDEX.name in it.indexes }.maxTimeMs.assert().isNull()
        }
    }

    private companion object {
        val TIMEOUT = 7.seconds
        val STATUS_INDEX = QueryIndexDeclaration("ix_order_state_status", listOf("state.status", "state.amount"))
    }
}
