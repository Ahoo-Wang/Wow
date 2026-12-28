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
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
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
 * 1. On a `mongos`, a tail read is one `find` of the counter (in a causal session to record its operation time), then
 *    one session-free `find` of each log collection (so idle polls carry no `afterClusterTime`), and no aggregation
 *    (#11591). One stepping over a final seal placeholder whose block is off the counter's list then sends exactly one
 *    confirming `find` to each log collection in that same causal session (`lsid`) with `readConcern: majority` and
 *    `afterClusterTime`, and zero when no such placeholder is stepped over — under `ddl: auto`, `ddl: validate`,
 *    `ddl: none`, and `sharding: none`.
 * 2. When a seam hides a committed stream from the main read's `find` of its collection (simulating a log shard whose
 *    new primary after failover serves a majority snapshot older than the counter shard's), the confirming read finds
 *    and delivers the committed stream instead of stepping over it.
 * 3. On a replica set, stepping over a final seal placeholder sends no confirming read.
 *
 * What it does not reproduce directly: a real shard failover lag window between two shards in `cluster.sh` is timing
 * dependent and cannot be triggered deterministically; the lagging shard snapshot is simulated by the filter seam on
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
            val logs = logsOf(context)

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
                recorded.finds().first().collection.assert().isEqualTo(counters)
                recorded.confirmations().assert().isEmpty()

                // 2. Reading past sequence 1 steps over the final sealed block 2..block.to -> exactly one confirmation.
                recorded.clear()
                val stepped = reader.reads.read(0, first)
                stepped.entries.map { it.stream.ref.id }.assert().containsExactly("o-2")
                val main = recorded.finds().first()
                main.collection.assert().isEqualTo(counters)
                main.readConcernLevel.assert().isEqualTo("majority")
                main.afterClusterTime.assert().isNull()
                main.sessionId.assert().isNotNull()
                recorded.windows().map { it.collection }.assert().containsExactlyInAnyOrderElementsOf(logs)
                recorded.confirmations().map { it.collection }.assert().containsExactlyInAnyOrderElementsOf(logs)
                // The counter (in session, no afterClusterTime), each collection's window (outside session, no
                // afterClusterTime), then each one's confirmation (same session, with afterClusterTime).
                recorded.finds().drop(1).assert()
                    .containsExactlyElementsOf(recorded.windows() + recorded.confirmations())
                recorded.windows().forEach { find ->
                    find.readConcernLevel.assert().isEqualTo("majority")
                    find.afterClusterTime.assert().isNull()
                }
                recorded.confirmations().forEach { find ->
                    find.readConcernLevel.assert().isEqualTo("majority")
                    find.afterClusterTime.assert().isNotNull()
                    find.sessionId.assert().isEqualTo(main.sessionId)
                }
                recorded.aggregates().assert().isEmpty()

                // 3. Reading past afterBlock (caught up, no sealed placeholders) -> zero confirmations.
                recorded.clear()
                reader.reads.read(0, afterBlock).entries.assert().isEmpty()
                recorded.finds().map { it.collection }.assert().containsExactlyInAnyOrderElementsOf(logs + counters)
                recorded.confirmations().assert().isEmpty()

                // 4. MongoEventLog built under ddl: validate / ddl: none / sharding: none still detects mongos.
                assertConfirmsUnderNonAutoOptions(recorded, context, logs, first)
            }
        }

    private suspend fun assertConfirmsUnderNonAutoOptions(
        recorded: RecordedClient,
        context: String,
        logs: List<String>,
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
            assertConfirmed(recorded, logs)
        }
    }

    /** Each of [logs] was asked to confirm once, with majority and causally after the main read. */
    private fun assertConfirmed(recorded: RecordedClient, logs: List<String>) {
        val confirmations = recorded.confirmations()
        confirmations.map { it.collection }.assert().containsExactlyInAnyOrderElementsOf(logs)
        confirmations.forEach { confirm ->
            confirm.readConcernLevel.assert().isEqualTo("majority")
            confirm.afterClusterTime.assert().isNotNull()
        }
        recorded.aggregates().assert().isEmpty()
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
            primary = client::electedPrimary,
        )
    }

    @Test
    fun `on a mongos a committed stream hidden from the main read is found by the confirming read and delivered`(): Unit =
        runBlocking {
            assumeTrue(MongoLogFixture.sharded, "Runs on a sharded cluster: -Dwow-test.mongo.url of a mongos.")
            val context = MongoLogFixture.newContext("sharded-seam")
            val order = AggregateType(context, ORDER)
            val refund = AggregateType(context, REFUND)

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
                val laggingClient = hidingFromMainRead(recorded.client, aggregateId = "r-1")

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
                assertConfirmed(recorded, logsOf(context))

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
            recorded.finds().first().collection.assert().isEqualTo(counters)
            recorded.finds().drop(1).assert().isEqualTo(recorded.windows())
            recorded.windows().map { it.collection }.assert().containsExactlyInAnyOrderElementsOf(logsOf(context))
            recorded.finds().forEach { find ->
                find.readConcernLevel.assert().isEqualTo("majority")
                find.afterClusterTime.assert().isNull()
            }
            recorded.aggregates().assert().isEmpty()
        }
    }

    /** The log collections of [context]'s two types. */
    private fun logsOf(context: String): List<String> =
        listOf(ORDER, REFUND).map { MongoNames.of(MongoEventLog.PREFIX, context, it) }

    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    /** A read of the counters or of a log collection, [confirming] when it asks for streams alone, by their `version`. */
    private data class RecordedRead(
        val name: String,
        val collection: String,
        val confirming: Boolean,
        val readConcernLevel: String?,
        val afterClusterTime: BsonTimestamp?,
        val sessionId: String?,
    )

    private class RecordedClient(
        val client: MongoClient,
        private val commands: ConcurrentLinkedQueue<RecordedRead>,
    ) : AutoCloseable {
        fun clear() = commands.clear()

        fun aggregates(): List<RecordedRead> = commands.filter { it.name == "aggregate" }

        /** The finds sent, in order: the counters', then the log collections'. */
        fun finds(): List<RecordedRead> = commands.filter { it.name == "find" }

        /** The main reads' finds of the log collections. */
        fun windows(): List<RecordedRead> = finds().filter { !it.confirming && it.collection.startsWith(LOGS) }

        /** The confirming reads' finds of the log collections. */
        fun confirmations(): List<RecordedRead> = finds().filter { it.confirming }

        override fun close() = client.close()
    }

    private fun recordedClient(): RecordedClient {
        val recorded = ConcurrentLinkedQueue<RecordedRead>()
        val listener = object : CommandListener {
            override fun commandStarted(event: CommandStartedEvent) {
                val target = event.command[event.commandName]?.takeIf { it.isString }?.asString()?.value ?: return
                if (event.commandName !in READS || !(target.startsWith(COUNTERS) || target.startsWith(LOGS))) {
                    return
                }
                val rc = event.command["readConcern"]?.takeIf { it.isDocument }?.asDocument()
                recorded += RecordedRead(
                    name = event.commandName,
                    collection = target,
                    confirming = event.command["filter"]?.asDocument()?.let { confirms(it) } ?: false,
                    readConcernLevel = rc?.get("level")?.takeIf { it.isString }?.asString()?.value,
                    afterClusterTime = rc?.get("afterClusterTime")?.takeIf { it.isTimestamp }?.asTimestamp(),
                    sessionId = event.command["lsid"]?.takeIf { it.isDocument }?.asDocument()?.toJson(),
                )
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
     * Wraps [real] so that the main tail read's `find` of a log collection runs on the real server inside its real
     * session (advancing cluster and operation time) without the stream of [aggregateId], as a shard whose majority
     * does not hold it yet would answer; the confirming `find`, which asks for a `version`, is left untouched.
     */
    private fun hidingFromMainRead(real: MongoClient, aggregateId: String): MongoClient {
        val visible = Filters.ne(MongoEventLog.AGGREGATE_ID, aggregateId)
        return object : MongoClient by real {
            override fun getDatabase(databaseName: String): MongoDatabase =
                HidingDatabase(real.getDatabase(databaseName), visible)
        }
    }

    private class HidingDatabase(
        private val real: MongoDatabase,
        private val visible: Bson,
    ) : MongoDatabase by real {
        override fun withCodecRegistry(codecRegistry: CodecRegistry): MongoDatabase =
            HidingDatabase(real.withCodecRegistry(codecRegistry), visible)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoDatabase =
            HidingDatabase(real.withTimeout(timeout, timeUnit), visible)

        override fun withWriteConcern(writeConcern: WriteConcern): MongoDatabase =
            HidingDatabase(real.withWriteConcern(writeConcern), visible)

        override fun withReadPreference(readPreference: ReadPreference): MongoDatabase =
            HidingDatabase(real.withReadPreference(readPreference), visible)

        override fun getCollection(collectionName: String): MongoCollection<Document> {
            val collection = real.getCollection(collectionName)
            return if (collectionName.startsWith(LOGS)) HidingLog(collection, visible) else collection
        }
    }

    private class HidingLog(
        private val real: MongoCollection<Document>,
        private val visible: Bson,
    ) : MongoCollection<Document> by real {
        override fun withReadConcern(readConcern: ReadConcern): MongoCollection<Document> =
            HidingLog(real.withReadConcern(readConcern), visible)

        override fun withWriteConcern(writeConcern: WriteConcern): MongoCollection<Document> =
            HidingLog(real.withWriteConcern(writeConcern), visible)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoCollection<Document> =
            HidingLog(real.withTimeout(timeout, timeUnit), visible)

        override fun find(filter: Bson): FindIterable<Document> = real.find(seen(filter))

        override fun find(clientSession: ClientSession, filter: Bson): FindIterable<Document> =
            real.find(clientSession, seen(filter))

        private fun seen(filter: Bson): Bson = if (confirms(filter)) filter else Filters.and(filter, visible)
    }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"
        const val COUNTERS = "wow_log_partition__"
        const val LOGS = "wow_log__"
        val READS = setOf("find", "aggregate")

        /** Whether [filter] is a confirming read's: it asks for streams alone, `{version: {$exists: true}}`. */
        fun confirms(filter: Bson): Boolean =
            "\"${MongoEventLog.VERSION}\": {\"\$exists\"" in filter.toBsonDocument().toJson()
    }
}
