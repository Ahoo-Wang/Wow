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
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.IndexOptions
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.query.tck.SnapshotQueryIndexManagementSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The index contract against MongoDB: each test's fresh context is a fresh snapshot collection. A build is held at the
 * failpoint after it started (`hangAfterInitializingIndexBuild`): on a single-node replica set of the class's own with
 * the server's test commands on, which no other test's server has; on the cluster `wow-test.mongo.url` names, whose
 * servers have none, the cases that hold a build are skipped. The long writer is a transaction that wrote into the
 * collection.
 */
class MongoQueryIndexManagementTest : SnapshotQueryIndexManagementSpec() {
    private val database = client.getDatabase(MongoLogFixture.DATABASE)
    private val admin = client.getDatabase(ADMIN)
    private val collection: MongoCollection<Document>
        get() = database.getCollection(MongoSnapshotStore.collectionName(type.context, type.name))

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        val store = MongoSnapshotStore(client, MongoLogFixture.DATABASE, type.context)
        store.createCollection(type.name)
        snapshots.forEach { store.save(it) }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(MongoSnapshotQueryStorage(client, MongoLogFixture.DATABASE, type.context).binding(type))

    override fun queries(ddl: Ddl): StoreQueryBindings {
        val store =
            MongoStore(
                StoreConfig.of("indexes", MongoStoreProvider.TYPE, ddl = ddl),
                client,
                MongoLogFixture.DATABASE
            )
        return MongoQueries(store).snapshots(StoreQueryOptions.of(ddl))
    }

    override fun holdBuild(): AutoCloseable {
        // A failpoint is set on the server a client reaches: a mongos sets none on the shards that build.
        assumeFalse(sharded, "A build is held at a shard's failpoint, which a mongos does not set.")
        failPoint(true)
        return AutoCloseable { failPoint(false) }
    }

    override fun holdWrites(): AutoCloseable {
        val session = client.startSession()
        session.startTransaction()
        collection.insertOne(session, Document("_id", Document("t", HELD).append("a", type.context)))
        val end = { synchronized(session) { if (session.hasActiveTransaction()) session.abortTransaction() } }
        // Through a mongos nothing bounds a step behind the transaction but its lifetime, which MongoDB ends at
        // `transactionLifetimeLimitSeconds`: played here at TRANSACTION_LIFETIME.
        val lifetime = if (sharded) {
            ENDS.schedule(
                end,
                TRANSACTION_LIFETIME.inWholeMilliseconds,
                TimeUnit.MILLISECONDS
            )
        } else {
            null
        }
        return AutoCloseable {
            lifetime?.cancel(false)
            end()
            session.close()
        }
    }

