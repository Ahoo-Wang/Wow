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

import com.mongodb.MongoSocketReadTimeoutException
import com.mongodb.ServerAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * A block another node started sealing and stopped partway is disowned by its node when a late append hits a taken
 * position: it stays on `counters.blocks` for a tail to finish sealing across every collection, rather than being
 * stripped by the node's next reservation and stalling every tail at the unsealed remainder.
 */
class MongoAbandonedBlockTest : MongoLogFixtures() {
    @ParameterizedTest(name = "grouped={0}, ownTail={1}")
    @CsvSource("false,true", "false,false", "true,true", "true,false")
    fun `a block whose seal stopped half way is finished by a tail`(grouped: Boolean, ownTail: Boolean): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("abandoned-$grouped-$ownTail")
            val order = AggregateType(ctx, "order")
            val paused = MongoLogFixture.log(1, ctx, aggregates = listOf("order", "zzcart"))

            // Paused node opens block 1..256 listing both order and zzcart and writes sequence 1.
            val first = stream("a", 1, aggregate = order)
            (paused.append(first) as AppendOutcome.Committed).position.sequence.assert().isEqualTo(1L)

            // Another node opens a block past 1..256 and begins sealing 1..256 in order, stopping after 2..100.
            val foreign = stream("b", 1, aggregate = order)
            partiallySealBlockOne(ctx, foreign)

            // Paused node wakes up and appends (alone or in a group): hits taken position 2, abandons block 1..256,
            // and reserves a fresh block past 257 without stripping block 1..256 from counters.blocks.
            val expectedIds = mutableListOf(first.ref.id, foreign.ref.id)
            expectedIds += appendAfterPartialSeal(paused, order, grouped)

            val inspector = SealNode(MongoLogFixture.client, ctx, "inspector")
            inspector.blocks().any { it.from == 1L }.assert()
                .describedAs("abandoned partially-sealed block must stay listed on counters.blocks").isTrue()

            // Either the paused node's own tail or another node's tail finishes sealing 1..256 and delivers everything.
            val reader = if (ownTail) {
                paused
            } else {
                MongoEventLog(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    ctx,
                    1,
                )
            }
            val delivered = tailed(reader, expectedIds.size)
            delivered.map { it.stream.ref.id }.assert().containsExactlyElementsOf(expectedIds)
            delivered.zipWithNext { a, b -> (a.position.sequence < b.position.sequence).assert().isTrue() }

