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

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.ClockedMongo
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoPoolGauge
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.store.StoreCallMarks
import me.ahoo.wow.tck.ExactJson
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.tck.snapshot.SnapshotStoreSpec
import org.bson.BsonDocument
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test

class MongoSnapshotStoreTest : SnapshotStoreSpec() {
    override fun createStore(context: String): SnapshotStore =
        MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)

    override suspend fun removeTable(aggregate: AggregateType): Boolean {
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(aggregate.context, aggregate.name)).drop()
        return true
    }

    override suspend fun writeRecordField(aggregate: AggregateType, field: String, value: String): Boolean =
        registry().updateOne(recordOf(aggregate), Updates.set(field, value)).matchedCount == 1L

    override suspend fun recordField(aggregate: AggregateType, field: String): String? =
        registry().find(recordOf(aggregate)).first()?.getString(field)

    private fun registry() =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(MongoSnapshotStore.TABLES)

    private fun recordOf(aggregate: AggregateType) =
        Filters.eq("_id", MongoSnapshotStore.collectionName(aggregate.context, aggregate.name))

    override fun createGatedStore(context: String, beforeRecordWrite: () -> Unit): SnapshotStore {
        heldWrites = beforeRecordWrite
        return MongoSnapshotStore(gatedClient, MongoLogFixture.DATABASE, context)
    }

    override suspend fun refusedTypeStore(context: String, made: String): SnapshotStore {
        MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context).createCollection(made)
        return MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context, ddl = Ddl.VALIDATE)
    }

    private suspend fun MongoSnapshotStore.claimFirst(
        type: AggregateType,
        revision: Int = 1,
        fill: SnapshotFill = SnapshotFill.SUBSCRIPTION,
    ): SnapshotTable {
        prepare(type)
        val table = SnapshotTable(
            revision = revision,
            accessSchema = "",
            epoch = 1,
            rebuilding = revision != 1,
            backfilled = false,
            fill = fill,
        )
        replace(type, before = null, after = table).assert().isTrue()
        return table
    }

    @Test
    fun `a check whose mark keeps losing to a renewal and a drop should end, marking the record it last read`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val type = AggregateType(context, "aggregate")
            val first = store(context)
            first.claimFirst(type)
            first.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
            removeTable(type)
            var races = 0
            // Before each of the checking node's marks, another node renews the table and the operator drops it again.
            val checking = createGatedStore(context) {
                if (races < RACES) {
                    races++
                    val renewing = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                    runBlocking {
                        val current = checkNotNull(renewing.table(type))
                        renewing.prepare(type)
                        renewing.replace(type, current, current.renewed(races + 1)).assert().isTrue()
                        removeTable(type)
                    }
                }
            }
            val table = checkNotNull(checking.rebuilds.table(type))
            // Each lost mark checked again: the last one lands, on the generation the last renewal left.
            races.assert().isEqualTo(RACES)
            table.removed.assert().isTrue()
            table.generation.assert().isEqualTo(RACES + 1)
        }

    @Test
    fun `a collection dropped under a running store's record should be found removed by the next round`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = store(context)
            val type = AggregateType(context, "aggregate")
            store.claimFirst(type)
            store.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
            // A round that found it there spares the next one no look.
            store.table(type)!!.removed.assert().isFalse()
            removeTable(type)
            // Until the round, an insert recreates the collection, without its index: MongoDB creates one for any write.
            store.save(snapshot("b", 1, aggregate = type)).written.assert().isTrue()
            store.table(type)!!.removed.assert().isTrue()
            store.save(snapshot("b", 2, aggregate = type)).written.assert().isFalse()
            store.saveAll(listOf(snapshot("c", 1, aggregate = type))).assert()
                .containsExactly(SnapshotSaveOutcome.Refused)
            store.load(type.ref("tenant", "b")).assert().isNull()
            // Read at a start, the index tells it although the collection is there again.
            store(context).table(type)!!.removed.assert().isTrue()
        }

    @Test
    fun `a collection whose owner index alone was dropped should be taken as removed, its documents kept`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = store(context)
            val type = AggregateType(context, "aggregate")
            store.claimFirst(type)
            store.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
            val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(MongoSnapshotStore.collectionName(context, type.name))
            collection.dropIndex(MongoSnapshotStore.OWNER_INDEX)
            // The index is the store's mark of its collection (Operate > MongoDB): without it, the round reads removal.
            store.table(type)!!.removed.assert().isTrue()
            store.load(type.ref("tenant", "a")).assert().isNull()
            store.save(snapshot("a", 2, aggregate = type)).written.assert().isFalse()
            collection.countDocuments().assert().isEqualTo(1L)
            // Under ddl none the store concludes nothing: only its queries look, and record nothing.
            val other = AggregateType(context, "other")
            store.claimFirst(other)
            MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(MongoSnapshotStore.collectionName(context, other.name))
                .dropIndex(MongoSnapshotStore.OWNER_INDEX)
            checkNotNull(
                MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context, ddl = Ddl.NONE)
                    .table(other)
            ).removed.assert().isFalse()
        }

    @Test
    fun `a record without its generation should be refused, naming the record and the field`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val type = AggregateType(context, "aggregate")
            store(context).claimFirst(type)
            // A malformed record missing generation over a collection removed under it.
            registry().updateOne(
                recordOf(type),
                Updates.combine(
                    Updates.unset("generation"),
                    Updates.unset("removed"),
                ),
            )
            removeTable(type)
            var marks = 0
            // A check that marks such a record does so without end: the second mark deletes the record, ending it.
            val checking = createGatedStore(context) {
                if (++marks == 2) {
                    registry().deleteOne(recordOf(type))
                }
            }
            assertThrownBy<IllegalStateException> { runBlocking { checking.rebuilds.table(type) } }
                .hasMessageContainingAll(collection(context), MongoSnapshotStore.TABLES, " generation ")
            marks.assert().isEqualTo(0)
        }

    private fun store(context: String = MongoLogFixture.newContext()) =
        MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection("aggregate") }

    private fun collection(context: String, aggregate: String = "aggregate") =
        "wow_snapshot__${context.replace('-', '_')}__$aggregate"

    /**
     * A revision's claim may be the store's first call, before any snapshot collection is made sure of: the registry's
     * format record is claimed before that insert would create the registry without it (finding F1's record).
     */
    @Test
    fun `a revision claimed before any snapshot should record the registry's format first`(): Unit = runBlocking {
        val name = "snapshot-registry-${System.nanoTime()}"
        val database = MongoLogFixture.client.getDatabase(name)
        try {
            val context = MongoLogFixture.newContext()
            val store = MongoSnapshotStore(MongoLogFixture.client, name, context)
            val order = AggregateType(context, "order")
            store.replace(
                order,
                before = null,
                after = SnapshotTable(
                    1,
                    "",
                    1,
                    rebuilding = false,
                    backfilled = false,
                    fill = SnapshotFill.SUBSCRIPTION
                ),
            ).assert().isTrue()
            database.getCollection("wow_format").find(Filters.eq("_id", MongoSnapshotStore.TABLES)).first()
                .assert().isNotNull()
            // Its fill is stored by its wire name, as every stored enumeration is.
            database.getCollection(MongoSnapshotStore.TABLES).find().first()!!.getString("fill").assert()
                .isEqualTo("subscription")
            // One this version does not know, its old spelling among them, is refused, naming it.
            database.getCollection(MongoSnapshotStore.TABLES)
                .updateMany(Filters.empty(), Updates.set("fill", "SUBSCRIPTION"))
            assertThrownBy<IllegalStateException> { runBlocking { store.table(order) } }
                .message().contains("SUBSCRIPTION")
            // The snapshot collection's own claim of the registry finds it recorded.
            database.getCollection(MongoSnapshotStore.TABLES)
                .updateMany(Filters.empty(), Updates.set("fill", "subscription"))
            store.createCollection("order")
        } finally {
            database.drop()
        }
    }

    @Test
    fun `the store keeps two writes in flight, and sixteen while its subscription is behind`() {
        store().writesInFlight.assert().isEqualTo(SnapshotStore.DEFAULT_WRITES_IN_FLIGHT)
        store().catchUpWritesInFlight.assert().isEqualTo(16)
    }

    @Test
    fun `behind, the writes should hold at most a quarter of the pool its client was built with`() {
        val gauge = MongoPoolGauge()
        MongoClientSettings.builder().applyToConnectionPoolSettings { it.maxSize(20).also(gauge::applyTo) }.build()
        MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, MongoLogFixture.newContext(), pool = gauge)
            .catchUpWritesInFlight.assert().isEqualTo(5)
    }

    @Test
    fun `a clocked save should mark each instant the store sees, its driver's bulk write within it`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = MongoSnapshotStore(ClockedMongo.client, MongoLogFixture.DATABASE, context)
                .also { it.createCollection("aggregate") }
            val type = AggregateType(context, "aggregate")
            val marks = StoreCallMarks()
            withContext(marks) {
                store.saveAll(listOf("a", "b").map { snapshot(it, 1).copyWith(ref = type.ref("tenant", it)) })
            }.assert().containsOnly(SnapshotSaveOutcome.Written)
            marks.marked.assert().isTrue()
            listOf(marks.taken, marks.entered, marks.onThread, marks.acquired, marks.sent, marks.read, marks.released)
                .zipWithNext().forEach { (earlier, later) -> later.assert().isGreaterThanOrEqualTo(earlier) }
            marks.commands.assert().isEqualTo(1)
            marks.command.assert().isPositive().isLessThanOrEqualTo(marks.read - marks.sent)
        }

    @Test
    fun `creating the schema twice keeps the snapshots`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        store(context).save(saved).written.assert().isTrue()
        store(context).load(saved.ref)?.version.assert().isEqualTo(1)
    }

    @Test
    fun `a snapshot's _id is its key, and no other index holds the key`(): Unit = runBlocking {
        // Decision D277: `{t: tenant, a: aggregate id}`, unique by `_id_` alone, in the tenant's, then the id's order.
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        listOf("t2" to "a", "t1" to "b", "t1" to "a").forEach { (tenant, id) ->
            store.save(snapshot(id, 1).copyWith(ref = type.ref(tenant, id), epoch = 1)).written.assert().isTrue()
        }
        // A save of an older version meets the key and is refused, leaving one document.
        store.save(snapshot("a", 1).copyWith(ref = type.ref("t1", "a"), epoch = 1)).written.assert().isFalse()
        val snapshots = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context))
        snapshots.find().sort(Document("_id", 1)).map { it["_id"] as Document }.toList().assert().containsExactly(
            Document("t", "t1").append("a", "a"),
            Document("t", "t1").append("a", "b"),
            Document("t", "t2").append("a", "a"),
        )
        snapshots.listIndexes().map { it.getString("name") }.toList()
            .assert().containsExactlyInAnyOrderElementsOf(
                listOf("_id_", MongoSnapshotStore.OWNER_INDEX, MongoSnapshotStore.SPACE_INDEX) + MongoLogFixture.shardIndexes,
            )
        store.pending(type, 2, limit = 10).map { it.ref }
            .assert().containsExactly(type.ref("t1", "a"), type.ref("t1", "b"), type.ref("t2", "a"))
        store.pending(type, 2, after = type.ref("t1", "b"), limit = 10).map { it.ref }
            .assert().containsExactly(type.ref("t2", "a"))
    }

    @Test
    fun `snapshots recorded in another format version are refused`() {
        val context = MongoLogFixture.newContext()
        store(context)
        MongoLogFixture.bumpFormat(collection(context))
        assertThrownBy<IllegalStateException> { store(context) }
    }

    @Test
    fun `a snapshot collection without a format record is refused`() {
        val context = MongoLogFixture.newContext()
        MongoLogFixture.createUnrecorded(collection(context))
        assertThrownBy<IllegalStateException> { store(context) }
    }

    @Test
    fun `a state decimal beyond 34 digits is refused at save, never rounded`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        val tooPrecise = saved.copyWith(state = """{"items":[{"price":1.2345678901234567890123456789012345}]}""")
        // Refused as a value, for good: the aggregate is parked at once, not retried.
        assertThrownBy<StorageRefusedException> { runBlocking { store.save(tooPrecise) } }
        store.load(saved.ref).assert().isNull()
        // So is an exponent Decimal128 cannot hold, or holds only by changing the scale.
        listOf("1E-6200", "1E+6120").forEach { number ->
            assertThrownBy<StorageRefusedException> {
                runBlocking { store.save(saved.copyWith(state = """{"n":$number}""")) }
            }
        }
        store.save(saved).written.assert().isTrue()
    }

    @Test
    fun `a state stored as BSON reads back as JSON, a double stored before decimals were exact too`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = store(context)
            val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
            store.save(saved).written.assert().isTrue()
            val snapshots = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(collection(context))
            // The whole shard key, the tenant and the aggregate id, routes each update to one shard when sharded.
            val a = Filters.and(Filters.eq("tenant_id", "tenant"), Filters.eq("aggregate_id", "a"))
            snapshots.updateOne(a, Updates.set("state", Document("price", 2.5)))
            store.load(saved.ref)!!.state.assert().isEqualTo("""{"price":2.5}""")
            // A BSON value JSON has no counterpart for is not a state Wow wrote.
            snapshots.updateOne(a, Updates.set("state", Document("id", ObjectId())))
            assertThrownBy<IllegalStateException> { runBlocking { store.load(saved.ref) } }
        }

    @Test
    fun `a state that is not a JSON object is refused`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        assertThrownBy<IllegalArgumentException> { runBlocking { store(context).save(saved.copyWith(state = "[1]")) } }
    }

    @Test
    fun `a snapshot of another context is refused`(): Unit = runBlocking {
        val store = store()
        val foreign = snapshot("a", 1).copyWith(ref = AggregateType("elsewhere", "aggregate").ref("tenant", "a"))
        assertThrownBy<IllegalArgumentException> { runBlocking { store.save(foreign) } }
        assertThrownBy<IllegalArgumentException> { runBlocking { store.load(foreign.ref) } }
    }

    @Test
    fun `a save is one round trip unless the snapshot is marked stale`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = MongoSnapshotStore(CountedMongo.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection("aggregate") }
        val type = AggregateType(context, "aggregate")
        val first = snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"), epoch = 1)
        val name = collection(context)
        fun sent(block: suspend () -> Boolean): List<CountedMongo.Sent> =
            CountedMongo.commandsOf { runBlocking { block() }.assert().isTrue() }.second

        sent { store.save(first).written }.assert().containsExactly(CountedMongo.Sent("update", name))
        sent { store.save(first.copyWith(version = 2)).written }.assert()
            .containsExactly(CountedMongo.Sent("update", name))
        // A marked document misses the fast upsert and settles with one majority head read and one CAS update.
        store.markStale(first.ref).assert().isTrue()
        val markedSent = sent { store.save(first.copyWith(version = 3)).written }
        markedSent.assert().containsExactly(
            CountedMongo.Sent("update", name),
            CountedMongo.Sent("find", name),
            CountedMongo.Sent("update", name),
        )
        markedSent[1].readConcern.assert().isEqualTo("majority")
        store.pending(type, 1, limit = 10).assert().isEmpty()
        val tag = checkNotNull(store.load(first.ref)).tag
        sent { store.rewrite(first.copyWith(version = 3), tag) }.assert()
            .containsExactly(CountedMongo.Sent("update", name))
    }

    /** A rewrite updates and clears `stale_version` in one atomic tag-CAS statement, refusing concurrent changes. */
    @Test
    fun `a concurrent incomplete rewrite invalidates a stale tag before another rewrite lands`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = store(context)
            val type = AggregateType(context, "aggregate")
            val complete = snapshot("a", 1, aggregate = type).copyWith(epoch = 1)
            val incomplete = complete.copyWith(
                schemaFingerprint = "${complete.schemaFingerprint} without Placed:shop.Placed\$Line.discount",
            )
            store.save(complete).written.assert().isTrue()
            store.markStale(complete.ref).assert().isTrue()
            val staleTag = checkNotNull(store.load(complete.ref)).tag
            var raced = 0
            heldClears = { if (raced++ == 0) runBlocking { store.rewrite(incomplete, staleTag).assert().isTrue() } }
            try {
                MongoSnapshotStore(gatedClient, MongoLogFixture.DATABASE, context)
                    .rewrite(complete, staleTag).assert().isFalse()
            } finally {
                heldClears = {}
            }
            raced.assert().isEqualTo(1)
            store.load(complete.ref)!!.schemaFingerprint.assert().isEqualTo(incomplete.schemaFingerprint)
            store.pending(type, 1, limit = 10).map { it.ref }.assert().containsExactly(complete.ref)
        }

    @Test
    fun `a batch of one aggregate type is one bulk write, a marked or refused snapshot saved again alone`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = MongoSnapshotStore(CountedMongo.client, MongoLogFixture.DATABASE, context)
                .also { it.createCollection("aggregate") }
            val type = AggregateType(context, "aggregate")
            val name = collection(context)
            fun of(id: String, version: Int) = snapshot(id, version).copyWith(ref = type.ref("tenant", id), epoch = 1)
            val batch = (1..BATCH).map { of("s$it", 1) }
            val (first, sent) = CountedMongo.commandsOf { runBlocking { store.saveAll(batch) } }
            first.forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
            sent.assert().containsExactly(CountedMongo.Sent("update", name))
            // A marked document matches no update of the batch: its snapshot is saved alone, which writes over the mark
            // and clears one up to its version with a second write; one above it stays, without one.
            store.markStale(batch[0].ref).assert().isTrue()
            store.save(of("above", 1).copyWith(stateRevision = 2, epoch = 2)).written.assert().isTrue()
            store.save(of("above", 5)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
            val (second, marked) = CountedMongo.commandsOf {
                runBlocking {
                    store.saveAll(listOf(of("s1", 2), of("above", 3).copyWith(stateRevision = 2, epoch = 2)))
                }
            }
            second.assert().containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.WrittenPending)
            marked.map { it.name }.assert().containsExactly("update", "find", "update", "find", "update")
            store.pending(type, 2, limit = 10).map { it.ref }.assert().contains(type.ref("tenant", "above"))
            store.pending(type, 1, limit = 10).map { it.ref }.assert().doesNotContain(batch[0].ref)
            // A refused one meets the key and settles in one majority head read with no write.
            val (third, refused) = CountedMongo.commandsOf {
                runBlocking { store.saveAll(listOf(of("s2", 1), of("s3", 2))) }
            }
            third.assert().containsExactly(SnapshotSaveOutcome.Refused, SnapshotSaveOutcome.Written)
            refused.map { it.name }.assert().containsExactly("update", "find")
            refused[1].readConcern.assert().isEqualTo("majority")
        }

    /** A rollback rewrite lowering `state_revision` at equal epoch before the head-CAS retries and writes. */
    @Test
    fun `a save racing with a rollback rewrite retries and writes instead of answering Refused`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        val v5Rev2 = snapshot("rb-1", 5, aggregate = type).copyWith(stateRevision = 2, epoch = 2)
        store.save(v5Rev2).assert().isEqualTo(SnapshotSaveOutcome.Written)
        val beforeTag = checkNotNull(store.load(v5Rev2.ref)).tag
        val v5Rev1Rebuilt = v5Rev2.copyWith(stateRevision = 1, epoch = 2)
        val v6Rev1 = v5Rev2.copyWith(version = 6, stateRevision = 1, epoch = 2)

        var updates = 0
        heldClears = {
            // Update #1 is fast-path upsert (misses); update #2 is head-CAS MarkStale (raced by rollback rewrite).
            if (++updates == 2) {
                runBlocking { store.rewrite(v5Rev1Rebuilt, beforeTag).assert().isTrue() }
            }
        }
        try {
            MongoSnapshotStore(gatedClient, MongoLogFixture.DATABASE, context)
                .save(v6Rev1).assert().isEqualTo(SnapshotSaveOutcome.Written)
        } finally {
            heldClears = {}
        }
        updates.assert().isGreaterThanOrEqualTo(2)
        val stored = checkNotNull(store.load(v6Rev1.ref))
        stored.version.assert().isEqualTo(6)
        stored.stateRevision.assert().isEqualTo(1)
        stored.epoch.assert().isEqualTo(2)
        stored.staleVersion.assert().isNull()
    }

    @Test
    fun `a batch's snapshot whose state cannot be BSON fails alone`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        val saved = snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"))
        val tooPrecise = snapshot("b", 1).copyWith(
            ref = type.ref("tenant", "b"),
            state = """{"price":1.2345678901234567890123456789012345}""",
        )
        val outcomes = store.saveAll(listOf(saved, tooPrecise))
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        (outcomes[1] as SnapshotSaveOutcome.Failed).cause.assert().isInstanceOf(StorageRefusedException::class.java)
        store.saveAll(listOf(tooPrecise)).single().assert().isInstanceOf(SnapshotSaveOutcome.Failed::class.java)
        store.load(tooPrecise.ref).assert().isNull()
    }

    @Test
    fun `a state beyond the document size limit is refused at save, as a value`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        // The driver refuses it before sending it, with an exception that is no MongoException.
        assertThrownBy<StorageRefusedException> { runBlocking { store.save(saved.copyWith(state = TOO_LARGE)) } }
        store.load(saved.ref).assert().isNull()
        store.save(saved).written.assert().isTrue()
    }

    @Test
    fun `an upsert whose merged document exceeds 16 MiB is refused by the server with code 17420 as a value`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = store(context)
            val type = AggregateType(context, "aggregate")
            val longId = "b".repeat(1000)
            val oversized = snapshot(longId, 1).copyWith(
                ref = type.ref("tenant", longId),
                state = UPSERT_OVER_LIMIT,
            )
            // save: findOneAndUpdate reaches MongoDB and is refused with server code 17420 (#9191).
            val saveRefusal = assertThrownBy<StorageRefusedException> {
                runBlocking { store.save(oversized) }
            }.actual()
            causesOf(saveRefusal).filterIsInstance<MongoException>().single()
                .code.assert().isEqualTo(MongoFailures.UPSERT_TOO_LARGE)
            store.load(oversized.ref).assert().isNull()

            // rewrite never inserts a missing document.
            store.rewrite(oversized, SnapshotTag(1, 0, oversized.schemaFingerprint, null)).assert().isFalse()

            // saveAll: bulkWrite fails that snapshot alone with StorageRefusedException caused by code 17420.
            val saved = snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"))
            val after = snapshot("c", 1).copyWith(ref = type.ref("tenant", "c"))
            val outcomes = store.saveAll(listOf(saved, oversized, after))
            val failed = (outcomes[1] as SnapshotSaveOutcome.Failed).cause as StorageRefusedException
            causesOf(failed).filterIsInstance<MongoException>().single()
                .code.assert().isEqualTo(MongoFailures.UPSERT_TOO_LARGE)
            outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
            outcomes[2].assert().isEqualTo(SnapshotSaveOutcome.Written)
            store.load(saved.ref)?.version.assert().isEqualTo(1)
            store.load(oversized.ref).assert().isNull()
            store.load(after.ref)?.version.assert().isEqualTo(1)
        }

    @Test
    fun `a stored snapshot whose next state makes it exceed 16 MiB is refused by the server with code 17419 as a value`(): Unit =
        runBlocking {
            // The update of a document that is there, which a growing state meets: not the upsert's code (17420).
            val context = MongoLogFixture.newContext()
            val store = store(context)
            val longId = "b".repeat(1000)
            val saved = snapshot(longId, 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", longId))
            store.save(saved).written.assert().isTrue()
            val tag = checkNotNull(store.load(saved.ref)).tag
            val grown = saved.copyWith(version = 2, state = UPSERT_OVER_LIMIT)

            val refusals = listOf(
                assertThrownBy<StorageRefusedException> { runBlocking { store.save(grown) } }.actual(),
                assertThrownBy<StorageRefusedException> { runBlocking { store.rewrite(grown, tag) } }.actual(),
                (store.saveAll(listOf(grown)).single() as SnapshotSaveOutcome.Failed).cause as StorageRefusedException,
            )

            refusals.forEach { refusal ->
                causesOf(refusal).filterIsInstance<MongoException>().single()
                    .code.assert().isEqualTo(UPDATE_TOO_LARGE)
            }
            store.load(saved.ref)?.version.assert().isEqualTo(1)
        }

    @Test
    fun `a batch's snapshot beyond the document size limit fails alone, as a value`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        val saved = snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"))
        val tooLarge = snapshot("b", 1).copyWith(ref = type.ref("tenant", "b"), state = TOO_LARGE)
        val after = snapshot("c", 1).copyWith(ref = type.ref("tenant", "c"))
        val outcomes = store.saveAll(listOf(saved, tooLarge, after))
        (outcomes[1] as SnapshotSaveOutcome.Failed).cause.assert().isInstanceOf(StorageRefusedException::class.java)
        // The others are stored: written, or found written already when saved again alone.
        listOf(outcomes[0], outcomes[2]).forEach { it.assert().isNotInstanceOf(SnapshotSaveOutcome.Failed::class.java) }
        store.load(saved.ref)?.version.assert().isEqualTo(1)
        store.load(tooLarge.ref).assert().isNull()
        store.load(after.ref)?.version.assert().isEqualTo(1)
    }

    @Test
    fun `a batch's snapshot the server refuses fails alone`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        // A validator the operator added refuses version 1000 and above, a refusal of the server per document.
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).runCommand(
            Document("collMod", collection(context)).append("validator", Document("version", Document("\$lt", 1000))),
        )
        val refused = snapshot("big", 1000).copyWith(ref = type.ref("tenant", "big"))
        val saved = snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"))
        val outcomes = store.saveAll(listOf(saved, refused))
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        (outcomes[1] as SnapshotSaveOutcome.Failed).cause.assert().isInstanceOf(MongoWriteException::class.java)
        store.load(saved.ref)?.version.assert().isEqualTo(1)
        store.load(refused.ref).assert().isNull()
    }

    @Test
    fun `a batch writes the same document as a save, field for field, inserted and updated`(): Unit = runBlocking {
        val single = MongoLogFixture.newContext()
        val batch = MongoLogFixture.newContext()
        val saving = store(single)
        val batching = store(batch)
        fun of(context: String, version: Int) =
            snapshot("a", version).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        saving.save(of(single, 1)).written.assert().isTrue()
        batching.saveAll(listOf(of(batch, 1))).single().assert().isEqualTo(SnapshotSaveOutcome.Written)
        // The same fields by name, BSON type and value. Not their order: an upsert's insert takes the filter's fields
        // in an order mongod does not hold between a findAndModify (the save) and a bulk's update (the batch), and no
        // reader depends on it.
        stored(single).assertSameFieldsAs(stored(batch))
        saving.save(of(single, 2)).written.assert().isTrue()
        batching.saveAll(listOf(of(batch, 2))).single().assert().isEqualTo(SnapshotSaveOutcome.Written)
        stored(single).assertSameFieldsAs(stored(batch))
    }

    /** The one snapshot document of [context]'s collection, as stored. */
    private fun stored(context: String): BsonDocument = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(collection(context), BsonDocument::class.java).find().toList().single()

    /** The same fields as [other], of the same BSON types and values. */
    private fun BsonDocument.assertSameFieldsAs(other: BsonDocument) {
        keys.sorted().assert().isEqualTo(other.keys.sorted())
        entries.forEach { (field, value) ->
            value.bsonType.assert().describedAs(field).isEqualTo(other.getValue(field).bsonType)
            value.assert().describedAs(field).isEqualTo(other.getValue(field))
        }
    }

    @Test
    fun `a batch writes field names with dots and dollars as a save does`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        val state = """{"a.b":1,"nested":{"x.y":"${'$'}z","${'$'}literal":2},"text":"${'$'}notAField"}"""
        val batched = snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"), state = state)
        store.saveAll(listOf(batched)).single().assert().isEqualTo(SnapshotSaveOutcome.Written)
        ExactJson.of(checkNotNull(store.load(batched.ref)).state).assert().isEqualTo(ExactJson.of(state))
    }

    @Test
    fun `a snapshot document missing claim_epoch is treated as epoch zero across save, saveAll, pending and rewrite`():
        Unit = runBlocking {
        val context = MongoLogFixture.newContext("missing-epoch")
        val store = store(context)
        val type = AggregateType(context, "aggregate")
        val col = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context))

        val a = snapshot("a", 2, aggregate = type).copyWith(epoch = 0)
        val b = snapshot("b", 2, aggregate = type).copyWith(epoch = 0)
        val c = snapshot("c", 2, aggregate = type).copyWith(epoch = 0)
        store.saveAll(listOf(a, b, c)).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        col.updateMany(Filters.empty(), Updates.unset(MongoSnapshotStore.CLAIM_EPOCH))

        // Load and pending treat absent claim_epoch as 0.
        checkNotNull(store.load(a.ref)).epoch.assert().isEqualTo(0)
        val pending = store.pending(type, epoch = 1, limit = 10)
        pending.map { it.ref.id }.assert().containsExactly("a", "b", "c")
        pending.forEach { it.tag.epoch.assert().isEqualTo(0) }

        // saveAll bulkWrite guard ($not: {$gt: 1}) matches absent claim_epoch.
        store.saveAll(
            listOf(a.copyWith(version = 3, epoch = 1))
        ).single().assert().isEqualTo(SnapshotSaveOutcome.Written)
        checkNotNull(store.load(a.ref)).let {
            it.version.assert().isEqualTo(3)
            it.epoch.assert().isEqualTo(1)
        }

        // Equal-version save at epoch 1 marks absent claim_epoch (0 < 1) stale -> RefusedPending.
        store.save(b.copyWith(version = 2, epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        checkNotNull(store.load(b.ref)).staleVersion.assert().isEqualTo(2)

        // rewrite with tag.epoch == 0 matches absent claim_epoch.
        val tagC = pending.first { it.ref.id == "c" }.tag
        store.rewrite(c.copyWith(epoch = 1), tagC).assert().isTrue()
        checkNotNull(store.load(c.ref)).epoch.assert().isEqualTo(1)
    }

    @Test
    fun `an aggregate type's collection is created the first time it is touched`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        store.createSchema()
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "Order-Line").ref("tenant", "a"))
        store.save(saved).written.assert().isTrue()
        store.save(saved).written.assert().isFalse()
        val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        val unmade = AggregateType(context, "unmade_outdated")
        store.rebuilds.outdated(unmade, "0123456789abcdef").assert().isFalse()
        database.listCollectionNames().toList().assert().doesNotContain(collection(context, unmade.name))
        database.listCollectionNames().toList().assert().contains(collection(context, "order_line"))
        database.getCollection(collection(context, "order_line")).find().first()!!.containsKey("aggregate_name")
            .assert().isFalse()
        MongoLogFixture.bumpFormat(collection(context, "order_line"))
        val reopened = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        assertThrownBy<IllegalStateException> { runBlocking { reopened.load(saved.ref) } }
    }

    private companion object {
        /** What [gatedClient] calls before each write to a table's record: the gated store of the running case. */
        @Volatile
        var heldWrites: () -> Unit = {}

        /** What [gatedClient] calls before each `update` of a snapshot: a batch's write or a settle CAS update. */
        @Volatile
        var heldClears: () -> Unit = {}

        /**
         * A client whose writes to [MongoSnapshotStore.TABLES] each call [heldWrites] first and whose updates of a
         * snapshot call [heldClears]: the driver announces a command on the thread that sends it, before it sends it,
         * and waits while the listener runs.
         */
        val gatedClient: MongoClient by lazy {
            MongoClients.create(
                MongoClientSettings.builder()
                    .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                    .addCommandListener(
                        object : CommandListener {
                            override fun commandStarted(event: CommandStartedEvent) {
                                val target = event.command[event.commandName]
                                    ?.takeIf { it.isString }?.asString()?.value ?: return
                                if (target == MongoSnapshotStore.TABLES) {
                                    if (event.commandName in RECORD_WRITES) heldWrites()
                                } else if (event.commandName == "update") {
                                    heldClears()
                                }
                            }
                        },
                    )
                    .build(),
            )
        }

        val RECORD_WRITES = setOf("insert", "update", "findAndModify")

        const val RACES = 3

        /** A state beyond MongoDB's 16 MiB document size limit. */
        val TOO_LARGE: String = """{"blob":"${"x".repeat(17 * 1024 * 1024)}"}"""

        /**
         * A state whose `$set` document stays under 16 MiB so the driver sends it, while the merged upsert document
         * (with filter key fields) exceeds 16 MiB and triggers server error code 17420 (#9191).
         */
        val UPSERT_OVER_LIMIT: String = """{"blob":"${"x".repeat(16 * 1024 * 1024 - 1_500)}"}"""
        const val BATCH = 20

        /** The server's code of an update whose document would be beyond the size limit. */
        const val UPDATE_TOO_LARGE = 17419
    }
}
