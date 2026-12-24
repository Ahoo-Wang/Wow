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

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.tck.RemovedSnapshotTableSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * What the snapshot queries of a MongoDB store answer once a snapshot collection is dropped, or its owner index alone,
 * the store's mark of the collection.
 */
class MongoRemovedSnapshotCollectionTest : RemovedSnapshotTableSpec() {
    private val database: MongoDatabase = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
    private val unused = mutableListOf<String>()

    @AfterEach
    fun drop() = unused.forEach { MongoLogFixture.client.getDatabase(it).drop() }

    /** No statement of MongoDB misses a collection: under `auto` and `validate` the next maintenance round finds it. */
    override val refusing: Set<Ddl> = setOf(Ddl.NONE)

    override fun open(ddl: Ddl): Store = open(ddl, MongoLogFixture.DATABASE)

    override fun openUnused(): Store = open(Ddl.NONE, MongoLogFixture.newContext("unused").also { unused += it })

    private fun open(ddl: Ddl, database: String): Store =
        MongoStore(StoreConfig.of("removed", MongoStoreProvider.TYPE, ddl = ddl), MongoLogFixture.client, database)

    override suspend fun remove(type: AggregateType) = database.getCollection(collection(type)).drop()

    override suspend fun record(type: AggregateType): String? =
        database.getCollection(MongoSnapshotStore.TABLES).find(Filters.eq("_id", collection(type))).first()?.toJson()

    private fun collection(type: AggregateType) = MongoSnapshotStore.collectionName(type.context, type.name)

    @Test
    fun `under none a query of a collection whose owner index was dropped should be refused, its documents kept`() {
        runBlocking {
            store(orders())
            val queries = queriesOf(open(Ddl.NONE))
            val recorded = record(type)
            database.getCollection(collection(type)).dropIndex(MongoSnapshotStore.OWNER_INDEX)
            refused(queries, "its owner index dropped") { record(type).assert().describedAs(it).isEqualTo(recorded) }
            database.getCollection(collection(type)).countDocuments().assert().isEqualTo(orders().size.toLong())
        }
    }

    @Test
    fun `under none a query of a collection a write made again should be refused, never answered from that write`() {
        runBlocking {
            store(orders())
            val node = open(Ddl.NONE)
            val queries = queriesOf(node)
            val recorded = record(type)
            remove(type)
            // MongoDB makes the collection again on any insert, without the owner index.
            node.snapshots(type.context).save(orders().first()).assert().isTrue()
            database.getCollection(collection(type)).countDocuments().assert().isEqualTo(1L)
            refused(queries, "made again by a write") { record(type).assert().describedAs(it).isEqualTo(recorded) }
        }
    }
}