            inspector.blocks().any { it.from == 1L }.assert()
                .describedAs("sealed block must leave counters.blocks once finished").isFalse()
            assertBlockFullyCovered(ctx, listOf("order", "zzcart"))
        }

    private suspend fun partiallySealBlockOne(
        ctx: String,
        foreign: me.ahoo.wow.spi.log.EventStreamRecord,
    ) = coroutineScope {
        val partialDone = CompletableDeferred<Unit>()
        val cutOnce = AtomicBoolean(false)
        val failingClient = faulty(
            many = { documents, write ->
                val isSeal = documents.size == MongoEventLog.BLOCK.toInt() &&
                    documents.firstOrNull()?.getString(MongoEventLog.GAP) == MongoEventLog.GAP_SEALED
                if (isSeal && cutOnce.compareAndSet(false, true)) {
                    write(documents.subList(1, PARTIAL_SEAL_END))
                    partialDone.complete(Unit)
                    throw MongoSocketReadTimeoutException("seal cut short", ServerAddress(), IOException("cut"))
                }
                write(documents)
            },
        )
        val sealer = MongoEventLog(failingClient, MongoLogFixture.DATABASE, ctx, 1)
        (sealer.append(foreign) as AppendOutcome.Committed).position.sequence
            .assert().isEqualTo(MongoEventLog.BLOCK + 1)

        val tailing = launch(Dispatchers.IO) {
            runCatching { sealer.tail(0).take(2).toList() }
        }
        withTimeout(TAIL_TIMEOUT_MS) { partialDone.await() }
        tailing.cancelAndJoin()
    }

    private suspend fun appendAfterPartialSeal(
        paused: MongoEventLog,
        order: AggregateType,
        grouped: Boolean,
    ): List<String> = if (grouped) {
        val batch = listOf(
            Append.of(stream("c1", 1, aggregate = order)),
            Append.of(stream("c2", 1, aggregate = order)),
        )
        val outcomes = paused.appendAll(batch)
        outcomes.forEach { outcome ->
            val committed = outcome as AppendOutcome.Committed
            (committed.position.sequence > MongoEventLog.BLOCK + 1).assert().isTrue()
        }
        batch.map { it.stream.ref.id }
    } else {
        val third = stream("c", 1, aggregate = order)
        val committed = paused.append(third) as AppendOutcome.Committed
        (committed.position.sequence > MongoEventLog.BLOCK + 1).assert().isTrue()
        listOf(third.ref.id)
    }

    private fun assertBlockFullyCovered(ctx: String, aggregates: List<String>) {
        val db = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        aggregates.forEach { agg ->
            val count = db.getCollection(collection(ctx, agg))
                .countDocuments(
                    Document(
                        MongoEventLog.ID,
                        Document("\$gte", MongoEventLog.positionId(0, 1L))
                            .append("\$lte", MongoEventLog.positionId(0, MongoEventLog.BLOCK)),
                    ),
                )
            count.assert().describedAs("$agg must hold all ${MongoEventLog.BLOCK} sequences of block 1")
                .isEqualTo(MongoEventLog.BLOCK)
        }
    }

    @Test
    fun `a stream in flight in the block's other collection is delivered`(): Unit = runBlocking {
        val ctx = MongoLogFixture.newContext("inflight-cart")
        val order = AggregateType(ctx, "order")
        val cart = AggregateType(ctx, "cart")
        val seedLog = MongoLogFixture.log(1, ctx, aggregates = listOf("order", "cart"))

        val cartEntered = CompletableDeferred<Unit>()
        val releaseCart = CompletableDeferred<Unit>()
        val held = AtomicBoolean(false)
        val pausedClient = faulty(
            insert = { doc, write ->
                val isCartStream = doc.getString(MongoEventLog.GAP) == null &&
                    doc.getString("aggregate_id") == "cart-inflight"
                if (isCartStream && held.compareAndSet(false, true)) {
                    cartEntered.complete(Unit)
                    runBlocking { releaseCart.await() }
                }
                write()
            },
        )
        val paused = MongoEventLog(pausedClient, MongoLogFixture.DATABASE, ctx, 1)

        val first = stream("o1", 1, aggregate = order)
        (paused.append(first) as AppendOutcome.Committed).position.sequence.assert().isEqualTo(1L)

        // Start a cart append at sequence 2 and hold it before insertOne reaches MongoDB.
        val cartJob = async(Dispatchers.IO) {
            paused.append(stream("cart-inflight", 1, aggregate = cart))
        }
        withTimeout(TAIL_TIMEOUT_MS) { cartEntered.await() }

        // Partially seal sequence 3..10 in order (so order's next append at sequence 3 hits a taken position).
        val orderCol = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(collection(ctx, "order"))
        orderCol.insertMany(
            (3L..10L).map { seq ->
                Document(MongoEventLog.ID, MongoEventLog.positionId(0, seq))
                    .append(MongoEventLog.PARTITION, 0)
                    .append(MongoEventLog.SEQUENCE, seq)
                    .append(MongoEventLog.GAP, MongoEventLog.GAP_SEALED)
                    .append(MongoEventLog.GAP_NODE, "other")
            },
        )

        // Append to order: allocates sequence 3, hits taken position, abandons block 1..256, retries in a new block.
        val after = stream("o2", 1, aggregate = order)
        paused.append(after).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        // Release and await the held cart insert at sequence 2 BEFORE forcing another reservation: even after every
        // allocated sequence in block 1..256 has settled, the abandoned block must remain listed on counters.blocks.
        releaseCart.complete(Unit)
        cartJob.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val exact = stream("o3", 1, aggregate = order)
        withContext(ExecutionLease.NOT_HELD) {
            paused.append(exact).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        SealNode(MongoLogFixture.client, ctx, "inspector").blocks().any { it.from == 1L }.assert()
            .describedAs("abandoned block must stay listed after in-flight cart stream settles and next block reserves")
            .isTrue()

        val delivered = tailed(seedLog, 4)
        delivered.map { it.stream.ref.id }.assert()
            .containsExactlyInAnyOrder("o1", "cart-inflight", "o2", "o3")
    }

    @Test
    fun `nodes that pause under seals that stop lose and stall nothing`(): Unit = runBlocking {
        val seed = 42L
        val ctx = MongoLogFixture.newContext("random-abandon-$seed")
        val partitions = 8
        val order = AggregateType(ctx, "order")
        val cart = AggregateType(ctx, "cart")
        MongoLogFixture.log(partitions, ctx, aggregates = listOf("order", "cart"))

        val takenPositions = AtomicInteger()
        val cutSeals = AtomicInteger()
        val nodes = listOf(
            MongoEventLog(countingTakenClient(takenPositions), MongoLogFixture.DATABASE, ctx, partitions),
            MongoEventLog(halfCuttingClient(cutSeals), MongoLogFixture.DATABASE, ctx, partitions),
            MongoEventLog(countingTakenClient(takenPositions), MongoLogFixture.DATABASE, ctx, partitions),
        )
        val committedByPartition = List(partitions) { ArrayList<String>() }
        runPauseRounds(nodes, order, cart, committedByPartition, cutSeals, seed)
        (cutSeals.get() > 0).assert()
            .describedAs("randomized run must cut at least one seal short").isTrue()
        (takenPositions.get() > 0).assert()
            .describedAs("randomized run must exercise abandon() on partially sealed blocks").isTrue()
        verifyAllPartitionsDelivered(ctx, partitions, committedByPartition, seed)
    }

    private fun countingTakenClient(takenPositions: AtomicInteger) = faulty(
        insert = { doc, write ->
            try {
                write()
            } catch (failure: com.mongodb.MongoWriteException) {
                if (doc.getString(MongoEventLog.GAP) == null && failure.code == DUPLICATE_KEY) {
                    takenPositions.incrementAndGet()
                }
                throw failure
            }
        },
        many = { docs, write ->
            try {
                write(docs)
            } catch (failure: com.mongodb.MongoBulkWriteException) {
                if (docs.firstOrNull()?.getString(MongoEventLog.GAP) == null &&
                    failure.writeErrors.any { it.code == DUPLICATE_KEY }
                ) {
                    takenPositions.incrementAndGet()
                }
                throw failure
            }
        },
    )

    private fun halfCuttingClient(cutSeals: AtomicInteger) = AtomicInteger().let { sealAttempts ->
        faulty(
            many = { documents, write ->
                val isSeal = documents.size == MongoEventLog.BLOCK.toInt() &&
                    documents.firstOrNull()?.getString(MongoEventLog.GAP) == MongoEventLog.GAP_SEALED
                if (isSeal && sealAttempts.getAndIncrement() % 2 == 0) {
                    val prefix = 2 + (sealAttempts.get() * 17) % (MongoEventLog.BLOCK.toInt() - 3)
                    runCatching { write(documents.subList(0, prefix)) }
                    cutSeals.incrementAndGet()
                    throw MongoSocketReadTimeoutException("random seal cut", ServerAddress(), IOException("cut"))
                }
                write(documents)
            },
        )
    }

    private suspend fun runPauseRounds(
        nodes: List<MongoEventLog>,
        order: AggregateType,
        cart: AggregateType,
        committedByPartition: List<MutableList<String>>,
        cutSeals: AtomicInteger,
        seed: Long,
    ) = coroutineScope {
        val partitions = committedByPartition.size
        val sequence = AtomicInteger()
        // 4 rounds across 8 partitions: paused nodes revisit partitions after nodes[1] cuts half of seals short,
        // exercising both single appends and size-2 group appends (MongoLogGroupAppender) on both collections.
        repeat(4) { round ->
            (0 until partitions).map { partition ->
                async(Dispatchers.IO) {
                    val rng = Random(seed + round * 31L + partition)
                    val node = nodes[(partition % 2) * 2]
                    val type = if (rng.nextBoolean()) cart else order
                    val batchSize = if (round % 2 == 0) 1 else 2
                    val streams = List(batchSize) {
                        stream(idForPartition(type, partition, partitions, sequence), 1, aggregate = type)
                    }
                    val outcomes = if (streams.size == 1) {
                        listOf(node.append(streams.single()))
                    } else {
                        node.appendAll(streams.map { Append.of(it) })
                    }
                    streams.zip(outcomes).forEach { (s, outcome) ->
                        if (outcome is AppendOutcome.Committed) {
                            synchronized(committedByPartition[outcome.position.partition]) {
                                committedByPartition[outcome.position.partition] += s.ref.id
                            }
                        }
                    }
                }
            }.awaitAll()
            // Node 1 appends past open blocks and tails past the stall grace so partial seals land on open blocks.
            val cutsBefore = cutSeals.get()
            val tailJobs = (0 until partitions).map { partition ->
                launch(Dispatchers.IO) {
                    val s = stream(idForPartition(order, partition, partitions, sequence), 1, aggregate = order)
                    val out = nodes[1].append(s)
                    if (out is AppendOutcome.Committed) {
                        synchronized(committedByPartition[out.position.partition]) {
                            committedByPartition[out.position.partition] += s.ref.id
                        }
                    }
                    runCatching {
                        withTimeout(MongoEventLog.STALL_GRACE.inWholeMilliseconds * 2) {
                            nodes[1].tail(partition).collect {
                                if (cutSeals.get() > cutsBefore) return@collect
                            }
                        }
                    }
                }
            }
            for (job in tailJobs) job.join()
        }
    }

    private fun idForPartition(
        type: AggregateType,
        partition: Int,
        partitions: Int,
        sequence: AtomicInteger,
    ): String {
        while (true) {
            val candidate = "p$partition-${sequence.incrementAndGet()}"
            if (Partitioner.partitionOf(type.ref("tenant", candidate), partitions) == partition) return candidate
        }
    }

    private suspend fun verifyAllPartitionsDelivered(
        ctx: String,
        partitions: Int,
        committedByPartition: List<List<String>>,
        seed: Long,
    ) = coroutineScope {
        val reader = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, partitions)
        (0 until partitions).map { partition ->
            async(Dispatchers.IO) {
                val expected = committedByPartition[partition]
                val entries: List<LogEntry> = withTimeout(TAIL_TIMEOUT_MS) {
                    reader.tail(partition).take(expected.size).toList()
                }
                entries.map { it.stream.ref.id }.assert()
                    .describedAs("seed=$seed partition=$partition")
                    .containsExactlyInAnyOrderElementsOf(expected)
                entries.zipWithNext { a, b -> (a.position.sequence < b.position.sequence).assert().isTrue() }
            }
        }.awaitAll()
    }

    private companion object {
        const val PARTIAL_SEAL_END = 100
        const val DUPLICATE_KEY = 11000
    }
}
