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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.tck.RemovedSnapshotTableSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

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

    override suspend fun structures(unused: Store): List<String> =
        databaseOf(unused).listCollectionNames().toList()

    override suspend fun recordLater(unused: Store) {
        val database = databaseOf(unused)
        MongoSnapshotStore.ensure(database, type.context, type.name)
        database.getCollection(collection(type)).drop()
        val later = database.getCollection(MongoFormat.COLLECTION)
            .updateOne(Filters.eq("_id", MongoSnapshotStore.TABLES), Updates.inc("version", 1))
        check(later.matchedCount == 1L) { "${MongoSnapshotStore.TABLES} has no recorded format." }
    }

    private fun databaseOf(store: Store): MongoDatabase =
        MongoLogFixture.client.getDatabase((store as MongoStore).database)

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
            node.snapshots(type.context).save(orders().first()).written.assert().isTrue()
            database.getCollection(collection(type)).countDocuments().assert().isEqualTo(1L)
            refused(queries, "made again by a write") { record(type).assert().describedAs(it).isEqualTo(recorded) }
        }
    }

    @Test
    fun `under none a query of a collection put back under a record that says removed should be refused`() {
        runBlocking {
            store(orders())
            val rebuilds = checkNotNull(open(Ddl.AUTO).snapshots(type.context).rebuilds)
            val queries = queriesOf(open(Ddl.NONE))
            remove(type)
            // A node that manages its collections finds it, and records it; then an operator puts an empty one back.
            checkNotNull(rebuilds.table(type)).removed.assert().isTrue()
            MongoSnapshotStore.ensure(database, type.context, type.name)
            database.getCollection(collection(type)).listIndexes().map { it.getString("name") }.toList()
                .assert().contains(MongoSnapshotStore.OWNER_INDEX)
            refused(queries, "put back, recorded removed")
            // Raising the generation is what serves it again.
            val current = checkNotNull(rebuilds.table(type))
            rebuilds.prepare(type)
            rebuilds.replace(type, current, current.renewed(2)).assert().isTrue()
            checkNotNull(rebuilds.table(type)).removed.assert().isFalse()
            queries.list(ListQuery()).assert().isEmpty()
        }
    }

    @Test
    fun `under none the refusal should be logged once, naming the owner index to make before the generation`() {
        runBlocking {
            store(orders())
            val queries = queriesOf(open(Ddl.NONE))
            database.getCollection(collection(type)).dropIndex(MongoSnapshotStore.OWNER_INDEX)
            val logged = refusalsOf(type) { refused(queries, "its owner index dropped") }.single()
            logged.assert().contains("[removed]", "raising the generation alone does not bring them back")
            logged.assert().containsSubsequence(
                "Stop every node that serves its queries",
                "create the collection ${collection(type)} with its index ${MongoSnapshotStore.OWNER_INDEX}",
                "raise the generation of its snapshot table there (snapshot.generation",
                "then start the nodes",
            )
        }
    }

    /** What the refusals of [type]'s queries log while [block] runs: other tests' run beside them. */
    private suspend fun refusalsOf(type: AggregateType, block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.map { it.formattedMessage }.filter { "[$type]" in it }
    }
}
