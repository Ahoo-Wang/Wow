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

import com.mongodb.MongoBulkWriteException
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.bulk.WriteConcernError
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.model.InsertManyOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Pins [MongoLogPlaceholders.seal] behavior on [MongoBulkWriteException] (#8328): a write-concern error (even with no
 * write errors) never removes the block from the sequencer, while non-duplicate write errors are rethrown and
 * majority-held duplicate keys settle the seal.
 */
class MongoLogPlaceholderSealTest {
    private val block = MongoSequencer.OpenBlock("other", 2L, 4L, listOf(COLLECTION))

    private fun placeholders(
        onInsertMany: () -> Unit,
        heldIds: List<Long> = emptyList(),
    ): Pair<MongoLogPlaceholders, MongoSequencer> {
        val appends = mockk<MongoCollection<Document>> {
            every { insertMany(any<List<Document>>(), any<InsertManyOptions>()) } answers {
                onInsertMany()
                mockk(relaxed = true)
            }
        }
        val heldDocs = heldIds.map { Document(MongoEventLog.ID, it) }
        val cursor = mockk<MongoCursor<Document>>(relaxed = true) {
            var index = 0
            every { hasNext() } answers { index < heldDocs.size }
            every { next() } answers { heldDocs[index++] }
        }
        val iterable = mockk<FindIterable<Document>>(relaxed = true) {
            every { projection(any()) } returns this
            every { iterator() } returns cursor
            every { (this@mockk as Iterable<Document>).iterator() } returns cursor
        }
        val committed = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns iterable
        }
        val collection = mockk<AggregateCollection> {
            every { name } returns COLLECTION
            every { this@mockk.appends } returns appends
            every { this@mockk.committed } returns committed
        }
        val collections = mockk<MongoLogCollections> {
            every { named(COLLECTION) } returns collection
        }
        val sequencer = mockk<MongoSequencer>(relaxed = true) {
            every { node } returns "this-node"
        }
        return MongoLogPlaceholders(sequencer, collections) to sequencer
    }

    @Test
    fun `seal keeps the block listed when MongoBulkWriteException has writeConcernError and no writeErrors`() {
        val bulkFailure = MongoBulkWriteException(
            BulkWriteResult.acknowledged(3, 0, 0, 0, emptyList(), emptyList()),
            emptyList(),
            WriteConcernError(64, "WriteConcernFailed", "waiting for replication timed out", BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
        val (placeholders, sequencer) = placeholders(onInsertMany = { throw bulkFailure })

        placeholders.seal(0, block)

        verify(exactly = 0) { sequencer.remove(any(), any()) }
    }

    @Test
    fun `seal keeps the block listed when duplicate keys accompany a writeConcernError`() {
        val bulkFailure = MongoBulkWriteException(
            BulkWriteResult.acknowledged(2, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(11000, "E11000 duplicate key", BsonDocument(), 0)),
            WriteConcernError(64, "WriteConcernFailed", "waiting for replication timed out", BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
        val (placeholders, sequencer) = placeholders(
            onInsertMany = { throw bulkFailure },
            heldIds = listOf(MongoEventLog.positionId(0, 2L)),
        )

        placeholders.seal(0, block)

        verify(exactly = 0) { sequencer.remove(any(), any()) }
    }

    @Test
    fun `seal removes the block when only duplicate key write errors occur and all duplicates are majority-held`() {
        val bulkFailure = MongoBulkWriteException(
            BulkWriteResult.acknowledged(2, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(11000, "E11000 duplicate key", BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        val (placeholders, sequencer) = placeholders(
            onInsertMany = { throw bulkFailure },
            heldIds = listOf(MongoEventLog.positionId(0, 2L)),
        )

        placeholders.seal(0, block)

        verify(exactly = 1) { sequencer.remove(0, block) }
    }

    @Test
    fun `seal rethrows non-duplicate write errors and keeps the block listed`() {
        val bulkFailure = MongoBulkWriteException(
            BulkWriteResult.acknowledged(0, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(121, "Document failed validation", BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        val (placeholders, sequencer) = placeholders(onInsertMany = { throw bulkFailure })

        val thrown = assertThrows<MongoBulkWriteException> { placeholders.seal(0, block) }
        thrown.assert().isSameAs(bulkFailure)
        verify(exactly = 0) { sequencer.remove(any(), any()) }
    }

    private companion object {
        const val COLLECTION = "wow_log__shop__order"
    }
}
