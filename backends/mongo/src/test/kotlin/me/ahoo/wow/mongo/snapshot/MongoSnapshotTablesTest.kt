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

import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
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
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The check of a snapshot table whose collection or owner index is missing under its record (#7867): its mark of
 * removal lands only on the record that was read, and one that cannot land on it fails instead of marking again.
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

    private fun database(records: List<Document?>, indexes: List<List<String>>): MongoDatabase {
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

    private fun listed(names: List<String>): ListIndexesIterable<Document> = mockk {
        every { iterator() } answers {
            val each = names.map { Document("name", it) }.iterator()
            mockk<MongoCursor<Document>> {
                every { hasNext() } answers { each.hasNext() }
                every { next() } answers { each.next() }
            }
        }
    }

    private fun record(generation: Int, removed: Boolean = false) = Document("_id", STRUCTURE)
        .append("revision", 1).append("rebuilding", false).append("backfilled", true)
        .append("fill", WireNames.of(SnapshotFill.SUBSCRIPTION)).append("generation", generation)
        .append("removed", removed)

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

    private companion object {
        const val STRUCTURE = "wow_snapshot__demo__order"
        const val STORE = "default"
        const val MAX_UPDATES = 3
    }
}
