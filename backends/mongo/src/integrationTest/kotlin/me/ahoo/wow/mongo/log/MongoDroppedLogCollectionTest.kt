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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures
import me.ahoo.wow.mongo.MongoUniqueKeys
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A log collection dropped under a running log (#8171): MongoDB creates it again on the next write, and an append into
 * it must still stand on the version key and the request key, alone or in a group. Each row appends once, drops the
 * collection, then appends twice at one version (two requests) or one request twice, and holds the log's invariants:
 * one document a version, one a request. The control keeps the collection standing.
 */
class MongoDroppedLogCollectionTest : MongoLogFixtures() {
    private val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))

    @Test
    fun `two appends of one version after a drop store one stream`(): Unit = runBlocking {
        holdsOneVersion(dropped = true) { log.append(it) }
    }

    @Test
    fun `one request appended twice after a drop is stored once`(): Unit = runBlocking {
        holdsOneRequest(dropped = true) { log.append(it) }
    }

    @Test
    fun `two grouped appends of one version after a drop store one stream`(): Unit = runBlocking {
        holdsOneVersion(dropped = true) { log.appendAll(listOf(Append.of(it))).single() }
    }

    @Test
    fun `one request appended twice in groups after a drop is stored once`(): Unit = runBlocking {
        holdsOneRequest(dropped = true) { log.appendAll(listOf(Append.of(it))).single() }
    }

    @Test
    fun `a group of several streams after a drop is answered unwritable, writes nothing, and the next one commits`(): Unit =
        runBlocking {
            dropAfterFirstAppend(dropped = true)
            fun group(round: Int) = listOf("a", "b").map { Append.of(stream("group-$round-$it", 1)) }
            log.appendAll(group(1)).forEach { outcome ->
                outcome.assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
                (outcome as AppendOutcome.Unwritable).cause.message.assert().contains(MongoEventLog.VERSION_KEY)
            }
            documents(Filters.regex(MongoEventLog.AGGREGATE_ID, "^group-1-")).assert().isEqualTo(0L)
            log.appendAll(group(2)).forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        }

    @Test
    fun `a request voided after a drop is voided once`(): Unit = runBlocking {
        dropAfterFirstAppend(dropped = true)
        val ref = type.ref("tenant", "voided-${System.nanoTime()}")
        repeat(VOIDS) { runCatching { log.voidRequest(ref, "voided") } }
        documents(Filters.eq(MongoEventLog.REQUEST_ID, "voided")).assert().describedAs("voids of the request")
            .isEqualTo(1L)
    }

    @Test
    fun `a drop is logged once as an error naming the collection and the key, and again after the next drop`(): Unit =
        runBlocking {
            val logger = LoggerFactory.getLogger(MongoUniqueKeys::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                repeat(2) { drop ->
                    dropAfterFirstAppend(dropped = true)
                    repeat(ATTEMPTS) { runCatching { log.append(stream("logged-$drop-$it", 1)) } }
                }
            } finally {
                logger.detachAppender(appender)
            }
            appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }
                .filter { collection(context, type.name) in it && MongoEventLog.VERSION_KEY in it }
                .assert().hasSize(2)
        }

    @Test
    fun `under ddl none and validate an append after a drop is refused, naming the version key, until the keys are made`(): Unit =
        runBlocking {
            for (ddl in listOf(Ddl.NONE, Ddl.VALIDATE)) {
                val database = MongoNoneFixtures.newDatabase()
                val context = MongoLogFixture.newContext("dropped")
                MongoNoneFixtures.log(database, context, Ddl.AUTO, listOf(MongoNoneFixtures.ORDER))
                val log = MongoNoneFixtures.log(database, context, ddl)
                val order = AggregateType(context, MongoNoneFixtures.ORDER)
                log.append(MongoNoneFixtures.stream(order.ref("t", "a"))).assert()
                    .isInstanceOf(AppendOutcome.Committed::class.java)
                val collection = MongoLogFixture.client.getDatabase(database)
                    .getCollection(MongoNoneFixtures.logName(context))
                collection.drop()
                repeat(ATTEMPTS) {
                    runCatching { log.append(MongoNoneFixtures.stream(order.ref("t", "b"))) }.exceptionOrNull()
                        .assert().describedAs("$ddl").isInstanceOf(IllegalStateException::class.java)
                        .hasMessageContaining(MongoNoneFixtures.logName(context))
                        .hasMessageMatching("(?s).*(${MongoEventLog.VERSION_KEY}|${MongoEventLog.REQUEST_KEY}).*")
                }
                collection.countDocuments(Filters.exists(MongoEventLog.VERSION)).assert().isEqualTo(0L)
                // An operator makes the keys as the refusal lists them: the next append goes on, without a restart.
                makeKeys(collection)
                log.append(MongoNoneFixtures.stream(order.ref("t", "b"))).assert().describedAs("$ddl")
                    .isInstanceOf(AppendOutcome.Committed::class.java)
            }
        }

    @Test
    fun `a collection made again after a drop takes the request key before the version key its streams name`(): Unit =
        runBlocking {
            val created = CopyOnWriteArrayList<String>()
            val listening = MongoClients.create(
                MongoClientSettings.builder().applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                    .addCommandListener(object : CommandListener {
                        override fun commandStarted(event: CommandStartedEvent) {
                            if (event.commandName != "createIndexes") return
                            event.command.getArray("indexes").forEach {
                                created += it.asDocument().getString("name").value
                            }
                        }
                    }).build(),
            )
            listening.use { client ->
                val context = MongoLogFixture.newContext("order")
                val log = MongoEventLog(
                    client,
                    MongoLogFixture.DATABASE,
                    context,
                    PARTITIONS
                ).also { it.createSchema() }
                log.append(stream("a", 1, aggregate = AggregateType(context, type.name)))
                client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, type.name)).drop()
                created.clear()
                repeat(ATTEMPTS) {
                    runCatching { log.append(stream("b-$it", 1, aggregate = AggregateType(context, type.name))) }
                }
                // A stream's write that finds the version key finds the request key beside it, as another node's may
                // while this one makes them.
                created.filter { it in setOf(MongoEventLog.VERSION_KEY, MongoEventLog.REQUEST_KEY) }.assert()
                    .containsExactly(MongoEventLog.REQUEST_KEY, MongoEventLog.VERSION_KEY)
            }
        }

    @Test
    fun `control - with the collection standing one version and one request are stored once`(): Unit = runBlocking {
        holdsOneVersion(dropped = false) { log.append(it) }
        holdsOneRequest(dropped = false) { log.append(it) }
    }

    private suspend fun holdsOneVersion(dropped: Boolean, append: suspend (EventStreamRecord) -> AppendOutcome) {
        val id = "version-$dropped-${System.nanoTime()}"
        dropAfterFirstAppend(dropped)
        // Three requests at one version: one commits, the others conflict, or are refused while the key is missing.
        val outcomes = List(ATTEMPTS) { runCatching { append(stream(id, 1)) } }
        holds(dropped, outcomes, Filters.eq(MongoEventLog.AGGREGATE_ID, id))
    }

    private suspend fun holdsOneRequest(dropped: Boolean, append: suspend (EventStreamRecord) -> AppendOutcome) {
        val id = "request-$dropped-${System.nanoTime()}"
        dropAfterFirstAppend(dropped)
        val stream = stream(id, 1)
        val outcomes = List(ATTEMPTS) { runCatching { append(stream) } }
        holds(dropped, outcomes, Filters.eq(MongoEventLog.REQUEST_ID, stream.requestId))
    }

    /**
     * One of [outcomes] committed and [filter] finds one stream; after a drop, the first was refused, naming the key the
     * collection lost: thrown alone, [AppendOutcome.Unwritable] in a group.
     */
    private fun holds(dropped: Boolean, outcomes: List<Result<AppendOutcome>>, filter: Bson) {
        if (dropped) {
            val first = outcomes.first()
            val refusal = first.exceptionOrNull() ?: (first.getOrNull() as? AppendOutcome.Unwritable)?.cause
            refusal.assert().describedAs("the first append after the drop")
                .isInstanceOf(IllegalStateException::class.java).hasMessageContaining(MongoEventLog.VERSION_KEY)
        }
        outcomes.count { it.getOrNull() is AppendOutcome.Committed }.assert().describedAs("commits").isEqualTo(1)
        documents(filter).assert().describedAs("streams stored").isEqualTo(1L)
    }

    /** Makes the log collection's two keys by hand, as the refusal under `none` or `validate` lists them. */
    private fun makeKeys(collection: com.mongodb.client.MongoCollection<org.bson.Document>) {
        collection.createIndex(
            Indexes.ascending(
                MongoEventLog.PARTITION,
                MongoEventLog.TENANT_ID,
                MongoEventLog.REQUEST_ID,
            ),
            IndexOptions().unique(true).name(MongoEventLog.REQUEST_KEY)
                .partialFilterExpression(Filters.exists(MongoEventLog.REQUEST_ID)),
        )
        collection.createIndex(
            Indexes.ascending(
                MongoEventLog.PARTITION,
                MongoEventLog.AGGREGATE_ID,
                MongoEventLog.TENANT_ID,
                MongoEventLog.VERSION,
            ),
            IndexOptions().unique(true).name(MongoEventLog.VERSION_KEY)
                .partialFilterExpression(Filters.exists(MongoEventLog.VERSION)),
        )
    }

    /** One append makes sure of the collection in this log; [dropped] then drops it, as an operator would. */
    private suspend fun dropAfterFirstAppend(dropped: Boolean) {
        log.append(stream("before-${System.nanoTime()}", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        if (dropped) logCollection().drop()
    }

    private fun documents(filter: Bson): Long = logCollection().countDocuments(filter)

    private fun logCollection() =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, type.name))

    private companion object {
        const val PARTITIONS = 1
        const val VOIDS = 3
        const val ATTEMPTS = 3
    }
}
