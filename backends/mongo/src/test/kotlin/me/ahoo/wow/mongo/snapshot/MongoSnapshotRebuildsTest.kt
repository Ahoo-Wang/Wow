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

import com.mongodb.MongoClientSettings
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.result.DeleteResult
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.TABLES
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * What [MongoSnapshotRebuilds] sends, apart from a server: a retract's filter and update, the steps of
 * `committedAfter` along `_id`, and that no read makes sure of a collection.
 */
class MongoSnapshotRebuildsTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("t1", "a")
    private val stale = SnapshotTag(version = 10, epoch = 2, schemaFingerprint = "fp-10", staleVersion = 12)

    /** A `find` as sent: its filter, and what its cursor was told. */
    private class Find(val filter: BsonDocument) {
        var projection: BsonDocument? = null
        var sort: BsonDocument? = null
        var limit: Int? = null
        var batchSize: Int? = null
    }

    private val finds = mutableListOf<Find>()

    /** What each `find` of the snapshots answers, in turn. */
    private val stored = ArrayDeque<List<Document>>()

    /** The record of the type's table, null when there is none. */
    private var record: Document? = null

    /** The documents an update or a delete matches. */
    private var matched = 1L
    private val filters = mutableListOf<BsonDocument>()
    private val updates = mutableListOf<BsonDocument>()

    /** The aggregates whose collection was made sure of. */
    private val ensured = mutableListOf<String>()

    private val snapshots = mockk<MongoCollection<Document>> {
        every { withTimeout(any(), any()) } returns this
        every { find(any<Bson>()) } answers {
            val find = Find(rendered(firstArg<Bson>())).also { finds += it }
            found(find, stored.removeFirstOrNull().orEmpty())
        }
        every { updateOne(any<Bson>(), any<Bson>()) } answers {
            filters += rendered(firstArg<Bson>())
            updates += rendered(secondArg<Bson>())
            UpdateResult.acknowledged(matched, matched, null)
        }
        every { deleteOne(any<Bson>()) } answers {
            filters += rendered(firstArg<Bson>())
            DeleteResult.acknowledged(matched)
        }
    }
    private val registry = mockk<MongoCollection<Document>> {
        every { find(any<Bson>()) } answers {
            mockk<FindIterable<Document>> { every { first() } returns record }
        }
    }
    private val database = mockk<MongoDatabase> {
        every { getCollection(TABLES) } returns registry
        every { getCollection(MongoSnapshotStore.collectionName("shop", "order")) } returns snapshots
    }
    private val removed = mutableSetOf<String>()
    private val rebuilds = MongoSnapshotRebuilds(
        database = database,
        context = "shop",
        dispatcher = Dispatchers.Unconfined,
        tables = MongoSnapshotTables(database, Ddl.NONE, "main"),
        removed = removed,
        collectionOf = { aggregate ->
            ensured += aggregate
            snapshots.takeIf { aggregate !in removed }
        },
    )

    private fun rendered(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private fun found(find: Find, documents: List<Document>): FindIterable<Document> = mockk {
        every { projection(any()) } answers {
            find.projection = rendered(firstArg<Bson>())
            this@mockk
        }
        every { sort(any()) } answers {
            find.sort = rendered(firstArg<Bson>())
            this@mockk
        }
        every { limit(any()) } answers {
            find.limit = firstArg<Int>()
            this@mockk
        }
        every { batchSize(any()) } answers {
            find.batchSize = firstArg<Int>()
            this@mockk
        }
        every { maxTime(any(), any()) } returns this
        every { first() } returns documents.firstOrNull()
        every { iterator() } answers { cursorOf(documents) }
    }

    private fun cursorOf(documents: List<Document>): MongoCursor<Document> {
        val each = documents.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { each.hasNext() }
            every { next() } answers { each.next() }
        }
    }

    private fun snapshot(id: String, version: Int, epoch: Int = 2, state: String = """{"v":$version}""") =
        SnapshotRecord(
            ref = type.ref("t1", id),
            version = version,
            schemaFingerprint = "fp-$version",
            state = state,
            firstEventTime = 1_000L,
            lastEventTime = 1_000L + version,
            epoch = epoch,
            appendId = "append-$version",
        )

    private fun committed(ref: AggregateRef, time: Number): Document = Document()
        .append(MongoSnapshotStore.TENANT_ID, ref.tenantId)
        .append(MongoSnapshotStore.AGGREGATE_ID, ref.id)
        .append(MongoSnapshotStore.LAST_EVENT_TIME, time)

    /** The record of the type's table as a claim writes it, and [removed] as a mark does. */
    private fun recorded(removed: Boolean): Document = Document(
        "_id",
        MongoSnapshotStore.collectionName("shop", "order")
    )
        .append("revision", 1)
        .append("access_schema", "")
        .append("epoch", 1)
        .append("rebuilding", false)
        .append("backfilled", true)
        .append("fill", WireNames.of(SnapshotFill.SUBSCRIPTION))
        .append("generation", 1)
        .append("marks", 0L)
        .append("removed", removed)

    @Test
    fun `a retract that cannot change a document is refused before it asks for the collection`(): Unit = runBlocking {
        val lower = snapshot("a", 5)
        val clean = SnapshotTag(10, 2, "fp-10", null)
        rebuilds.retract(ref, clean, lower).assert().isFalse()
        rebuilds.retract(ref, clean, null).assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 10)).assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 11)).assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 5, epoch = 1)).assert().isFalse()
        assertThrows<IllegalArgumentException> { rebuilds.retract(ref, stale, snapshot("b", 5)) }
        assertThrows<IllegalArgumentException> {
            rebuilds.retract(AggregateType("other", "order").ref("t1", "a"), stale, null)
        }
        ensured.assert().isEmpty()
        filters.assert().isEmpty()
    }

    @Test
    fun `a retract writes the older snapshot over the tagged document, its mark at the older version`(): Unit =
        runBlocking {
            rebuilds.retract(ref, stale, snapshot("a", 5)).assert().isTrue()
            filters.single().assert().isEqualTo(tagged(Filters.eq(MongoSnapshotStore.CLAIM_EPOCH, 2)))
            val set = updates.single().getDocument("\$set")
            set[MongoSnapshotStore.VERSION].assert().isEqualTo(BsonInt32(5))
            set[MongoSnapshotStore.STALE_VERSION].assert().isEqualTo(BsonInt32(5))
            set[MongoSnapshotStore.CLAIM_EPOCH].assert().isEqualTo(BsonInt32(2))
            updates.single().getDocument("\$unset").containsKey(MongoSnapshotStore.STALE_VERSION).assert().isFalse()

            matched = 0
            rebuilds.retract(ref, stale, snapshot("a", 5)).assert().isFalse()
            verify(exactly = 0) { snapshots.deleteOne(any<Bson>()) }
        }

    @Test
    fun `a retract to nothing deletes the tagged document alone, an epoch never stored read as 0`(): Unit =
        runBlocking {
            rebuilds.retract(ref, stale, null).assert().isTrue()
            rebuilds.retract(ref, SnapshotTag(10, 0, "fp-10", 12), null).assert().isTrue()
            filters.assert().containsExactly(
                tagged(Filters.eq(MongoSnapshotStore.CLAIM_EPOCH, 2)),
                tagged(
                    Filters.or(
                        Filters.eq(MongoSnapshotStore.CLAIM_EPOCH, 0),
                        Filters.exists(MongoSnapshotStore.CLAIM_EPOCH, false),
                    ),
                ),
            )
            matched = 0
            rebuilds.retract(ref, stale, null).assert().isFalse()
            updates.assert().isEmpty()
        }

    /** The filter of a retract of [ref] from [stale], its claim epoch as [epoch] says. */
    private fun tagged(epoch: Bson): BsonDocument = rendered(
        Filters.and(
            MongoSnapshotReads.keyFilter(ref),
            Filters.eq(MongoSnapshotStore.VERSION, 10),
            epoch,
            Filters.eq(MongoSnapshotStore.SCHEMA_FINGERPRINT, "fp-10"),
            Filters.eq(MongoSnapshotStore.STALE_VERSION, 12),
        ),
    )

    @Test
    fun `a retract to a state that cannot be BSON is refused as a value`(): Unit = runBlocking {
        val beyond = snapshot("a", 5, state = """{"v":1e9999}""")
        assertThrows<StorageRefusedException> { rebuilds.retract(ref, stale, beyond) }
        updates.assert().isEmpty()
    }

    @Test
    fun `committedAfter steps along _id, first by the page, then by the scan's step, reading no state`(): Unit =
        runBlocking {
            val b = type.ref("t1", "b")
            val c = type.ref("t2", "a")
            stored.add(listOf(committed(ref, CUTOFF), committed(b, CUTOFF + 1)))
            // A time stored as another number type is read as well.
            stored.add(listOf(committed(type.ref("t1", "c"), 7), committed(c, CUTOFF + 9)))
            rebuilds.committedAfter(type, CUTOFF, after = null, limit = 2).assert().containsExactly(b, c)

            finds.map { it.filter }.assert().containsExactly(
                BsonDocument(),
                rendered(Filters.gt(MongoSnapshotStore.ID, MongoSnapshotStore.keyOf(b))),
            )
            finds.map { it.limit }.assert().containsExactly(2, PendingSnapshots.STEP)
            finds.map { it.batchSize }.assert().containsExactly(2, PendingSnapshots.STEP)
            finds.forEach { find ->
                find.sort.assert().isEqualTo(BsonDocument(MongoSnapshotStore.ID, BsonInt32(1)))
                checkNotNull(find.projection).keys.assert().containsExactlyInAnyOrder(
                    MongoSnapshotStore.TENANT_ID,
                    MongoSnapshotStore.AGGREGATE_ID,
                    MongoSnapshotStore.LAST_EVENT_TIME,
                    MongoSnapshotStore.ID,
                )
            }
            // It never makes sure of the collection, which would create a missing one.
            ensured.assert().isEmpty()
        }

    @Test
    fun `committedAfter goes on after a given ref and ends with a page that is not full`(): Unit = runBlocking {
        stored.add(listOf(committed(type.ref("t2", "b"), CUTOFF + 1)))
        rebuilds.committedAfter(type, CUTOFF, after = ref, limit = 2).assert().containsExactly(type.ref("t2", "b"))
        finds.single().filter.assert()
            .isEqualTo(rendered(Filters.gt(MongoSnapshotStore.ID, MongoSnapshotStore.keyOf(ref))))
        rebuilds.committedAfter(type, CUTOFF, after = null, limit = 2).assert().isEmpty()
        assertThrows<IllegalArgumentException> { rebuilds.committedAfter(type, CUTOFF, after = null, limit = 0) }
        assertThrows<IllegalArgumentException> {
            rebuilds.committedAfter(AggregateType("other", "order"), CUTOFF, after = null, limit = 1)
        }
    }

    @Test
    fun `a table recorded removed is read no more, and nothing asks its record again`(): Unit = runBlocking {
        record = recorded(removed = false)
        stored.add(listOf(committed(ref, CUTOFF + 1)))
        rebuilds.committedAfter(type, CUTOFF, after = null, limit = 2).assert().containsExactly(ref)

        record = recorded(removed = true)
        finds.clear()
        rebuilds.committedAfter(type, CUTOFF, after = null, limit = 2).assert().isEmpty()
        removed.assert().containsExactly(type.name)
        rebuilds.committedAfter(type, CUTOFF, after = null, limit = 2).assert().isEmpty()
        rebuilds.outdated(type, "fp").assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 5)).assert().isFalse()
        rebuilds.retract(ref, stale, null).assert().isFalse()
        rebuilds.pending(type, epoch = 2, after = null, limit = 2).assert().isEmpty()
        finds.assert().isEmpty()
        filters.assert().isEmpty()
        verify(exactly = 2) { registry.find(any<Bson>()) }
    }

    @Test
    fun `pending lists the snapshots of another epoch or marked stale, each with its tag`(): Unit = runBlocking {
        fun row(id: String, epoch: Int?, mark: Int?): Document = Document()
            .append(MongoSnapshotStore.TENANT_ID, "t1")
            .append(MongoSnapshotStore.AGGREGATE_ID, id)
            .append(MongoSnapshotStore.VERSION, 3)
            .append(MongoSnapshotStore.SCHEMA_FINGERPRINT, "fp")
            .also { document ->
                epoch?.let { document.append(MongoSnapshotStore.CLAIM_EPOCH, it) }
                mark?.let { document.append(MongoSnapshotStore.STALE_VERSION, it) }
            }
        stored.add(listOf(row("a", 2, null), row("b", null, null), row("c", 2, 4)))
        val pending = rebuilds.pending(type, epoch = 2, after = null, limit = 10)
        pending.map { it.ref.id }.assert().containsExactly("b", "c")
        pending.map { it.tag }.assert().containsExactly(SnapshotTag(3, 0, "fp", null), SnapshotTag(3, 2, "fp", 4))
        ensured.assert().containsExactly(type.name)
    }

    @Test
    fun `outdated answers whether a document is found, making sure of no collection`(): Unit = runBlocking {
        rebuilds.outdated(type, "fp").assert().isFalse()
        stored.add(listOf(Document("_id", "any")))
        rebuilds.outdated(type, "fp").assert().isTrue()
        finds.map { it.limit }.assert().containsExactly(1, 1)
        ensured.assert().isEmpty()
        assertThrows<IllegalArgumentException> { rebuilds.outdated(type, "fp without Placed.discount") }
    }

    private companion object {
        /** Above 2^53: a time read as a double would not tell it from the next. */
        const val CUTOFF = 9_007_199_254_740_992L
    }
}
