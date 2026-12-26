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
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * What [MongoLogPlaceholders] takes as settled (#6745), against a real collection and a sequencer it reports to: its
 * own write acknowledged by a majority, or what a majority read finds after a duplicate key; nothing a read that fails
 * could not confirm.
 */
class MongoLogPlaceholdersTest {
    private val context = MongoLogFixture.newContext("placeholders")
    private val sequencer = mockk<MongoSequencer>(relaxed = true).also { every { it.node } returns "this-node" }

    /** The placeholders of [context]'s log over [client], and its `order` collection. */
    private fun placeholdersOn(
        client: MongoClient = MongoLogFixture.client
    ): Pair<MongoLogPlaceholders, AggregateCollection> {
        val collections = collectionsOn(client)
        // Cart's collection too, which a placeholder order refuses for want of a grant may go into (#7598).
        collections.of(CART)
        return MongoLogPlaceholders(sequencer, collections) to collections.of(ORDER)
    }

    /** The collections of [context]'s log over [client]. */
    private fun collectionsOn(client: MongoClient): MongoLogCollections {
        // The log's schema first, as a log makes it: the registry's format claimed before a collection registers.
        MongoLogFixture.log(1, context)
        val database = MongoDatabases.of(client, MongoLogFixture.DATABASE)
        return MongoLogCollections(
            client,
            database,
            database.getCollection(MongoEventLog.REGISTRY),
            context,
            1,
            countersCollection(context),
            Ddl.AUTO,
            false,
            APPEND_MILLIS,
        )
    }

    /**
     * A client whose placeholder inserts, one or many, are refused for want of a grant at the tries [refused] counts
     * from one, the first by default, as order's would be, or every one when [everywhere], with the documents of each
     * insert tried in [inserts], and [find] run before each read of a log collection.
     */
    private fun ungranted(
        inserts: MutableList<List<Document>>,
        everywhere: Boolean = false,
        refused: Set<Int> = setOf(1),
        find: (Bson) -> Unit = {},
    ): MongoClient = faulty(
        find = find,
        insert = { document, write ->
            inserts += listOf(document)
            if (everywhere || inserts.size in refused) throw unauthorized()
            write()
        },
        many = { documents, write ->
            inserts += documents
            if (everywhere || inserts.size in refused) throw unauthorized()
            write(documents)
        },
    )

    private fun unauthorized() = MongoCommandException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(UNAUTHORIZED))
            .append("errmsg", BsonString("not authorized on wow to execute command { insert: ... }")),
        ServerAddress(),
    )

    /** A mark past any append's timeout: a stream's append that left its sequence unfilled then is long over. */
    private val longAgo get() = TimeSource.Monotonic.markNow() - 1.minutes

    /** The documents at [sequence] of partition 0 in cart's collection. */
    private fun inCart(sequence: Long): List<Document> =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoNames.of("wow_log", context, CART))
            .find(Document("_id", MongoEventLog.positionId(0, sequence))).toList()

    @Test
    fun `a placeholder refused for want of a grant whose stream surely did not land goes into another collection`() {
        val inserts = ArrayList<List<Document>>()
        placeholdersOn()
        val (placeholders, collection) = placeholdersOn(ungranted(inserts))

        placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_FAILED, deadline = null, since = longAgo)

        inCart(SEQUENCE).map { it.getString("gap") }.assert().containsExactly(MongoEventLog.GAP_FAILED)
        verify(exactly = 1) { sequencer.settle(0, SEQUENCE) }
    }

    @Test
    fun `a placeholder refused for want of a grant whose stream's write is unknown moves once no attempt can apply`() {
        // A timed-out or cut insert, or one a retry's refusal answered (#8079): while an attempt may still apply, the
        // stream may land in order's collection, and a placeholder elsewhere would let the tails pass it unread; once
        // the append's timeout has passed and the position is empty, none can, and it moves. Main kept it there,
        // until the grant came back.
        val inserts = ArrayList<List<Document>>()
        val finds = ArrayList<Bson>()
        placeholdersOn()
        val (placeholders, collection) =
            placeholdersOn(ungranted(inserts, refused = setOf(1, 2), find = { finds += it }))
        val young = TimeSource.Monotonic.markNow() - (APPEND_MILLIS - 1_000).milliseconds

        placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_UNKNOWN, deadline = null, since = young)

        finds.assert().describedAs("reads of the log while an attempt may apply").isEmpty()
        inCart(SEQUENCE).assert().isEmpty()
        verify(exactly = 0) { sequencer.settle(0, SEQUENCE) }
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE, collection.name, MongoEventLog.GAP_UNKNOWN) }

        placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_UNKNOWN, deadline = null, since = longAgo)

        finds.assert().describedAs("reads of the log once none can").hasSize(1)
        inCart(SEQUENCE).map { it.getString("gap") }.assert().containsExactly(MongoEventLog.GAP_UNKNOWN)
        verify(exactly = 1) { sequencer.settle(0, SEQUENCE) }
    }

    @Test
    fun `a group's placeholders refused for want of a grant within its append all wait for the tail`() {
        val inserts = ArrayList<List<Document>>()
        placeholdersOn()
        val (placeholders, collection) = placeholdersOn(ungranted(inserts))

        placeholders.fillAll(
            collection,
            listOf(SEQUENCE, SEQUENCE + 1).map { MongoLogPlaceholders.Gap(0, it, MongoEventLog.GAP_UNKNOWN) },
            deadline = null,
        )

        inserts.size.assert().describedAs("placeholder inserts tried").isEqualTo(1)
        listOf(SEQUENCE, SEQUENCE + 1).forEach { sequence ->
            verify(exactly = 1) { sequencer.unfilled(0, sequence, collection.name, MongoEventLog.GAP_UNKNOWN) }
        }
    }

    @Test
    fun `placeholders no collection takes are left to the tail, with one warning a minute for the collection and kind`() {
        val inserts = ArrayList<List<Document>>()
        placeholdersOn()
        val (placeholders, collection) = placeholdersOn(ungranted(inserts, everywhere = true))

        val warned = warningsOf(collection) {
            placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_FAILED, deadline = null, since = longAgo)
            placeholders.close(closing, deadline = null)
        }

        inCart(SEQUENCE).assert().isEmpty()
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE, collection.name, MongoEventLog.GAP_FAILED) }
        verify(exactly = 0) { sequencer.settle(any<MongoSequencer.Closing>()) }
        // The placeholder's refusal warns; the closing's, of the same kind in that collection within the minute, not.
        warned.map { it.formattedMessage }.single().assert().contains("no other log collection took")
    }

    @Test
    fun `a collection whose keys cannot be checked takes no placeholder`() {
        val collections = spyk(collectionsOn(MongoLogFixture.client))
        every { collections.sealRefusal(any()) } throws MongoException("listIndexes failed")

        collections.mayInsert(MongoNames.of("wow_log", context, CART)).assert().isFalse()
    }

    @Test
    fun `a group's placeholders refused for want of a grant are all left to the tail, whose fill moves those it may`() {
        val inserts = ArrayList<List<Document>>()
        placeholdersOn()
        val (placeholders, collection) = placeholdersOn(ungranted(inserts))
        val gaps = listOf(
            MongoLogPlaceholders.Gap(0, SEQUENCE, MongoEventLog.GAP_FAILED),
            MongoLogPlaceholders.Gap(0, SEQUENCE + 1, MongoEventLog.GAP_UNKNOWN),
            MongoLogPlaceholders.Gap(0, SEQUENCE + 2, MongoEventLog.GAP_FAILED),
        )

        placeholders.fillAll(collection, gaps, deadline = null)

        inserts.size.assert().describedAs("placeholder inserts tried").isEqualTo(1)
        gaps.forEach { gap ->
            inCart(gap.sequence).assert().isEmpty()
            verify(exactly = 1) { sequencer.unfilled(0, gap.sequence, collection.name, gap.reason) }
        }
    }

    @Test
    fun `a placeholder refused for want of a grant while its stream's append may still apply waits for the tail there`() {
        // An attempt of the stream's insert may still be queued on the server within the append's timeout: a second
        // short of it, or with no mark of when the append left it, the placeholder stays, unread, whether the stream's
        // insert was refused or its outcome unknown (#8079).
        val inserts = ArrayList<List<Document>>()
        val finds = ArrayList<Bson>()
        placeholdersOn()
        val (placeholders, collection) =
            placeholdersOn(ungranted(inserts, refused = setOf(1, 2, 3), find = { finds += it }))
        val young = TimeSource.Monotonic.markNow() - (APPEND_MILLIS - 1_000).milliseconds

        val warned = warningsOf(collection) {
            placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_FAILED, deadline = null, since = young)
            placeholders.fill(collection, 0, SEQUENCE + 1, MongoEventLog.GAP_FAILED, deadline = null)
            placeholders.fill(collection, 0, SEQUENCE + 2, MongoEventLog.GAP_UNKNOWN, deadline = null)
        }

        inserts.size.assert().describedAs("placeholder inserts tried").isEqualTo(3)
        finds.assert().describedAs("reads of the log").isEmpty()
        listOf(SEQUENCE, SEQUENCE + 1).forEach { sequence ->
            inCart(sequence).assert().isEmpty()
            verify(exactly = 1) { sequencer.unfilled(0, sequence, collection.name, MongoEventLog.GAP_FAILED) }
        }
        inCart(SEQUENCE + 2).assert().isEmpty()
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE + 2, collection.name, MongoEventLog.GAP_UNKNOWN) }
        // The wait that lasts until the append's timeout warns once.
        warned.map { it.formattedMessage }.single().assert().contains("may still be applying an attempt")
    }

    @Test
    fun `a placeholder refused for want of a grant whose position cannot be read waits for the tail there`() {
        // Whatever its stream's outcome, refused or unknown: the read decides, and a read that fails moves nothing.
        listOf(MongoEventLog.GAP_FAILED, MongoEventLog.GAP_UNKNOWN).forEachIndexed { at, reason ->
            val sequence = SEQUENCE + at
            val inserts = ArrayList<List<Document>>()
            placeholdersOn()
            val (placeholders, collection) = placeholdersOn(
                ungranted(inserts, find = { throw MongoException("read failed") }),
            )

            val warned = warningsOf(collection) {
                placeholders.fill(collection, 0, sequence, reason, deadline = null, since = longAgo)
            }

            inserts.size.assert().describedAs("placeholder inserts tried").isEqualTo(1)
            inCart(sequence).assert().describedAs(reason).isEmpty()
            verify(exactly = 1) { sequencer.unfilled(0, sequence, collection.name, reason) }
            warned.map { it.formattedMessage }.single().assert().describedAs(reason)
                .contains("the read of the collection at it failed")
        }
    }

    @Test
    fun `a placeholder refused for want of a grant at a position its collection holds waits for the tail there`() {
        // A retried insert whose first attempt was applied answers with the retry's refusal: the stream is there.
        val inserts = ArrayList<List<Document>>()
        val (_, granted) = placeholdersOn()
        granted.log.insertOne(
            Document("_id", MongoEventLog.positionId(0, SEQUENCE)).append("partition", 0).append("sequence", SEQUENCE)
                .append("version", 1),
        )
        val (placeholders, collection) = placeholdersOn(ungranted(inserts))

        val warned = warningsOf(collection) {
            placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_FAILED, deadline = null, since = longAgo)
        }

        inserts.size.assert().describedAs("placeholder inserts tried").isEqualTo(1)
        inCart(SEQUENCE).assert().isEmpty()
        verify(exactly = 0) { sequencer.settle(0, SEQUENCE) }
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE, collection.name, MongoEventLog.GAP_FAILED) }
        warned.map { it.formattedMessage }.single().assert().contains("the collection holds a document at it")
    }

    @Test
    fun `placeholders and a closing refused for want of a grant within an append are left to the tail`() {
        // An append's round trips stay as they are: the tail writes them again after its grace, elsewhere then.
        val inserts = ArrayList<List<Document>>()
        val finds = ArrayList<Bson>()
        placeholdersOn()
        val (placeholders, collection) =
            placeholdersOn(ungranted(inserts, refused = setOf(1, 2, 3), find = { finds += it }))
        val deadline = AppendDeadline(APPEND_MILLIS)

        val warned = warningsOf(collection) {
            placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_FAILED, deadline)
            placeholders.fillAll(
                collection,
                listOf(MongoLogPlaceholders.Gap(0, SEQUENCE + 1, MongoEventLog.GAP_FAILED)),
                deadline,
            )
            placeholders.close(closing, deadline)
        }

        inserts.size.assert().describedAs("placeholder inserts tried").isEqualTo(3)
        finds.assert().describedAs("reads of the log").isEmpty()
        listOf(closing.from, SEQUENCE, SEQUENCE + 1).forEach { inCart(it).assert().isEmpty() }
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE, collection.name, MongoEventLog.GAP_FAILED) }
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE + 1, collection.name, MongoEventLog.GAP_FAILED) }
        verify(exactly = 0) { sequencer.settle(any<MongoSequencer.Closing>()) }
        warned.map { it.formattedMessage }.single().assert().contains("is left to the tail, which writes it again")
    }

    @Test
    fun `refusals of different kinds in one collection each warn within the minute`() {
        val inserts = ArrayList<List<Document>>()
        placeholdersOn()
        // The placeholder's first insert, its fill's in order, and the seal's are refused; its fill's in cart is not. An
        // unknown write's moves as a refused one's does, once no attempt can apply and its position is empty (#8079).
        val (placeholders, collection) = placeholdersOn(ungranted(inserts, refused = setOf(1, 2, 4)))
        val block = MongoSequencer.OpenBlock("another", 2, MongoEventLog.BLOCK, listOf(collection.name))

        val warned = warningsOf(collection) {
            placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_UNKNOWN, deadline = null)
            placeholders.fill(collection, 0, SEQUENCE + 1, MongoEventLog.GAP_UNKNOWN, deadline = null, since = longAgo)
            placeholders.seal(0, block)
        }

        inCart(SEQUENCE + 1).size.assert().isEqualTo(1)
        verify(exactly = 0) { sequencer.remove(0, block) }
        warned.map { it.formattedMessage }.assert().satisfiesExactly(
            { it.assert().contains("while a stream may still land there: its stream's append may still be applying") },
            { it.assert().contains("is sent to ${MongoNames.of("wow_log", context, CART)} instead") },
            { it.assert().contains("the seal of partition 0") },
        )
    }

    private fun placeholder(sequence: Long, reason: String = MongoEventLog.GAP_SEALED) =
        Document("_id", MongoEventLog.positionId(0, sequence)).append("partition", 0).append("sequence", sequence)
            .append("gap", reason).append("gap_node", "another")

    private val closing = MongoSequencer.Closing(0, 2, MongoEventLog.BLOCK, MongoNames.of("wow_log", context, ORDER))

    @Test
    fun `a closing that meets a seal holding its whole range is settled`() {
        val (placeholders, collection) = placeholdersOn()
        collection.log.insertMany((2L..MongoEventLog.BLOCK).map { placeholder(it) })

        placeholders.close(closing, deadline = null)

        verify(exactly = 1) { sequencer.settle(closing) }
    }

    @Test
    fun `a closing that meets its own earlier range is settled`() {
        val (placeholders, collection) = placeholdersOn()
        collection.log.insertOne(
            placeholder(2, MongoEventLog.GAP_CLOSED).append(MongoEventLog.GAP_TO, MongoEventLog.BLOCK)
        )

        placeholders.close(closing, deadline = null)

        verify(exactly = 1) { sequencer.settle(closing) }
    }

    @Test
    fun `a closing that meets part of its range held is not settled`() {
        val (placeholders, collection) = placeholdersOn()
        collection.log.insertMany((2L..PART).map { placeholder(it) })

        placeholders.close(closing, deadline = null)

        verify(exactly = 0) { sequencer.settle(any<MongoSequencer.Closing>()) }
        verify(exactly = 1) { sequencer.abandon(0, closing.from) }
    }

    @Test
    fun `a closing moved elsewhere passes over a partly held candidate without abandoning the block`() {
        val collections = collectionsOn(MongoLogFixture.client)
        val cart = collections.of(CART)
        val item = collections.of("item")
        val order = collections.of(ORDER)
        // Candidate 1 (cart) holds part of the closing's range; candidate 2 (item) is empty and takes the closing.
        cart.log.insertMany((2L..PART).map { placeholder(it) })

        val inserts = ArrayList<List<Document>>()
        val faultyCollections = collectionsOn(ungranted(inserts, refused = setOf(1)))
        val placeholders = MongoLogPlaceholders(sequencer, faultyCollections)
        val logged = warningsOf(order) {
            placeholders.close(closing, deadline = null)
        }

        verify(exactly = 0) { sequencer.abandon(any(), any()) }
        verify(exactly = 1) { sequencer.settle(closing) }
        item.log.find(Document("_id", MongoEventLog.positionId(0, closing.from)))
            .map { it.getString("gap") }.toList().assert().containsExactly(MongoEventLog.GAP_CLOSED)
        logged.single().formattedMessage.assert().contains("is sent to ${item.name} instead")
    }

    @Test
    fun `a seal refused for want of a grant on one collection keeps the block listed until granted`() {
        val inserts = ArrayList<List<Document>>()
        val (placeholders, order) = placeholdersOn(ungranted(inserts, refused = setOf(2)))
        val cartName = MongoNames.of("wow_log", context, CART)
        val block = MongoSequencer.OpenBlock("paused", 1L, 4L, listOf(order.name, cartName))

        placeholders.seal(0, block)

        verify(exactly = 0) { sequencer.remove(any(), any()) }
        // Once the grant is given, a subsequent seal covers both collections and removes the block.
        placeholdersOn().first.seal(0, block)
        verify(exactly = 1) { sequencer.remove(0, block) }
    }

    @Test
    fun `a closing whose confirming read fails is not settled`() {
        placeholdersOn().second.log.insertMany((2L..MongoEventLog.BLOCK).map { placeholder(it) })
        val (placeholders, _) = placeholdersOn(
            faulty(
                find = { filter ->
                    if ("\$gte" in filter.toBsonDocument().toJson()) {
                        throw MongoException(
                            "read failed"
                        )
                    }
                }
            ),
        )

        placeholders.close(closing, deadline = null)

        verify(exactly = 0) { sequencer.settle(any<MongoSequencer.Closing>()) }
        verify(exactly = 0) { sequencer.abandon(any(), any()) }
    }

    @Test
    fun `a placeholder whose confirming read fails is left to the tail`() {
        placeholdersOn().second.log.insertOne(placeholder(SEQUENCE))
        val (placeholders, collection) = placeholdersOn(
            faulty(
                find = { filter -> if ("\$in" in filter.toBsonDocument().toJson()) throw MongoException("read failed") }
            ),
        )

        placeholders.fill(collection, 0, SEQUENCE, MongoEventLog.GAP_UNKNOWN, deadline = null)

        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE, collection.name, MongoEventLog.GAP_UNKNOWN) }
        verify(exactly = 0) { sequencer.settle(0, SEQUENCE) }
    }

    @Test
    fun `a seal the store refuses for another reason than a taken position is thrown`() {
        val refused = MongoBulkWriteException(
            BulkWriteResult.acknowledged(0, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(DOCUMENT_VALIDATION_FAILURE, "Document failed validation", BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        val (placeholders, _) = placeholdersOn(faulty(many = { _, _ -> throw refused }))
        val block = MongoSequencer.OpenBlock(
            "another",
            2,
            MongoEventLog.BLOCK,
            listOf(MongoNames.of("wow_log", context, ORDER))
        )

        assertThrownBy<MongoBulkWriteException> { placeholders.seal(0, block) }

        verify(exactly = 0) { sequencer.remove(any(), any()) }
    }

    @Test
    fun `a placeholder that fails with what is not MongoDB's is warned of, one MongoDB or a closed client fails is not`() {
        val defect = IllegalStateException("a defect")
        var failure: RuntimeException? = null
        val (placeholders, collection) = placeholdersOn(
            faulty(insert = { _, write -> failure?.let { throw it } ?: write() }),
        )
        val failures = listOf(defect, MongoException("write failed"), IllegalStateException(CLIENT_CLOSED))

        val logged = warningsOf(collection) {
            failures.forEachIndexed { at, failing ->
                failure = failing
                placeholders.fill(collection, 0, SEQUENCE + at, MongoEventLog.GAP_UNKNOWN, deadline = null)
            }
        }

        // Each is left to the tail, which fills it again; only the defect is warned of, with its exception.
        failures.indices.forEach { at ->
            verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE + at, collection.name, MongoEventLog.GAP_UNKNOWN) }
        }
        verify(exactly = 0) { sequencer.settle(any<Int>(), any<Long>()) }
        val warning = logged.single()
        warning.formattedMessage.assert()
            .startsWith("The placeholder at partition 0, sequence $SEQUENCE in ${collection.name} failed")
        warning.throwableProxy.message.assert().isEqualTo(defect.message)
    }

    @Test
    fun `placeholders, and the majority read after a duplicate, that fail with what is not MongoDB's are warned of`() {
        placeholdersOn().second.log.insertOne(placeholder(SEQUENCE))
        val defect = IllegalStateException("a defect")
        var failingInsert: RuntimeException? = null
        var failingRead: RuntimeException? = null
        val (placeholders, collection) = placeholdersOn(
            faulty(
                many = { documents, insert -> failingInsert?.let { throw it } ?: insert(documents) },
                find = { filter -> if ("\$in" in filter.toBsonDocument().toJson()) failingRead?.let { throw it } },
            ),
        )
        fun gaps(vararg sequences: Long) = sequences.map { MongoLogPlaceholders.Gap(0, it, MongoEventLog.GAP_UNKNOWN) }

        val logged = warningsOf(collection) {
            failingInsert = defect
            placeholders.fillAll(collection, gaps(SEQUENCE, SEQUENCE + 1), deadline = null)
            // The second lands; the first meets the placeholder already there, which the read cannot confirm.
            failingInsert = null
            failingRead = defect
            placeholders.fillAll(collection, gaps(SEQUENCE, SEQUENCE + 2), deadline = null)
            // MongoDB's own failure of that read is not warned of.
            failingRead = MongoException("read failed")
            placeholders.fillAll(collection, gaps(SEQUENCE, SEQUENCE + 3), deadline = null)
        }

        verify(exactly = 3) { sequencer.unfilled(0, SEQUENCE, collection.name, MongoEventLog.GAP_UNKNOWN) }
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE + 1, collection.name, MongoEventLog.GAP_UNKNOWN) }
        verify(exactly = 1) { sequencer.settle(0, SEQUENCE + 2) }
        verify(exactly = 1) { sequencer.settle(0, SEQUENCE + 3) }
        logged.map { it.formattedMessage.substringBefore(" failed") }.assert().containsExactly(
            "The placeholders at partition 0, sequences $SEQUENCE, ${SEQUENCE + 1} in ${collection.name}",
            "The majority read of partition 0, sequence $SEQUENCE in ${collection.name}",
        )
        logged.map { it.throwableProxy.message }.assert().containsOnly(defect.message)
    }

    /** The lines [block] logs at WARN in the log's category that name [collection]. */
    private fun warningsOf(collection: AggregateCollection, block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            block()
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.filter { it.level == Level.WARN && collection.name in it.formattedMessage }
    }

    private companion object {
        /** The message of the driver's `IllegalStateException` on a call to a closed client. */
        const val CLIENT_CLOSED = "state should be: open"
        const val ORDER = "order"
        const val CART = "cart"
        const val UNAUTHORIZED = 13
        const val APPEND_MILLIS = 5_000L
        const val PART = 100L
        const val SEQUENCE = 7L
        const val DOCUMENT_VALIDATION_FAILURE = 121
    }
}
