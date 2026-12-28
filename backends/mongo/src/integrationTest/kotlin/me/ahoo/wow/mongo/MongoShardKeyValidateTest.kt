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

import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Validation of `shard_key` indexes when present under `validate` and `auto` (#8634): unsharded collections (with no
 * `shard_key` index) pass, while a `shard_key` index with wrong keys or options is refused naming the differences. One
 * of the same keys and options passes under any name, as an operator who shards the collection makes it (#11545).
 */
class MongoShardKeyValidateTest {
    private val client = MongoLogFixture.client
    private val database = client.getDatabase(MongoLogFixture.DATABASE)

    @Test
    fun `a log collection with a mismatched shard_key index is refused under validate and auto`() {
        val context = MongoLogFixture.newContext()
        openLog(context, Ddl.AUTO, MongoSharding.NONE)
        openLog(context, Ddl.VALIDATE)

        val logCollection = database.getCollection(MongoNames.of("wow_log", context, "order"))
        logCollection.createIndex(Indexes.ascending("partition"), IndexOptions().name(MongoShards.SHARD_KEY))
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> { openLog(context, ddl, MongoSharding.NONE) }.message.assert()
                .contains("The index shard_key of ${logCollection.namespace.collectionName}", "its key is")
        }

        logCollection.dropIndex(MongoShards.SHARD_KEY)
        logCollection.createIndex(Indexes.ascending("partition", "_id"), IndexOptions().name(MongoShards.SHARD_KEY))
        openLog(context, Ddl.VALIDATE)
    }

    @Test
    fun `a claims collection with a mismatched shard_key index is refused under validate and auto`() {
        val context = MongoLogFixture.newContext()
        openLog(context, Ddl.AUTO, MongoSharding.NONE)

        val claimsCollection = database.getCollection(MongoNames.of("wow_claim", context, "order"))
        claimsCollection.createIndex(
            Indexes.ascending("tenant_id", "request_id"),
            IndexOptions().name(MongoShards.SHARD_KEY),
        )
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> { openLog(context, ddl, MongoSharding.NONE) }.message.assert()
                .contains("The index shard_key of ${claimsCollection.namespace.collectionName}", "its key is")
        }

        claimsCollection.dropIndex(MongoShards.SHARD_KEY)
        claimsCollection.createIndex(
            Indexes.compoundIndex(Indexes.ascending("tenant_id"), Indexes.hashed("request_id")),
            IndexOptions().name(MongoShards.SHARD_KEY),
        )
        openLog(context, Ddl.VALIDATE)
    }

    private fun openLog(context: String, ddl: Ddl, sharding: MongoSharding = MongoSharding.AUTO) {
        MongoEventLog(
            client,
            MongoLogFixture.DATABASE,
            context,
            2,
            options = MongoEventLogOptions(ddl = ddl, sharding = sharding),
        ).also {
            it.createSchema()
            it.createCollection("order")
        }
    }

    @Test
    fun `a snapshot collection with a mismatched shard_key index is refused under validate and auto`() {
        val context = MongoLogFixture.newContext()
        MongoSnapshotStore(client, MongoLogFixture.DATABASE, context, sharding = MongoSharding.NONE)
            .createCollection("order")
        MongoSnapshotStore(client, MongoLogFixture.DATABASE, context, ddl = Ddl.VALIDATE).createCollection("order")

        val collection = database.getCollection(MongoSnapshotStore.collectionName(context, "order"))
        collection.createIndex(
            Indexes.ascending("tenant_id", "aggregate_id"),
            IndexOptions().name(MongoShards.SHARD_KEY).unique(true),
        )
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                MongoSnapshotStore(client, MongoLogFixture.DATABASE, context, ddl = ddl, sharding = MongoSharding.NONE)
                    .createCollection("order")
            }.message.assert()
                .contains("The index shard_key of ${collection.namespace.collectionName}")
                .contains("its key is")
                .contains("it is unique, and Wow's is not")
        }

        collection.dropIndex(MongoShards.SHARD_KEY)
        collection.createIndex(
            Indexes.compoundIndex(Indexes.ascending("tenant_id"), Indexes.hashed("aggregate_id")),
            IndexOptions().name(MongoShards.SHARD_KEY),
        )
        MongoSnapshotStore(client, MongoLogFixture.DATABASE, context, ddl = Ddl.VALIDATE).createCollection("order")
    }

    @Test
    fun `a timer collection with a mismatched shard_key index is refused under validate and auto`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val type = AggregateType(context, "order")
        val autoStore = MongoTimerStore(client, MongoLogFixture.DATABASE, context, 2).also { it.createSchema() }
        autoStore.find(type.ref("t", "o-1"), "k")
        MongoTimerStore(client, MongoLogFixture.DATABASE, context, 2, ddl = Ddl.VALIDATE).createSchema()

        val collection = database.getCollection(autoStore.collectionName("order"))
        collection.createIndex(Indexes.descending("partition", "_id"), IndexOptions().name(MongoShards.SHARD_KEY))
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                MongoTimerStore(client, MongoLogFixture.DATABASE, context, 2, ddl = ddl).createSchema()
            }.message.assert().contains("The index shard_key of ${collection.namespace.collectionName}", "its key is")
        }

        collection.dropIndex(MongoShards.SHARD_KEY)
        collection.createIndex(Indexes.ascending("partition", "_id"), IndexOptions().name(MongoShards.SHARD_KEY))
        MongoTimerStore(client, MongoLogFixture.DATABASE, context, 2, ddl = Ddl.VALIDATE).createSchema()
    }

    @Test
    fun `a reservation collection with a mismatched shard_key index is refused under validate and auto`(): Unit =
        runBlocking {
            val type = AggregateType(MongoLogFixture.newContext(), "user")
            val scope = ReservationScope.of(type, "tenant", "name")
            MongoReservationStore(
                client,
                MongoLogFixture.DATABASE,
                sharding = MongoSharding.NONE
            ).read(scope, scope.digestOf("k"))
            MongoReservationStore(client, MongoLogFixture.DATABASE, ddl = Ddl.VALIDATE).read(scope, scope.digestOf("k"))

            val collection = database.getCollection(MongoNames.of("wow_reservation", type.context, type.name))
            collection.createIndex(
                Indexes.ascending("tenant_id", "key_digest"),
                IndexOptions().name(MongoShards.SHARD_KEY).sparse(true),
            )
            listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                assertThrows<IllegalStateException> {
                    MongoReservationStore(client, MongoLogFixture.DATABASE, ddl = ddl, sharding = MongoSharding.NONE)
                        .read(scope, scope.digestOf("k"))
                }.message.assert()
                    .contains("The index shard_key of ${collection.namespace.collectionName}")
                    .contains("its key is")
                    .contains("it is sparse, and Wow's is not")
            }

            collection.dropIndex(MongoShards.SHARD_KEY)
            collection.createIndex(
                Indexes.compoundIndex(Indexes.ascending("tenant_id"), Indexes.hashed("key_digest")),
                IndexOptions().name(MongoShards.SHARD_KEY),
            )
            MongoReservationStore(client, MongoLogFixture.DATABASE, ddl = Ddl.VALIDATE).read(scope, scope.digestOf("k"))
        }

    @Test
    fun `a log's shard key index under MongoDB's default name is taken, and refused when it differs (#11545)`() {
        val context = MongoLogFixture.newContext()
        openLog(context, Ddl.AUTO, MongoSharding.NONE)

        val logCollection = database.getCollection(MongoNames.of("wow_log", context, "order"))
        val name = logCollection.createIndex(Indexes.ascending("partition", "_id"))
        name.assert().isEqualTo("partition_1__id_1")
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl -> openLog(context, ddl, MongoSharding.NONE) }

        logCollection.dropIndex(name)
        logCollection.createIndex(Indexes.ascending("partition", "_id"), IndexOptions().sparse(true))
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> { openLog(context, ddl, MongoSharding.NONE) }.message.assert()
                .contains("The index $name of ${logCollection.namespace.collectionName}")
                .contains("it is sparse, and Wow's is not")
        }
    }

    @Test
    fun `a reservation shard key index under MongoDB's default name is taken, none made beside it (#11545)`(): Unit =
        runBlocking {
            val type = AggregateType(MongoLogFixture.newContext(), "user")
            val scope = ReservationScope.of(type, "tenant", "name")
            val digest = scope.digestOf("k")
            MongoReservationStore(client, MongoLogFixture.DATABASE, sharding = MongoSharding.NONE).read(scope, digest)

            val collection = database.getCollection(MongoNames.of("wow_reservation", type.context, type.name))
            val keys = Indexes.compoundIndex(Indexes.ascending("tenant_id"), Indexes.hashed("key_digest"))
            val name = collection.createIndex(keys)
            name.assert().isEqualTo("tenant_id_1_key_digest_hashed")

            // What sharding does first under auto: the server refuses a second index of these keys; this one serves.
            val definition = MongoIndexDefinition(keys, IndexOptions().name(MongoShards.SHARD_KEY))
            MongoFormat.createIndex(collection, definition, matchByKey = true)
            assertThrows<IllegalStateException> { MongoFormat.createIndex(collection, definition) }.message.assert()
                .contains("The index shard_key of ${collection.namespace.collectionName} is missing")

            // On a sharded cluster, auto shards the collection over the operator's index.
            listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                MongoReservationStore(client, MongoLogFixture.DATABASE, ddl = ddl).read(scope, digest)
            }
            collection.listIndexes().map { it.getString("name") }.toList().assert()
                .containsExactlyInAnyOrder("_id_", name)
        }
}
