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

import com.mongodb.MongoCommandException
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.IndexOptions
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.query.tck.EventQueryIndexManagementSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The event-log index contract against MongoDB: each test's fresh context is a fresh log collection. */
class MongoEventQueryIndexManagementTest : EventQueryIndexManagementSpec() {
    private val client = MongoQueryIndexManagementTest.client
    private val sharded = MongoQueryIndexManagementTest.sharded
    private val store = MongoStore(
        StoreConfig.of("event-indexes", MongoStoreProvider.TYPE),
        client,
        MongoLogFixture.DATABASE,
    )
    private val database = client.getDatabase(MongoLogFixture.DATABASE)
    private val admin = client.getDatabase(ADMIN)
    private val collection: MongoCollection<Document>
        get() = database.getCollection(MongoQueryIndexes.logCollection(type.context, type.name))

    override suspend fun store(streams: List<Append>) {
        val log = store.log(type.context, PARTITIONS) as MongoEventLog
        log.createSchema()
        log.createCollection(type.name)
        streams.forEach { (log.append(it.stream, it.transport) is AppendOutcome.Committed).assert().isTrue() }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(MongoEventQueryStorage(client, MongoLogFixture.DATABASE, type.context).binding(type))

    override fun queries(ddl: Ddl): StoreQueryBindings {
        val configured = if (ddl == Ddl.AUTO) {
            store
        } else {
            MongoStore(
                StoreConfig.of("event-indexes", MongoStoreProvider.TYPE, ddl = ddl),
                client,
                MongoLogFixture.DATABASE,
            )
        }
        return MongoQueries(configured).events(StoreQueryOptions.of(ddl))
    }

    override fun holdBuild(): AutoCloseable {
        assumeFalse(sharded, "A build is held at a shard's failpoint, which a mongos does not set.")
        failPoint(true)
        return AutoCloseable { failPoint(false) }
    }

    override fun holdWrites(): AutoCloseable {
        val session = client.startSession()
        session.startTransaction()
        collection.insertOne(session, Document("_id", Document("t", HELD).append("a", type.context)))
        val end = { synchronized(session) { if (session.hasActiveTransaction()) session.abortTransaction() } }
        val lifetime = if (sharded) {
            ENDS.schedule(end, TRANSACTION_LIFETIME.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } else {
            null
        }
        return AutoCloseable {
            lifetime?.cancel(false)
            end()
            session.close()
        }
    }

    override fun interrupt(name: String) {
        val spec = collection.listIndexes().first { it.getString("name") == name }
        collection.dropIndex(name)
        val options = IndexOptions().name(name).sparse(spec.getBoolean("sparse", false))
        spec.get("partialFilterExpression", Document::class.java)?.let(options::partialFilterExpression)
        val build = FutureTask { collection.createIndex(spec.get("key", Document::class.java), options) }
        holdBuild().use {
            Thread.ofVirtual().start(build)
            var opid = buildOf(name)
            while (opid == null && !build.isDone) {
                Thread.sleep(POLL_MS)
                opid = buildOf(name)
            }
            admin.runCommand(Document("killOp", 1).append("op", checkNotNull(opid)))
            val failure = runCatching { build.get(BOUND_S, TimeUnit.SECONDS) }.exceptionOrNull()
            (failure as? ExecutionException)?.cause.assert().isInstanceOf(MongoCommandException::class.java)
        }
        indexNames().assert().doesNotContain(name)
    }

    override fun operatorIndex(): String {
        collection.createIndex(Document("tenant_id", 1).append("commit_time", 1), IndexOptions().name(OPERATOR_INDEX))
        return OPERATOR_INDEX
    }

    override val heldWritesBound: Duration
        get() = (if (sharded) TRANSACTION_LIFETIME else DOCUMENTED_LOCK_WAIT) + 1.5.seconds

    override fun sameSpecification(name: String): String {
        val spec = collection.listIndexes().first { it.getString("name") == name }
        collection.dropIndex(name)
        val options = IndexOptions().name(TWIN_INDEX).sparse(spec.getBoolean("sparse", false))
        spec.get("partialFilterExpression", Document::class.java)?.let(options::partialFilterExpression)
        collection.createIndex(spec.get("key", Document::class.java), options)
        return TWIN_INDEX
    }

    override fun indexNames(): Set<String> = collection.listIndexes().mapTo(HashSet()) { it.getString("name") }

    override fun identity(name: String): Any =
        collection.aggregate(listOf(Document("\$collStats", Document("storageStats", Document()))))
            .associate { doc ->
                (doc.getString("shard") ?: "") to doc.get("storageStats", Document::class.java)
                    .get("indexDetails", Document::class.java)
                    .get(name, Document::class.java)
                    .getString("uri")
            }

    private fun failPoint(on: Boolean) {
        val command = Document("configureFailPoint", FAIL_POINT).append("mode", if (on) "alwaysOn" else "off")
        try {
            admin.runCommand(command)
        } catch (failure: MongoCommandException) {
            assumeTrue(
                failure.errorCode != COMMAND_NOT_FOUND && failure.errorCode != UNAUTHORIZED,
                "No failpoint holds a build here: the server's test commands are off, or the user may not set one.",
            )
            throw failure
        }
    }

    private fun buildOf(name: String): Any? = database.runCommand(
        Document("listIndexes", collection.namespace.collectionName).append("includeIndexBuildInfo", true),
    ).get("cursor", Document::class.java).getList("firstBatch", Document::class.java)
        .firstOrNull { it.get("spec", Document::class.java).getString("name") == name }
        ?.get("indexBuildInfo", Document::class.java)?.get("opid")

    private companion object {
        const val PARTITIONS = 4
        const val HELD = "held"
        const val OPERATOR_INDEX = "ops_by_commit_time"
        const val TWIN_INDEX = "ops_access"
        const val FAIL_POINT = "hangAfterInitializingIndexBuild"
        const val COMMAND_NOT_FOUND = 59
        val DOCUMENTED_LOCK_WAIT: Duration = 1.seconds
        val TRANSACTION_LIFETIME: Duration = 3.seconds
        val ENDS: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor {
            Thread(it).apply { isDaemon = true }
        }
        const val UNAUTHORIZED = 13
        const val POLL_MS = 20L
        const val BOUND_S = 10L
    }
}
