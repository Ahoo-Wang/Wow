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

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.BsonTimestamp
import org.bson.Document
import org.bson.codecs.configuration.CodecRegistry
import org.bson.conversions.Bson
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * Sharded-cluster causal confirmation before stepping over a final seal placeholder (#7619).
 *
 * What this suite proves on the sharded cluster (`test/mongo-cluster/cluster.sh test sharded`):
 * 1. On a `mongos`, a tail read stepping over a final seal placeholder whose block is off the counter's list sends
 *    exactly one confirming `aggregate` over the log collections in the same causal session (`lsid`) with
 *    `readConcern: majority` and `afterClusterTime`, and zero confirming reads when no such placeholder is stepped
 *    over — under `ddl: auto`, `ddl: validate`, `ddl: none`, and `sharding: none`.
 * 2. When a seam drops a committed stream from the main read's cursor (simulating a log shard whose new primary after
 *    failover serves a majority snapshot older than the counter shard's), the confirming read finds and delivers the
 *    committed stream instead of stepping over it.
 * 3. On a replica set, stepping over a final seal placeholder sends no confirming read.
 *
 * What it does not reproduce directly: a real shard failover lag window between two shards in `cluster.sh` is timing
 * dependent and cannot be triggered deterministically; the lagging shard snapshot is simulated by the cursor seam on
 * the main read while the causal session, `afterClusterTime`, and confirming read run against the live `mongos`.
 */
class MongoShardedSealTailTest : MongoLogFixtures() {
    @Test
    fun `on a mongos stepping over a final seal placeholder sends one causal majority confirmation and none otherwise`(): Unit =
        runBlocking {
            assumeTrue(MongoLogFixture.sharded, "Runs on a sharded cluster: -Dwow-test.mongo.url of a mongos.")
            val context = MongoLogFixture.newContext("sharded-seal")
            val order = AggregateType(context, ORDER)
            val counters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
            val orders = MongoNames.of(MongoEventLog.PREFIX, context, ORDER)

            val writer = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
            val first = writer.sequenceOf(stream("o-1", 1, aggregate = order))
            val sealer = SealNode(MongoLogFixture.client, context, "sealer")
            val block = sealer.blocks().single()
            sealer.placeholders.seal(0, block)
            sealer.blocks().assert().isEmpty()

            // A fresh stream after the sealed block, handed off so its remainder closes cleanly and no beyond-probe runs.
            val secondWriter = MongoLogFixture.log(1, context)
            val afterBlock = secondWriter.sequenceOf(stream("o-2", 1, aggregate = order))
            secondWriter.handedOff(0)

            recordedClient().use { recorded ->
                val reader = SealNode(recorded.client, context, "reader")
                // Warm the registry cache before counting read commands.
                reader.reads.read(0, afterBlock)

                // 1. Reading sequence 1 alone (no final sealed placeholder stepped over): zero confirmations.
                recorded.clear()
                tailReadsOf(recorded.client, context, counters, tailBatch = 1)
                    .read(0, 0).entries.map { it.stream.ref.id }.assert().containsExactly("o-1")
                recorded.aggregates().map { it.collection }.assert().containsExactly(counters)

                // 2. Reading past sequence 1 steps over the final sealed block 2..block.to -> exactly one confirmation.
                recorded.clear()
                val stepped = reader.reads.read(0, first)
                stepped.entries.map { it.stream.ref.id }.assert().containsExactly("o-2")
                val reads = recorded.aggregates()
                reads.assert().hasSize(2)
                val (main, confirm) = reads
                main.collection.assert().isEqualTo(counters)
                main.readConcernLevel.assert().isEqualTo("majority")
                main.afterClusterTime.assert().isNull()
                confirm.collection.assert().isEqualTo(orders)
                confirm.readConcernLevel.assert().isEqualTo("majority")
                confirm.afterClusterTime.assert().isNotNull()
                confirm.sessionId.assert().isNotNull().isEqualTo(main.sessionId)

                // 3. Reading past afterBlock (caught up, no sealed placeholders) -> zero confirmations.
                recorded.clear()
                reader.reads.read(0, afterBlock).entries.assert().isEmpty()
                recorded.aggregates().map { it.collection }.assert().containsExactly(counters)

                // 4. MongoEventLog built under ddl: validate / ddl: none / sharding: none still detects mongos.
                assertConfirmsUnderNonAutoOptions(recorded, context, orders, first)
            }
        }

    private suspend fun assertConfirmsUnderNonAutoOptions(
        recorded: RecordedClient,
        context: String,
        orders: String,
        first: Long,
    ) {
        listOf(
            MongoEventLogOptions(ddl = Ddl.VALIDATE, sharding = MongoSharding.AUTO),
            MongoEventLogOptions(ddl = Ddl.NONE, sharding = MongoSharding.NONE),
        ).forEach { options ->
            val log = MongoEventLog(recorded.client, MongoLogFixture.DATABASE, context, 1, options = options)
            recorded.clear()
            val delivered = withTimeout(TAIL_TIMEOUT_MS) { log.tail(0, first).take(1).toList() }
            delivered.map { it.stream.ref.id }.assert().containsExactly("o-2")
            val confirmed = recorded.aggregates().filter { it.collection == orders }
            confirmed.assert().hasSize(1)
            confirmed.single().readConcernLevel.assert().isEqualTo("majority")
            confirmed.single().afterClusterTime.assert().isNotNull()
        }
    }

    private fun tailReadsOf(
        client: MongoClient,
        context: String,
        counters: String,
        tailBatch: Int,
    ): MongoTailReads {
        val database = client.getDatabase(MongoLogFixture.DATABASE)
        val countersCol = database.getCollection(counters)
        val registry = database.getCollection(MongoEventLog.REGISTRY)
        val collections = MongoLogCollections(
            client,
            database,
            registry,
            context,
            1,
            counters,
            Ddl.AUTO,
            sharded = true,
            MongoEventLogOptions().appendTimeout.inWholeMilliseconds,
        ).also { it.register() }
        return MongoTailReads(
            client,
            countersCol.withReadConcern(ReadConcern.MAJORITY),
            collections,
            MongoSequencer(countersCol.withWriteConcern(WriteConcern.MAJORITY), "reader", MongoEventLog.BLOCK, 1),
            MongoLogDocuments(context),
            tailBatch,
            registry.withReadConcern(ReadConcern.MAJORITY),
            context,
            DoneBlocks(),
            mongos = true,
        )
    }

    @Test
    fun `on a mongos a committed stream hidden from the main read is found by the confirming read and delivered`(): Unit =
        runBlocking {
            assumeTrue(MongoLogFixture.sharded, "Runs on a sharded cluster: -Dwow-test.mongo.url of a mongos.")
            val context = MongoLogFixture.newContext("sharded-seam")
            val order = AggregateType(context, ORDER)
            val refund = AggregateType(context, REFUND)
            val orders = MongoNames.of(MongoEventLog.PREFIX, context, ORDER)

            // Write o-1 in order (seq 1) and r-1 in refund (seq 2), then seal the block so order holds GAP_SEALED at
            // seq 2 while refund keeps r-1 at seq 2, and the block leaves the counter's list.
            val writer = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
            val first = writer.sequenceOf(stream("o-1", 1, aggregate = order))
            val hidden = writer.sequenceOf(stream("r-1", 1, aggregate = refund))
            val sealer = SealNode(MongoLogFixture.client, context, "sealer")
            val block = sealer.blocks().single()
            sealer.placeholders.seal(0, block)
            sealer.blocks().assert().isEmpty()

            recordedClient().use { recorded ->
                val laggingClient = hidingFromMainRead(recorded.client) { doc ->
                    doc.getString(MongoEventLog.AGGREGATE_ID) == "r-1"
                }

                // Control check: without sharded confirmation (mongos = false), the seam hides r-1 and steps over it.
                val unconfirmed = SealNode(laggingClient, context, "unconfirmed", mongos = false)
                val skipped = unconfirmed.reads.read(0, first)
                skipped.entries.assert().isEmpty()
                skipped.through.assert().isGreaterThanOrEqualTo(hidden)

                // With sharded confirmation (mongos = true), the confirming read recovers and delivers r-1.
                val reader = SealNode(laggingClient, context, "reader", mongos = true)
                recorded.clear()
                val recovered = reader.reads.read(0, first)
                recovered.entries.map { it.position.sequence to it.stream.ref.id }.assert()
                    .containsExactly(hidden to "r-1")
                val confirm = recorded.aggregates().single { it.collection == orders }
                confirm.readConcernLevel.assert().isEqualTo("majority")
                confirm.afterClusterTime.assert().isNotNull()

                // End-to-end through MongoEventLog.tail under ddl: none (no sharding DDL, still detects mongos).
                val tailLog = MongoEventLog(
                    laggingClient,
                    MongoLogFixture.DATABASE,
                    context,
                    1,
                    options = MongoEventLogOptions(ddl = Ddl.NONE, sharding = MongoSharding.NONE),
                )
                val tailed = withTimeout(TAIL_TIMEOUT_MS) { tailLog.tail(0, first).take(1).toList() }
                tailed.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(hidden to "r-1")
            }
        }

    @Test
    fun `on a replica set stepping over a final seal placeholder sends no confirmation`(): Unit = runBlocking {
        assumeFalse(MongoLogFixture.sharded, "Runs on a replica set.")
        val context = MongoLogFixture.newContext("rs-seal")
        val order = AggregateType(context, ORDER)
        val counters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)

        val writer = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = writer.sequenceOf(stream("o-1", 1, aggregate = order))
        val sealer = SealNode(MongoLogFixture.client, context, "sealer")
        val block = sealer.blocks().single()
        sealer.placeholders.seal(0, block)
        sealer.blocks().assert().isEmpty()

        recordedClient().use { recorded ->
            val reader = SealNode(recorded.client, context, "reader")
            // Warm registry.
            reader.reads.read(0, block.to)

            recorded.clear()
            val stepped = reader.reads.read(0, first)
            stepped.through.assert().isEqualTo(block.to)
            recorded.aggregates().map { it.collection }.assert().containsExactly(counters)
        }
    }

    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    private data class RecordedAggregate(
        val collection: String,
        val readConcernLevel: String?,
        val afterClusterTime: BsonTimestamp?,
        val sessionId: String?,
    )

    private class RecordedClient(
        val client: MongoClient,
        private val commands: ConcurrentLinkedQueue<RecordedAggregate>,
    ) : AutoCloseable {
        fun clear() = commands.clear()

        fun aggregates(): List<RecordedAggregate> = commands.toList()

        override fun close() = client.close()
    }

    private fun recordedClient(): RecordedClient {
        val recorded = ConcurrentLinkedQueue<RecordedAggregate>()
        val listener = object : CommandListener {
            override fun commandStarted(event: CommandStartedEvent) {
                if (event.commandName != "aggregate") {
                    return
                }
                val target = event.command["aggregate"]?.takeIf { it.isString }?.asString()?.value
                if (target != null) {
                    val rc = event.command["readConcern"]?.takeIf { it.isDocument }?.asDocument()
                    val level = rc?.get("level")?.takeIf { it.isString }?.asString()?.value
                    val afterClusterTime = rc?.get("afterClusterTime")?.takeIf { it.isTimestamp }?.asTimestamp()
                    val lsid = event.command["lsid"]?.takeIf { it.isDocument }?.asDocument()?.toJson()
                    recorded += RecordedAggregate(target, level, afterClusterTime, lsid)
                }
            }
        }
        val client = MongoClients.create(
            MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .addCommandListener(listener)
                .build(),
        )
        return RecordedClient(client, recorded)
    }

    /**
     * Wraps [real] so the main tail read (`aggregate` on `wow_log_partition__*`) executes on the real server inside
     * its real session (advancing cluster and operation time) and then drops documents matching [hide] from the
     * cursor, leaving confirming reads on aggregate log collections untouched.
     */
    private fun hidingFromMainRead(real: MongoClient, hide: (Document) -> Boolean): MongoClient =
        object : MongoClient by real {
            override fun getDatabase(databaseName: String): MongoDatabase =
                HidingDatabase(real.getDatabase(databaseName), hide)
        }

    private class HidingDatabase(
        private val real: MongoDatabase,
        private val hide: (Document) -> Boolean,
    ) : MongoDatabase by real {
        override fun withCodecRegistry(codecRegistry: CodecRegistry): MongoDatabase =
            HidingDatabase(real.withCodecRegistry(codecRegistry), hide)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoDatabase =
            HidingDatabase(real.withTimeout(timeout, timeUnit), hide)

        override fun withWriteConcern(writeConcern: WriteConcern): MongoDatabase =
            HidingDatabase(real.withWriteConcern(writeConcern), hide)

        override fun withReadPreference(readPreference: ReadPreference): MongoDatabase =
            HidingDatabase(real.withReadPreference(readPreference), hide)

        override fun getCollection(collectionName: String): MongoCollection<Document> {
            val collection = real.getCollection(collectionName)
            return if (collectionName.startsWith("wow_log_partition__")) {
                HidingCounters(collection, hide)
            } else {
                collection
            }
        }
    }

    private class HidingCounters(
        private val real: MongoCollection<Document>,
        private val hide: (Document) -> Boolean,
    ) : MongoCollection<Document> by real {
        override fun withReadConcern(readConcern: ReadConcern): MongoCollection<Document> =
            HidingCounters(real.withReadConcern(readConcern), hide)

        override fun withWriteConcern(writeConcern: WriteConcern): MongoCollection<Document> =
            HidingCounters(real.withWriteConcern(writeConcern), hide)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoCollection<Document> =
            HidingCounters(real.withTimeout(timeout, timeUnit), hide)

        override fun aggregate(pipeline: List<Bson>): AggregateIterable<Document> =
            HidingAggregateIterable(real.aggregate(pipeline), hide)

        override fun aggregate(clientSession: ClientSession, pipeline: List<Bson>): AggregateIterable<Document> =
            HidingAggregateIterable(real.aggregate(clientSession, pipeline), hide)
    }

    private class HidingAggregateIterable(
        private val real: AggregateIterable<Document>,
        private val hide: (Document) -> Boolean,
    ) : AggregateIterable<Document> by real {
        override fun iterator(): MongoCursor<Document> {
            val filtered = real.into(ArrayList()).filterNot(hide).iterator()
            return object : MongoCursor<Document> {
                override fun close() = Unit

                override fun hasNext(): Boolean = filtered.hasNext()

                override fun next(): Document = filtered.next()

                override fun remove() = throw UnsupportedOperationException()

                override fun available(): Int = 0

                override fun tryNext(): Document? = if (filtered.hasNext()) filtered.next() else null

                override fun getServerCursor() = null

                override fun getServerAddress() = error("unused")
            }
        }
    }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"
    }
}
