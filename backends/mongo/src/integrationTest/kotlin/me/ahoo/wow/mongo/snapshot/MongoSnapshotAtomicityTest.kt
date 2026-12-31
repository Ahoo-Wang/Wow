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
import com.mongodb.MongoSocketReadException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.result.UpdateResult
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.bson.codecs.configuration.CodecRegistry
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Atomicity and linearizable-read invariants of [MongoSnapshotStore]:
 * - Every save transitions the stored document in one atomic write (no intermediate unmarked or stale-marked window).
 * - Interrupting a lower-epoch save at any write boundary and retrying never leaves the row unmarked or clean-refused.
 * - Control-record reads of `wow_snapshot_table` use `readConcern: linearizable`.
 */
class MongoSnapshotAtomicityTest {
    private fun record(
        type: AggregateType,
        id: String,
        version: Int,
        stateRevision: Int = 1,
        epoch: Int = 1,
    ): SnapshotRecord = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "0123456789abcdef",
        state = """{"v":$version}""",
        firstEventTime = 1L,
        lastEventTime = version.toLong(),
        stateRevision = stateRevision,
        epoch = epoch,
        appendId = "append-$version",
    )

    private fun cuttingClient(prefix: String, failOnNthWrite: Int): MongoClient {
        val real = MongoLogFixture.client
        val writes = AtomicInteger()
        fun beforeWrite() {
            if (writes.incrementAndGet() == failOnNthWrite) {
                throw MongoSocketReadException("cut before write #$failOnNthWrite", ServerAddress(), IOException("cut"))
            }
        }
        return object : MongoClient by real {
            override fun getDatabase(databaseName: String): MongoDatabase =
                CuttingDatabase(real.getDatabase(databaseName), prefix, ::beforeWrite)
        }
    }

    private class CuttingDatabase(
        private val real: MongoDatabase,
        private val prefix: String,
        private val beforeWrite: () -> Unit,
    ) : MongoDatabase by real {
        override fun withCodecRegistry(codecRegistry: CodecRegistry): MongoDatabase =
            CuttingDatabase(real.withCodecRegistry(codecRegistry), prefix, beforeWrite)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoDatabase =
            CuttingDatabase(real.withTimeout(timeout, timeUnit), prefix, beforeWrite)

        override fun withWriteConcern(writeConcern: WriteConcern): MongoDatabase =
            CuttingDatabase(real.withWriteConcern(writeConcern), prefix, beforeWrite)

        override fun withReadPreference(readPreference: ReadPreference): MongoDatabase =
            CuttingDatabase(real.withReadPreference(readPreference), prefix, beforeWrite)

        override fun getCollection(collectionName: String): MongoCollection<Document> {
            val col = real.getCollection(collectionName)
            return if (collectionName.startsWith(prefix)) CuttingCollection(col, beforeWrite) else col
        }
    }

    private class CuttingCollection(
        private val real: MongoCollection<Document>,
        private val beforeWrite: () -> Unit,
    ) : MongoCollection<Document> by real {
        override fun withWriteConcern(writeConcern: WriteConcern) =
            CuttingCollection(real.withWriteConcern(writeConcern), beforeWrite)

        override fun withReadConcern(readConcern: ReadConcern) =
            CuttingCollection(real.withReadConcern(readConcern), beforeWrite)

        override fun withReadPreference(readPreference: ReadPreference) =
            CuttingCollection(real.withReadPreference(readPreference), beforeWrite)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit) =
            CuttingCollection(real.withTimeout(timeout, timeUnit), beforeWrite)

        override fun updateOne(filter: Bson, update: Bson): UpdateResult {
            beforeWrite()
            return real.updateOne(filter, update)
        }

        override fun updateOne(filter: Bson, update: Bson, updateOptions: UpdateOptions): UpdateResult {
            beforeWrite()
            return real.updateOne(filter, update, updateOptions)
        }

        override fun findOneAndUpdate(filter: Bson, update: Bson, options: FindOneAndUpdateOptions): Document? {
            beforeWrite()
            return real.findOneAndUpdate(filter, update, options)
        }

        override fun findOneAndUpdate(filter: Bson, update: List<Bson>, options: FindOneAndUpdateOptions): Document? {
            beforeWrite()
            return real.findOneAndUpdate(filter, update, options)
        }
    }

    @Test
    fun `a reader during a save finds only the row before it or the row after it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("atomic-read")
        val type = AggregateType(context, "aggregate")
        val collection = MongoSnapshotStore.collectionName(context, type.name)
        val observer = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection(type.name) }

        val observed = ArrayList<Pair<Int, Int?>>()
        val targetRef = type.ref("tenant", "lower-epoch")
        var watchingRef = targetRef
        val listening = MongoClients.create(
            MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .addCommandListener(
                    object : CommandListener {
                        override fun commandStarted(event: CommandStartedEvent) {
                            val target = event.command[event.commandName]
                                ?.takeIf { it.isString }?.asString()?.value
                            if (target == collection && event.commandName in setOf("update", "findAndModify")) {
                                runBlocking { observer.load(watchingRef) }?.let {
                                    observed += it.version to it.staleVersion
                                }
                            }
                        }
                    },
                )
                .build(),
        )
        try {
            val saving = MongoSnapshotStore(listening, MongoLogFixture.DATABASE, context)
                .also { it.createCollection(type.name) }

            // 1. Lower-epoch save over v5@epoch=2 -> must never expose v6 with staleVersion == null.
            observer.save(record(type, "lower-epoch", version = 5, epoch = 2))
                .assert().isEqualTo(SnapshotSaveOutcome.Written)
            observed.clear()
            saving.save(record(type, "lower-epoch", version = 6, epoch = 1))
                .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            observed.assert().isNotEmpty()
            observed.forEach { (v, stale) ->
                (v == 5 && stale == null || v == 6 && stale == 6)
                    .assert().describedAs("lower-epoch intermediate state v=$v stale=$stale").isTrue()
            }

            // 2. Mark-clearing save over v1@stale=1 -> must never expose v3 with staleVersion == 1.
            val clearRef = type.ref("tenant", "clear-mark")
            watchingRef = clearRef
            observer.save(record(type, "clear-mark", version = 1, epoch = 1))
                .assert().isEqualTo(SnapshotSaveOutcome.Written)
            observer.markStale(clearRef).assert().isTrue()
            observed.clear()
            saving.save(record(type, "clear-mark", version = 3, epoch = 1))
                .assert().isEqualTo(SnapshotSaveOutcome.Written)
            observed.assert().isNotEmpty()
            observed.forEach { (v, stale) ->
                (v == 1 && stale == 1 || v == 3 && stale == null)
                    .assert().describedAs("mark-clear intermediate state v=$v stale=$stale").isTrue()
            }
        } finally {
            listening.close()
        }
    }

    @Test
    fun `a lower-epoch save cut off before its n-th write leaves the row marked and answers pending on retry`(): Unit =
        runBlocking {
            listOf(1, 2).forEach { cutAt ->
                val context = MongoLogFixture.newContext("cut-$cutAt")
                val type = AggregateType(context, "aggregate")
                val collection = MongoSnapshotStore.collectionName(context, type.name)
                val clean = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                    .also { it.createCollection(type.name) }
                clean.save(record(type, "a", version = 5, epoch = 2))
                    .assert().isEqualTo(SnapshotSaveOutcome.Written)

                val incoming = record(type, "a", version = 6, epoch = 1)
                val cutting = MongoSnapshotStore(cuttingClient(collection, cutAt), MongoLogFixture.DATABASE, context)
                    .also { it.createCollection(type.name) }
                assertThrows<StorageUnavailableException> {
                    runBlocking { cutting.save(incoming) }
                }
                val retryOutcome = clean.save(incoming)
                retryOutcome.assert().describedAs("cutAt=$cutAt").isIn(
                    SnapshotSaveOutcome.WrittenPending,
                    SnapshotSaveOutcome.RefusedPending,
                )
                val stored = checkNotNull(clean.load(incoming.ref))
                stored.version.assert().describedAs("cutAt=$cutAt").isEqualTo(6)
                stored.staleVersion.assert().describedAs("cutAt=$cutAt").isEqualTo(6)
            }
        }

    @Test
    fun `table and first collection use read wow_snapshot_table linearizably`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("lin-table")
        val type = AggregateType(context, "aggregate")
        val setup = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        setup.prepare(type)
        setup.replace(
            type,
            before = null,
            after = SnapshotTable(1, "", 1, rebuilding = false, backfilled = true, fill = SnapshotFill.SUBSCRIPTION),
        ).assert().isTrue()

        val counted = MongoSnapshotStore(CountedMongo.client, MongoLogFixture.DATABASE, context)
        val (table, tableSent) = CountedMongo.commandsOf { runBlocking { counted.table(type) } }
        table.assert().isNotNull()
        val tableFinds = tableSent.filter { it.name == "find" && it.collection == MongoSnapshotStore.TABLES }
        tableFinds.assert().isNotEmpty()
        tableFinds.forEach { it.readConcern.assert().describedAs("table()").isEqualTo("linearizable") }

        val fresh = MongoSnapshotStore(CountedMongo.client, MongoLogFixture.DATABASE, context)
        val (_, firstUseSent) = CountedMongo.commandsOf { runBlocking { fresh.load(type.ref("tenant", "a")) } }
        val firstFinds = firstUseSent.filter { it.name == "find" && it.collection == MongoSnapshotStore.TABLES }
        firstFinds.assert().isNotEmpty()
        firstFinds.forEach { it.readConcern.assert().describedAs("first use").isEqualTo("linearizable") }
    }

    @Test
    fun `a stale mark raised between head read and CAS write survives`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("stale-race")
        val type = AggregateType(context, "aggregate")
        val collection = MongoSnapshotStore.collectionName(context, type.name)
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection(type.name) }
        val ref = type.ref("tenant", "raced")
        store.save(record(type, "raced", version = 1, stateRevision = 2, epoch = 2))
            .assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.markStale(ref).assert().isTrue()

        var updates = 0
        val racing = MongoClients.create(
            MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .addCommandListener(
                    object : CommandListener {
                        override fun commandStarted(event: CommandStartedEvent) {
                            val target = event.command[event.commandName]
                                ?.takeIf { it.isString }?.asString()?.value
                            if (target == collection && event.commandName == "update" && ++updates == 2) {
                                // Raise stale_version to 10 right before the CAS write clears stale=1.
                                runBlocking {
                                    store.save(record(type, "raced", version = 10, stateRevision = 1, epoch = 1))
                                        .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
                                }
                            }
                        }
                    },
                )
                .build(),
        )
        try {
            val racer = MongoSnapshotStore(racing, MongoLogFixture.DATABASE, context)
                .also { it.createCollection(type.name) }
            racer.save(record(type, "raced", version = 3, stateRevision = 2, epoch = 2))
                .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            val stored = checkNotNull(store.load(ref))
            stored.version.assert().isEqualTo(3)
            stored.staleVersion.assert().isEqualTo(10)
        } finally {
            racing.close()
        }
    }
}