    // MongoDB keeps nothing of a build that ended before it finished: the index is built again, held, and killed.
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
        collection.createIndex(Document("tenant_id", 1).append("version", 1), IndexOptions().name(OPERATOR_INDEX))
        return OPERATOR_INDEX
    }

    // The topology's bound, as the operate page states it, not as the code sets it: on a replica set a build waits at
    // most a second for the collection's lock, and a write at most as long behind it; through a mongos, where nothing
    // watches a build, a write waits for the holder's transaction to end, at most its lifetime.
    override val heldWritesBound: Duration
        get() = (if (sharded) TRANSACTION_LIFETIME else DOCUMENTED_LOCK_WAIT) + 1.5.seconds

    @Test
    fun `a build that meets another's build of its index should be answered as that build, at once`() {
        runBlocking {
            store(orders())
            indexes().prepare(type)
        }
        val plan = runBlocking { indexPlan("ix_joined" to listOf("state.status")) }
        val index = MongoQueryIndexes.plan(type.context, type.name, plan).single()
        val holder = holdBuild()
        val first = CompletableFuture.supplyAsync { indexes().manage(type, plan) }
        holder.use {
            while (buildOf(index.name) == null && !first.isDone) Thread.sleep(POLL_MS)
            // Another node that found the index missing a moment before: its createIndexes meets the first build.
            val joined = CompletableFuture.supplyAsync {
                MongoIndexBuild(database, admin, collection.namespace.collectionName, index, everyShard = false).run()
            }.get(BOUND_S, TimeUnit.SECONDS)
            joined.assert().isEqualTo(MongoIndexBuild.Outcome.JOINED)
            buildOf(index.name).assert().isNotNull()
        }
        // The first build, left running, ends as it would have.
        first.get(BOUND_S, TimeUnit.SECONDS).created.assert().containsExactly(index.name)
    }

    // MongoDB holds one index of one specification: the planned index, made again under the operator's name.
    override fun sameSpecification(name: String): String {
        val spec = collection.listIndexes().first { it.getString("name") == name }
        collection.dropIndex(name)
        val options = IndexOptions().name(TWIN_INDEX).sparse(spec.getBoolean("sparse", false))
        spec.get("partialFilterExpression", Document::class.java)?.let(options::partialFilterExpression)
        collection.createIndex(spec.get("key", Document::class.java), options)
        return TWIN_INDEX
    }

    @Test
    fun `a build killed as it began should be answered as building, and built again when asked again`() {
        runBlocking {
            store(orders())
            indexes().prepare(type)
        }
        val plan = runBlocking { indexPlan("ix_race" to listOf("state.status")) }
        val name = indexes().inspect(type, plan).missing.single()
        val holder = holdBuild()
        val building = CompletableFuture.supplyAsync { indexes().manage(type, plan) }
        holder.use {
            var listed = buildOf(name)
            while (listed == null && !building.isDone) {
                Thread.sleep(POLL_MS)
                listed = buildOf(name)
            }
            // The watchdog's kill landing as the lock was granted: the command of the build just begun ends.
            val command = admin.aggregate(
                listOf(
                    Document("\$currentOp", Document()),
                    Document(
                        "\$match",
                        Document("command.createIndexes", collection.namespace.collectionName)
                            .append("desc", Document("\$not", Document("\$regex", "^IndexBuildsCoordinator"))),
                    ),
                ),
            ).first()!!
            admin.runCommand(Document("killOp", 1).append("op", command["opid"]))
        }
        val answer = building.get(BOUND_S, TimeUnit.SECONDS)
        answer.created.assert().isEmpty()
        answer.building.map { it.name }.assert().containsExactly(name)
        indexNames().assert().doesNotContain(name)
        indexes().manage(type, plan).created.assert().containsExactly(name)
    }

    override fun indexNames(): Set<String> = collection.listIndexes().mapTo(HashSet()) { it.getString("name") }

    // A build gives an index a storage ident of its own (`$collStats`, which `readWrite` may read): equal means kept.
    // On a sharded cluster `$collStats` returns one document per shard in arbitrary order, so key each URI by shard.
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
            // A cluster started without test commands (test/mongo-cluster) has no failpoint; an authenticated one lets
            // only an administrator set one.
            assumeTrue(
                failure.errorCode != COMMAND_NOT_FOUND && failure.errorCode != UNAUTHORIZED,
                "No failpoint holds a build here: the server's test commands are off, or the user may not set one.",
            )
            throw failure
        }
    }

    /** The operation of the build of [name] in progress on the collection, or null when none is listed yet. */
    private fun buildOf(name: String): Any? = database.runCommand(
        Document("listIndexes", collection.namespace.collectionName).append("includeIndexBuildInfo", true),
    ).get("cursor", Document::class.java).getList("firstBatch", Document::class.java)
        .firstOrNull { it.get("spec", Document::class.java).getString("name") == name }
        ?.get("indexBuildInfo", Document::class.java)?.get("opid")

    internal companion object {
        /** The cluster the run names, else a replica set of this class's own with the server's test commands on. */
        val client: MongoClient by lazy {
            if (System.getProperty(WowContainers.MONGO_URL).isNullOrBlank()) {
                val mongo = WowContainers.newMongo()
                    .withCommand("--replSet", "docker-rs", "--setParameter", "enableTestCommands=1")
                    .also { it.start() }
                MongoClients.create(mongo.replicaSetUrl)
            } else {
                MongoLogFixture.client
            }
        }

        val sharded: Boolean by lazy { client === MongoLogFixture.client && MongoLogFixture.sharded }

        const val HELD = "held"
        const val OPERATOR_INDEX = "ops_by_version"
        const val TWIN_INDEX = "ops_status"
        const val FAIL_POINT = "hangAfterInitializingIndexBuild"
        const val COMMAND_NOT_FOUND = 59

        /** The longest a build waits for the collection's lock on a replica set, as the operate page says. */
        val DOCUMENTED_LOCK_WAIT: Duration = 1.seconds

        /** The lifetime the held transaction plays through a mongos: MongoDB's `transactionLifetimeLimitSeconds`. */
        val TRANSACTION_LIFETIME: Duration = 3.seconds
        val ENDS: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor {
            Thread(
                it
            ).apply { isDaemon = true }
        }
        const val UNAUTHORIZED = 13
        const val POLL_MS = 20L
        const val BOUND_S = 10L
    }
}
