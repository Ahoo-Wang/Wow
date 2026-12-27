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
import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.MongoOperationTimeoutException
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.query.store.QueryIndexBuild
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * What the index management answers for each reply MongoDB may give, held against a server that answers as told: a
 * mongos's per-shard replies, an interrupted or refused build, a drop given up, a build's progress the user may not see.
 * The integration tests hold the same against a real server where one can be made to answer so; these hold the
 * answers a test server cannot be made to give at will (a shard that lacks an index, an unauthorized `$currentOp`).
 * A wrong assumption about a build or a stop fails its row within the class's timeout, never holds the test task.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MongoQueryIndexManagementAnswersTest {
    private val index = MongoQueryIndex.managed("ctx", "order", "ix_status", listOf("tenant_id", "state.status"))
    private val old = MongoQueryIndex.managed("ctx", "order", "ix_status", listOf("tenant_id", "state.amount"))
    private val name = index.collection

    /** What `listIndexes` lists: the indexes that stand, by name, and those building, by name and their info. */
    private var listed: List<Document> = emptyList()
    private var listFailure: Throwable? = null
    private var mongos = false
    private var created: () -> Document = { Document("numIndexesBefore", 1).append("numIndexesAfter", 2) }
    private var operations: () -> List<Document> = { emptyList() }
    private val sent = mutableListOf<Document>()

    private val collection = mockk<MongoCollection<Document>>(relaxed = true)
    private val database = mockk<MongoDatabase>().also { database ->
        every { database.writeConcern } returns WriteConcern.MAJORITY
        every { database.withTimeout(any(), any<TimeUnit>()) } returns database
        every { database.getCollection(name) } returns collection
        every { database.runCommand(any<Bson>()) } answers {
            val command = firstArg<Bson>() as Document
            synchronized(sent) { sent += command }
            when (command.keys.first()) {
                "listIndexes" -> listFailure?.let { throw it } ?: Document("cursor", Document("firstBatch", listed))
                "createIndexes" -> created()
                else -> error("unexpected $command")
            }
        }
    }
    private val admin = mockk<MongoDatabase>().also { admin ->
        every { admin.runCommand(any<Bson>()) } answers {
            val command = firstArg<Bson>() as Document
            if (command.containsKey("hello")) Document("msg", if (mongos) "isdbgrid" else "") else Document("ok", 1)
        }
        every { admin.aggregate(any<List<Bson>>()) } answers { iterable(operations()) }
    }

    private fun iterable(documents: List<Document>): AggregateIterable<Document> = mockk {
        every { into(any<MutableCollection<Document>>()) } answers {
            firstArg<MutableCollection<Document>>().apply { addAll(documents) }
        }
        every { first() } returns documents.firstOrNull()
    }

    private fun standing(vararg indexes: MongoQueryIndex) = indexes.map { Document("spec", spec(it)) }

    private fun spec(index: MongoQueryIndex) = Document(
        "v",
        2
    ).append("key", index.keyDocument()).append("name", index.name)
        .append("partialFilterExpression", index.partialFilter())

    private fun failure(code: Int, message: String = "refused") = MongoCommandException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(code)).append("errmsg", BsonString(message)),
        ServerAddress(),
    )

    /** A reply that fails with [failure]. */
    private fun failing(failure: Throwable): () -> Document = { throw failure }

    private fun manage(create: Boolean = true) =
        MongoQueryIndexManagement.manage(database, admin, Ddl.AUTO, name, listOf(index), create)

    private fun drop() = MongoQueryIndexManagement.dropUnplanned(database, admin, Ddl.AUTO, name, listOf(index))

    private companion object {
        const val BUILD_MS = 3_000L
        const val STOP_MS = 300L
    }

    @Test
    fun `through a mongos each planned index is asserted, built on a shard that lacks it, and never watched`() {
        mongos = true
        listed = standing(index)
        val sh1 = Document("numIndexesBefore", 2).append("numIndexesAfter", 2)
        created = {
            Document("raw", Document("sh1", sh1).append("sh2", Document("numIndexesBefore", 1).append("numIndexesAfter", 2)))
        }
        // Listed as standing, missing on a shard: built there, so missing before and created by this call.
        manage().assert().isEqualTo(
            QueryIndexReport(listOf(index.name), listOf(index.name), emptyList(), emptyList(), emptyList())
        )
        // Standing on every shard: nothing to answer.
        created = { Document("raw", Document("sh1", sh1).append("sh2", sh1)) }
        manage().assert().isEqualTo(QueryIndexReport.NONE)
        sent.count { it.containsKey("createIndexes") }.assert().isEqualTo(2)
        verify(exactly = 0) { admin.aggregate(any<List<Bson>>()) }
    }

    @Test
    fun `an index built by another between the listing and the build is neither missing nor waited for`() {
        created = {
            listed = standing(index)
            Document("numIndexesBefore", 2).append("numIndexesAfter", 2).append("note", "all indexes already exist")
        }
        manage().assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `a build interrupted by another's kill is answered as building, interrupted, and built when asked again`() {
        created = failing(failure(11601, "operation was interrupted"))
        manage().assert().isEqualTo(
            QueryIndexReport(
                emptyList(),
                listOf(index.name),
                emptyList(),
                listOf(QueryIndexBuild(index.name, null, MongoIndexBuild.INTERRUPTED_PHASE, null, null)),
                emptyList(),
            ),
        )
    }

    @Test
    fun `a refusal of an equivalent index names it in either wording, and any other failure fails the call`() {
        created = failing(failure(85, "Index already exists with a different name: ops_status"))
        assertThrownBy<IllegalStateException> { manage() }.hasMessageContaining("Drop ops_status")
        created = failing(failure(85, "An equivalent index already exists"))
        assertThrownBy<IllegalStateException> { manage() }.hasMessageContaining("Drop another index")
        created = failing(failure(2, "bad value"))
        assertThrownBy<MongoCommandException> { manage() }
        created = failing(UnsupportedOperationException("driver"))
        assertThrownBy<UnsupportedOperationException> { manage() }
    }

    @Test
    fun `a look at the build that fails is looked at again, and the build goes on`() {
        var looks = 0
        operations = {
            looks++
            if (looks == 1) throw MongoException("socket closed")
            // This build's own operation, past its lock: listed once the listing answers again.
            val tag = synchronized(sent) { sent.last { it.containsKey("createIndexes") }.getString("comment") }
            listOf(Document("command", Document("comment", tag)).append("opid", 7).append("waitingForLock", false))
        }
        listFailure = null
        created = {
            Thread.sleep(400)
            Document("numIndexesBefore", 1).append("numIndexesAfter", 2)
        }
        manage().created.assert().containsExactly(index.name)
        looks.assert().isGreaterThan(1)
    }

    @Test
    fun `a stop that lands while a build is watched leaves at once, the caller's interrupt kept`() {
        created = {
            Thread.sleep(BUILD_MS)
            Document("numIndexesBefore", 1).append("numIndexesAfter", 2)
        }
        var left: Throwable? = null
        val caller = Thread.ofPlatform().start {
            left = runCatching { manage() }.exceptionOrNull()
        }
        Thread.sleep(STOP_MS)
        val stopped = System.nanoTime()
        caller.interrupt()
        caller.join(BUILD_MS)
        // Out well before the build answers, by the interrupt: the poll did not swallow it.
        caller.isAlive.assert().isFalse()
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopped).assert().isLessThan(BUILD_MS - STOP_MS)
        left.assert().isInstanceOf(InterruptedException::class.java)
    }

    @Test
    fun `a drop given up behind a transaction answers none, one gone already counts, any other failure fails`() {
        listed = standing(index, old)
        every { collection.dropIndex(old.name) } throws MongoOperationTimeoutException("timed out")
        drop().assert().isEmpty()
        every { collection.dropIndex(old.name) } throws MongoExecutionTimeoutException(50, "operation exceeded time limit")
        drop().assert().isEmpty()
        every { collection.dropIndex(old.name) } throws failure(27, "index not found")
        drop().assert().containsExactly(old.name)
        every { collection.dropIndex(old.name) } throws failure(2, "bad value")
        assertThrownBy<MongoCommandException> { drop() }
    }

    @Test
    fun `a build's progress is answered where the user may see it, and without it where not`() {
        listed = listOf(Document("spec", spec(index)).append("indexBuildInfo", Document("opid", 5).append("phaseStr", "collection scan")))
        operations = { listOf(Document("progress", Document("done", 3).append("total", 9))) }
        manage(
            create = false
        ).building.assert().containsExactly(QueryIndexBuild(index.name, "opid 5", "collection scan", 3, 9))
        operations = { throw failure(13, "not authorized") }
        manage(
            create = false
        ).building.assert().containsExactly(QueryIndexBuild(index.name, "opid 5", "collection scan", null, null))
        operations = { throw failure(2, "bad value") }
        assertThrownBy<MongoCommandException> { manage(create = false) }
    }

    @Test
    fun `a collection not made yet holds no index, and any other listing failure fails`() {
        listFailure = failure(26, "ns does not exist")
        manage(create = false).missing.assert().containsExactly(index.name)
        listFailure = failure(13, "not authorized")
        assertThrownBy<MongoCommandException> { manage(create = false) }
    }

    @Test
    fun `standing-in matches per-key sort directions and rejects mismatched directions (#8864)`() {
        val planned = MongoQueryIndex.managed(
            "ctx",
            "order",
            "ix_status_time_desc",
            listOf("tenant_id", "state.status", "last_event_time", "_id"),
            descending = setOf("last_event_time", "_id"),
        )
        val sameSpecOtherName = planned.copy(name = "hand_made_desc")
        listed = standing(sameSpecOtherName)
        MongoQueryIndexManagement.manage(database, admin, Ddl.AUTO, name, listOf(planned), create = false).assert()
            .isEqualTo(QueryIndexReport.NONE)

        // Same keys all ascending does NOT stand in for a descending plan.
        val ascendingSameKeys = MongoQueryIndex(
            "ctx",
            "order",
            "hand_made_asc",
            listOf("tenant_id", "state.status", "last_event_time", "_id"),
        )
        listed = standing(ascendingSameKeys)
        MongoQueryIndexManagement.manage(database, admin, Ddl.AUTO, name, listOf(planned), create = false)
            .missing.assert().containsExactly(planned.name)

        // Same keys with a non-numeric key type (such as "hashed") does NOT stand in either.
        val hashed = Document("tenant_id", 1)
            .append("state.status", 1)
            .append("last_event_time", "hashed")
            .append("_id", -1)
        val hashedKey = Document("v", 2)
            .append("key", hashed)
            .append("name", "hand_made_hashed")
            .append("partialFilterExpression", planned.partialFilter())
        listed = listOf(Document("spec", hashedKey))
        MongoQueryIndexManagement.manage(database, admin, Ddl.AUTO, name, listOf(planned), create = false)
            .missing.assert().containsExactly(planned.name)
    }

    @Test
    fun `sharded index startup logs Ensuring and summarizes created vs already present indexes`() {
        val second = MongoQueryIndex.managed("ctx", "order", "ix_amount", listOf("tenant_id", "state.amount"))
        mongos = true
        listed = standing(index)
        val stoodReply = Document("raw", Document("sh1", Document("numIndexesBefore", 2).append("numIndexesAfter", 2)))
        val builtReply = Document("raw", Document("sh1", Document("numIndexesBefore", 2).append("numIndexesAfter", 3)))
        var call = 0
        created = { if (call++ == 0) stoodReply else builtReply }

        val messages = captureIndexLogs {
            MongoQueryIndexManagement.manage(database, admin, Ddl.AUTO, name, listOf(index, second), create = true)
                .created.assert().containsExactly(second.name)
        }

        messages.count { it.startsWith("Ensuring the query index ") }.assert().isEqualTo(2)
        messages.none { it.startsWith("Creating the query index ") }.assert().isTrue()
        messages.any {
            it == "Ensured query indexes of $name: created 1 ([${second.name}]), already present 1 ([${index.name}])."
        }.assert().isTrue()
    }

    @Test
    fun `replica set index build logs Creating and omits sharded summary`() {
        mongos = false
        listed = emptyList()
        created = { Document("numIndexesBefore", 1).append("numIndexesAfter", 2) }

        val messages = captureIndexLogs {
            manage().created.assert().containsExactly(index.name)
        }

        messages.any { it.startsWith("Creating the query index ") }.assert().isTrue()
        messages.none { it.startsWith("Ensuring the query index ") }.assert().isTrue()
        messages.none { it.startsWith("Ensured query indexes of ") }.assert().isTrue()
    }

    @Test
    fun `an index created by ensure stands in for an identical planned index on the first round (#10716)`() {
        val plannedOwner = MongoQueryIndex.managed("ctx", "order", "ix_owner", listOf("tenant_id", "owner_id", "_id"))
        val plannedSpace = MongoQueryIndex.managed("ctx", "order", "ix_space", listOf("tenant_id", "space_id", "_id"))
        val ownerIx = plannedOwner.copy(name = "owner_ix")
        val spaceIx = plannedSpace.copy(name = "space_ix")

        // Replica set: missing collection before ensure; ensure creates owner_ix and space_ix.
        mongos = false
        listFailure = failure(26, "ns does not exist")
        val report = MongoQueryIndexManagement.manage(
            database,
            admin,
            Ddl.AUTO,
            name,
            listOf(plannedOwner, plannedSpace, index),
        ) {
            listFailure = null
            listed = standing(ownerIx, spaceIx)
        }
        report.assert().isEqualTo(
            QueryIndexReport(listOf(index.name), listOf(index.name), emptyList(), emptyList(), emptyList()),
        )
        sentCreatedNames().assert().containsExactly(index.name)

        // When only scope-equivalent indexes are planned, zero createIndexes calls run on a replica set.
        sent.clear()
        listFailure = failure(26, "ns does not exist")
        val scopeOnly = MongoQueryIndexManagement.manage(
            database,
            admin,
            Ddl.AUTO,
            name,
            listOf(plannedOwner, plannedSpace),
        ) {
            listFailure = null
            listed = standing(ownerIx, spaceIx)
        }
        scopeOnly.assert().isEqualTo(QueryIndexReport.NONE)
        sentCreatedNames().assert().isEmpty()
    }

    @Test
    fun `on a sharded cluster an index created by ensure is asserted under its standing name (#10716)`() {
        val plannedOwner = MongoQueryIndex.managed("ctx", "order", "ix_owner", listOf("tenant_id", "owner_id", "_id"))
        val ownerIx = plannedOwner.copy(name = "owner_ix")
        mongos = true
        listFailure = failure(26, "ns does not exist")
        created = {
            Document("raw", Document("sh1", Document("numIndexesBefore", 3).append("numIndexesAfter", 3)))
        }
        val shardedReport = MongoQueryIndexManagement.manage(
            database,
            admin,
            Ddl.AUTO,
            name,
            listOf(plannedOwner),
        ) {
            listFailure = null
            listed = standing(ownerIx)
        }
        shardedReport.assert().isEqualTo(QueryIndexReport.NONE)
        sentCreatedNames().assert().containsExactly("owner_ix")
    }

    @Test
    fun `a concurrent build started during ensure holds back every remaining planned index (#10716)`() {
        val second = MongoQueryIndex.managed("ctx", "order", "ix_amount", listOf("tenant_id", "state.amount"))
        mongos = false
        listed = emptyList()
        val report = MongoQueryIndexManagement.manage(
            database,
            admin,
            Ddl.AUTO,
            name,
            listOf(index, second),
        ) {
            listed = listOf(
                Document("spec", spec(index))
                    .append("indexBuildInfo", Document("opid", 11).append("phaseStr", "collection scan")),
            )
        }
        sentCreatedNames().assert().isEmpty()
        report.created.assert().isEmpty()
        report.missing.assert().containsExactly(index.name, second.name)
        report.building.assert().containsExactly(
            QueryIndexBuild(index.name, "opid 11", "collection scan", null, null),
            QueryIndexBuild(second.name, "opid 11", null, null, null),
        )
    }

    private fun sentCreatedNames(): List<String> = sent.filter { it.containsKey("createIndexes") }
        .flatMap { it.getList("indexes", Document::class.java) }
        .map { it.getString("name") }

    private fun captureIndexLogs(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(MongoQueryIndexes::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        return try {
            block()
            appender.list.map { it.formattedMessage }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
