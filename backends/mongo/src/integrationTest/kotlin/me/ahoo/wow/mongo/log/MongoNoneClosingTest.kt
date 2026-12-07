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
import com.mongodb.client.model.Filters
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.ExecutionLease
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Under `ddl: none` a placeholder goes only into a log collection that exists with its unique keys (#8067). A block
 * names every collection the registry lists, one that does not exist included; its closing goes into the collection
 * the block was reserved for, which its append made sure of, never into the first the registry lists, whose insert
 * would create it with the `_id` index alone. The counter's list and the closing keep their shape.
 */
class MongoNoneClosingTest : MongoLogFixtures() {
    private val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)

    /** What closes the node's block: each caller of the closing. */
    enum class Closer { HAND_OFF, APPEND, GROUP, TAIL, OVERTAKEN }

    @ParameterizedTest
    @EnumSource(Closer::class)
    fun `a closing goes into the collection its block was reserved for, and creates none`(closer: Closer): Unit =
        runBlocking {
            val (context, node, other) = listed()
            val order = AggregateType(context, ORDER)
            node.append(stream("o-1", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // The block names item, order and zone, its own in the middle; its entry keeps its four fields.
            val blocks = database.getCollection(collection(context, "partition")).find(Filters.eq("_id", 0)).first()!!
                .getList(MongoSequencer.BLOCKS, Document::class.java)
            blocks.single().keys.assert().containsExactly("node", "from", "to", "collections")
            blocks.single().getList("collections", String::class.java).assert()
                .containsExactly(collection(context, ITEM), collection(context, ORDER), collection(context, ZONE))

            when (closer) {
                Closer.HAND_OFF -> node.handedOff(0)
                Closer.APPEND -> withContext(ExecutionLease.NOT_HELD) {
                    node.append(stream("o-2", 1, aggregate = order))
                }.assert().isInstanceOf(AppendOutcome.Committed::class.java)

                Closer.GROUP -> withContext(ExecutionLease.NOT_HELD) { node.appendAll(group(context, "o-2", "o-3")) }
                    .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

                Closer.TAIL -> {
                    // Another node's stream past the block: the node's tail closes its remainder at once.
                    other.append(stream("o-2", 1, aggregate = order))
                    withTimeout(TAIL_TIMEOUT_MS) { node.tail(0).take(2).toList() }.map { it.stream.ref.id }
                        .assert().containsExactly("o-1", "o-2")
                }

                Closer.OVERTAKEN -> {
                    other.append(stream("o-2", 1, aggregate = order))
                    node.appendedElsewhere(mapOf(0 to 1L)).assert().containsExactly(0)
                }
            }

            exists(collection(context, ITEM)).assert().describedAs("item's collection").isFalse()
            exists(collection(context, ZONE)).assert().describedAs("zone's collection").isFalse()
            val closing = database.getCollection(collection(context, ORDER))
                .find(Filters.eq(MongoEventLog.GAP, MongoEventLog.GAP_CLOSED)).toList().single()
            closing.keys.assert().containsExactly("_id", "partition", "sequence", "gap", "gap_node", "gap_to")
            listOf(closing.getLong("sequence"), closing.getLong(MongoEventLog.GAP_TO))
                .assert().containsExactly(2L, MongoEventLog.BLOCK)
        }

    @Test
    fun `a closing whose collection does not exist is left to the tail within an append, with a warning`() {
        val (placeholders, sequencer) = refusing()

        val warned = warnings { placeholders.close(closing(), AppendDeadline(APPEND_MILLIS)) }

        exists(nameOf(ITEM)).assert().describedAs("item's collection").isFalse()
        closingsIn(ORDER).assert().isEmpty()
        verify(exactly = 0) { sequencer.settle(any<MongoSequencer.Closing>()) }
        warned.single().assert()
            .contains("A placeholder may not go into the log collection ${nameOf(ITEM)} under ddl none")
            .contains("is left to the tail, which closes the block again after its grace")
            .contains("The collection ${nameOf(ITEM)} does not exist")
    }

    @Test
    fun `a closing whose collection does not exist moves past another missing one into one that exists`() {
        val (placeholders, sequencer) = refusing()
        val closing = closing()

        val warned = warnings { placeholders.close(closing, deadline = null) }

        exists(nameOf(ITEM)).assert().describedAs("item's collection").isFalse()
        exists(nameOf(BOX)).assert().describedAs("box's collection, listed before order").isFalse()
        closingsIn(ORDER).single().getLong(MongoEventLog.GAP_TO).assert().isEqualTo(MongoEventLog.BLOCK)
        verify(exactly = 1) { sequencer.settle(closing) }
        warned.single().assert()
            .contains("A placeholder may not go into the log collection ${nameOf(ITEM)} under ddl none")
            .contains("is sent to ${nameOf(ORDER)} instead")
            .contains("The collection ${nameOf(ITEM)} does not exist")
    }

    @Test
    fun `a refusal's warning is given again once its minute has passed, not within it`() {
        val (placeholders, _) = refusing()
        val within = warnings {
            placeholders.close(closing(), AppendDeadline(APPEND_MILLIS))
            placeholders.close(closing(), AppendDeadline(APPEND_MILLIS))
        }

        // The mark of that warning, as a minute and a second ago.
        @Suppress("UNCHECKED_CAST")
        val marks = MongoLogPlaceholders::class.java.getDeclaredField("refusedWarned")
            .apply { isAccessible = true }.get(placeholders) as MutableMap<String, TimeMark>
        marks.replaceAll { _, _ -> TimeSource.Monotonic.markNow() - 61.seconds }
        val after = warnings { placeholders.close(closing(), AppendDeadline(APPEND_MILLIS)) }

        within.size.assert().describedAs("warnings within the minute").isEqualTo(1)
        after.size.assert().describedAs("warnings once it has passed").isEqualTo(1)
    }

    @Test
    fun `a repair is named into the first collection the log knows that may take it`() {
        val (context, _, _) = listed()

        collectionsOf(context, Ddl.NONE).repairInto().assert().isEqualTo(collection(context, ORDER))
    }

    @Test
    fun `with no collection that may take it, a repair names none`() {
        val context = MongoLogFixture.newContext("closing")
        MongoLogFixture.log(1, context)
        recordUnmade(context)

        collectionsOf(context, Ddl.NONE).repairInto().assert()
            .isEqualTo("a log collection of $context that exists with its unique keys")
    }

    /**
     * A context whose registry lists item and zone, which do not exist, around order, made with its keys by [other], a
     * node under `ddl: auto`; and a node of it under `ddl: none`.
     */
    private fun listed(): Triple<String, MongoEventLog, MongoEventLog> {
        val context = MongoLogFixture.newContext("closing")
        val other = MongoLogFixture.log(1, context, listOf(ORDER))
        recordUnmade(context)
        val node = MongoEventLog(
            MongoLogFixture.client,
            MongoLogFixture.DATABASE,
            context,
            1,
            options = MongoEventLogOptions(ddl = Ddl.NONE),
        ).also { it.createSchema() }
        return Triple(context, node, other)
    }

    /** Records the collections of [aggregates], which do not exist, in [context]'s registry. */
    private fun recordUnmade(context: String, vararg aggregates: String = arrayOf(ITEM, ZONE)) {
        aggregates.forEach {
            database.getCollection(MongoEventLog.REGISTRY).insertOne(
                Document("_id", collection(context, it)).append("context", context).append("aggregate", it),
            )
        }
    }

    private fun exists(name: String): Boolean = name in database.listCollectionNames().toList()

    private fun collectionsOf(context: String, ddl: Ddl): MongoLogCollections {
        val database = MongoDatabases.of(MongoLogFixture.client, MongoLogFixture.DATABASE)
        return MongoLogCollections(
            MongoLogFixture.client,
            database,
            database.getCollection(MongoEventLog.REGISTRY),
            context,
            1,
            MongoNames.of("wow_log", context, "partition"),
            ddl,
            false,
            APPEND_MILLIS,
        )
    }

    /** The context of the placeholders' rows: box and item listed and missing, order made with its keys. */
    private val placeholdersContext = MongoLogFixture.newContext("closing-check")

    private fun nameOf(aggregate: String) = MongoNames.of("wow_log", placeholdersContext, aggregate)

    /** The placeholders of [placeholdersContext] under `ddl: none`, and the sequencer they report to. */
    private fun refusing(): Pair<MongoLogPlaceholders, MongoSequencer> {
        MongoLogFixture.log(1, placeholdersContext, listOf(ORDER))
        recordUnmade(placeholdersContext, BOX, ITEM)
        val sequencer = mockk<MongoSequencer>(relaxed = true).also { every { it.node } returns "this-node" }
        return MongoLogPlaceholders(sequencer, collectionsOf(placeholdersContext, Ddl.NONE)) to sequencer
    }

    /** A closing into item's collection, which does not exist: not one this process's appends made. */
    private fun closing() = MongoSequencer.Closing(0, 2, MongoEventLog.BLOCK, nameOf(ITEM))

    private fun closingsIn(aggregate: String): List<Document> = database.getCollection(nameOf(aggregate))
        .find(Filters.eq(MongoEventLog.GAP, MongoEventLog.GAP_CLOSED)).toList()

    /** What the log's category warns of item's collection while [block] runs. */
    private fun warnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            block()
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.filter { it.level == Level.WARN && nameOf(ITEM) in it.formattedMessage }
            .map { it.formattedMessage }
    }

    private companion object {
        const val ORDER = "order"
        const val BOX = "box"
        const val ITEM = "item"
        const val ZONE = "zone"
        const val APPEND_MILLIS = 5_000L
    }
}
