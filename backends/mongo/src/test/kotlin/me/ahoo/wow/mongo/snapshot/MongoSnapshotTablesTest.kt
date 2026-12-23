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

package me.ahoo.wow.mongo.snapshot

import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.FORMAT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.OWNER_INDEX
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.TABLES
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * The registry of the snapshot collections (#7867): a record is read as it is stored, by every call that reads it,
 * and a record without a field this version writes, or holding another type, is refused, naming the record and the
 * field; the check of a collection or index missing under its record marks only the record it read, and one that a
 * mark cannot land on fails instead of marking again.
 */
class MongoSnapshotTablesTest {
    private val tables = mockk<MongoCollection<Document>>()
    private var updates = 0

    init {
        every {
            tables.findOneAndUpdate(any<Bson>(), any<Bson>(), any<FindOneAndUpdateOptions>())
        } answers {
            // The gate: a check that marks a record again after a miss would go on without end.
            if (++updates > MAX_UPDATES) {
                throw AssertionError("The record was marked $updates times.")
            }
            null
        }
    }

    /** The registry of a store that validates its structures, its record read as [records] say in turn. */
    private fun snapshotTables(vararg records: Document?, indexes: List<List<String>> = listOf(emptyList())) =
        MongoSnapshotTables(database(records.toList(), indexes), Ddl.VALIDATE, STORE)

    private fun database(records: List<Document?>, indexes: List<List<String>> = listOf(emptyList())): MongoDatabase {
        val formats = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns found(listOf(Document("_id", TABLES).append("version", FORMAT)))
        }
        every { tables.find(any<Bson>()) } returns found(records)
        val collection = mockk<MongoCollection<Document>> {
            every { listIndexes() } returnsMany indexes.map(::listed)
        }
        return mockk {
            every { withTimeout(any(), any()) } returns mockk {
                every { getCollection(MongoFormat.COLLECTION) } returns formats
            }
            every { getCollection(TABLES) } returns tables
            every { getCollection(STRUCTURE) } returns collection
        }
    }

    private fun found(records: List<Document?>): FindIterable<Document> = mockk {
        every { first() } returnsMany records
    }

    private fun listed(names: List<String>): ListIndexesIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val each = names.map { Document("name", it) }.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { each.hasNext() }
                every { next() } answers { each.next() }
            }
        }
        return mockk {
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }

    /** A record as this version's claim writes it, at [generation], and [removed] as a mark writes it. */
    private fun record(generation: Int = 1, removed: Boolean = false) = Document("_id", STRUCTURE)
        .append("revision", 1).append("rebuilding", false).append("backfilled", true)
        .append("fill", WireNames.of(SnapshotFill.SUBSCRIPTION)).append("generation", generation)
        .append("removed", removed)

    /**
     * What [reader] reads of a registry whose one record is [record]: every read of a call finds it, a claim finds it
     * there already, and a write lands on it.
     */
    private fun read(reader: String, record: Document): Any? {
        val database = database(listOf(record))
        every { tables.findOneAndUpdate(any<Bson>(), any<Bson>(), any<FindOneAndUpdateOptions>()) } returns record
        every { tables.insertOne(any()) } throws
            MongoWriteException(WriteError(DUPLICATE_KEY, "duplicate key", BsonDocument()), ServerAddress(), emptySet())
        every { tables.updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(1, 0, null)
        val registry = MongoSnapshotTables(database, Ddl.VALIDATE, STORE)
        return when (reader) {
            CHECKED -> registry.checked(STRUCTURE)
            CLAIM -> registry.claim(STRUCTURE, 1, SnapshotFill.SUBSCRIPTION, lower = false)
            RENEW -> registry.renew(STRUCTURE, 2) {}
            MARK_BACKFILLED -> registry.markBackfilled(STRUCTURE, 1, 1)
            MARK -> registry.mark(STRUCTURE, 1, rebuilding = null, backfilled = null)
            REMOVED_UNDER -> MongoSnapshotTables.removedUnder(database, STRUCTURE, Ddl.NONE)
            else -> error("No reader $reader.")
        }
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("unreadable")
    fun `a record without a field this version writes, or of another type, is refused by every reader`(
        reader: String,
        defect: String,
    ) {
        val (field, change) = checkNotNull(DEFECTS[defect])
        val failure = assertThrows<IllegalStateException> { read(reader, record().also(change)) }
        failure.message.assert().contains(STRUCTURE, TABLES, " $field ", "not a record this version wrote")
        if (reader != REMOVED_UNDER) {
            failure.message.assert().contains("the store $STORE")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("readers")
    fun `a record of a fill another version wrote is refused by every reader, naming the record and the fill`(
        reader: String,
    ) {
        val failure = assertThrows<IllegalStateException> { read(reader, record().append("fill", "later")) }
        failure.message.assert().contains(STRUCTURE, TABLES, "the fill later")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("readers")
    fun `a record no mark wrote removed on is read as not removed by every reader`(reader: String) {
        val removed = when (val table = read(reader, record().also { it.remove("removed") })) {
            is SnapshotTable -> table.removed
            else -> table
        }
        removed.assert().isEqualTo(false)
    }

    @Test
    fun `a mark that cannot land on a record still at its generation should fail naming the record`() {
        val failure = assertThrows<IllegalStateException> {
            snapshotTables(record(generation = 1), record(generation = 1)).checked(STRUCTURE)
        }
        failure.message.assert().contains(STRUCTURE, TABLES, STORE, "generation 1")
        updates.assert().isEqualTo(1)
    }

    @Test
    fun `a mark that missed a record another node marked should answer the record as marked`() {
        val table = snapshotTables(record(generation = 1), record(generation = 1, removed = true)).checked(STRUCTURE)
        table?.removed.assert().isTrue()
        updates.assert().isEqualTo(1)
    }

    @Test
    fun `a mark that missed a renewed record should check it again at its generation`() {
        val table = snapshotTables(
            record(generation = 1),
            record(generation = 2),
            indexes = listOf(emptyList(), listOf(OWNER_INDEX)),
        ).checked(STRUCTURE)
        table?.removed.assert().isFalse()
        table?.generation.assert().isEqualTo(2)
        updates.assert().isEqualTo(1)
    }

    @Test
    fun `a record deleted after a missed mark should answer none`() {
        snapshotTables(record(generation = 1), null).checked(STRUCTURE).assert().isNull()
        verify(exactly = 1) { tables.findOneAndUpdate(any<Bson>(), any<Bson>(), any<FindOneAndUpdateOptions>()) }
    }

    @Test
    fun `checked caches listIndexes with progressive TTL, resets on generation change, and detects drops after TTL`() {
        val time = TestTimeSource()
        val db = database(
            records = listOf(
                record(generation = 1),
                record(generation = 1),
                record(generation = 1),
                record(generation = 1),
                record(generation = 1),
                record(generation = 1),
                record(generation = 2),
                record(generation = 2),
            ),
            indexes = listOf(
                listOf(OWNER_INDEX),
                listOf(OWNER_INDEX),
                listOf(OWNER_INDEX),
                listOf(OWNER_INDEX),
                emptyList(),
            ),
        )
        val collection = db.getCollection(STRUCTURE)
        every {
            tables.findOneAndUpdate(any<Bson>(), any<Bson>(), any<FindOneAndUpdateOptions>())
        } returns record(generation = 2, removed = true)

        val registry = MongoSnapshotTables(db, Ddl.VALIDATE, STORE, indexCheckInterval = 5.minutes, time = time)
        // 1st check runs listIndexes immediately (streak 1 -> 5s TTL).
        registry.checked(STRUCTURE)!!.removed.assert().isFalse()
        verify(exactly = 1) { collection.listIndexes() }

        // Within 5s: cached, skips listIndexes.
        time += 4.seconds
        registry.checked(STRUCTURE)!!.removed.assert().isFalse()
        verify(exactly = 1) { collection.listIndexes() }

        // After 5s: 2nd check runs listIndexes (streak 2 -> 30s TTL).
        time += 2.seconds
        registry.checked(STRUCTURE)!!.removed.assert().isFalse()
        verify(exactly = 2) { collection.listIndexes() }

        // Within 30s: cached, skips listIndexes.
        time += 25.seconds
        registry.checked(STRUCTURE)!!.removed.assert().isFalse()
        verify(exactly = 2) { collection.listIndexes() }

        // After 30s: 3rd check runs listIndexes (streak 3 -> 5m steady-state TTL).
        time += 6.seconds
        registry.checked(STRUCTURE)!!.removed.assert().isFalse()
        verify(exactly = 3) { collection.listIndexes() }

        // Within 5 minutes: cached, skips listIndexes.
        time += 4.minutes
        registry.checked(STRUCTURE)!!.removed.assert().isFalse()
        verify(exactly = 3) { collection.listIndexes() }

        // Generation change bypasses cache immediately (resets streak to 1 -> 5s TTL).
        registry.checked(STRUCTURE)!!.generation.assert().isEqualTo(2)
        verify(exactly = 4) { collection.listIndexes() }

        // After verification window elapses, re-checks listIndexes and detects a dropped owner index.
        time += 6.seconds
        registry.checked(STRUCTURE)!!.removed.assert().isTrue()
        verify(exactly = 5) { collection.listIndexes() }
    }

    companion object {
        private const val STRUCTURE = "wow_snapshot__demo__order"
        private const val STORE = "default"
        private const val MAX_UPDATES = 3
        private const val DUPLICATE_KEY = 11000

        private const val CHECKED = "checked"
        private const val CLAIM = "claim"
        private const val RENEW = "renew"
        private const val MARK_BACKFILLED = "markBackfilled"
        private const val MARK = "mark"
        private const val REMOVED_UNDER = "removedUnder"
        private val READERS = listOf(CHECKED, CLAIM, RENEW, MARK_BACKFILLED, MARK, REMOVED_UNDER)

        /** Each defect of a record: the field it names, and the change of a record this version wrote. */
        private val DEFECTS: Map<String, Pair<String, (Document) -> Unit>> = mapOf(
            "no generation" to ("generation" to without("generation", "removed")),
            "no revision" to ("revision" to without("revision")),
            "no rebuilding" to ("rebuilding" to without("rebuilding")),
            "no backfilled" to ("backfilled" to without("backfilled")),
            "no fill" to ("fill" to without("fill")),
            "generation null" to ("generation" to holding("generation", null)),
            "generation a string" to ("generation" to holding("generation", "1")),
            "revision a long" to ("revision" to holding("revision", 1L)),
            "rebuilding a string" to ("rebuilding" to holding("rebuilding", "false")),
            "removed a string" to ("removed" to holding("removed", "false")),
        )

        private fun without(vararg fields: String): (Document) -> Unit = { record -> fields.forEach(record::remove) }

        private fun holding(field: String, value: Any?): (Document) -> Unit = { record -> record[field] = value }

        @JvmStatic
        fun readers(): List<Arguments> = READERS.map { Arguments.of(it) }

        @JvmStatic
        fun unreadable(): List<Arguments> = READERS.flatMap { reader ->
            DEFECTS.keys.map { defect -> Arguments.of(reader, defect) }
        }
    }
}
