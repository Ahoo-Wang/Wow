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

package me.ahoo.wow.cocache

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/** The owner's sink: each commit's state, as its view at its version, a deleting commit as a tombstone. */
class StateViewSinkTest {
    private val backend = InMemoryBackend()
    private val runtime = runtimeOn(backend)
    private val caches = StateViewCaches(CoCacheFactory(runtime)) { error("no miss is read") }
    private val sink = StateViewSink(OrderView::class.java, caches.writerOf(OrderView::class.java), null, EPOCH_CLOCK)
    private val key = StateKey("t", "o-1")

    @AfterEach
    fun close() {
        runtime.close()
    }

    private fun recordOf(
        version: Int,
        state: String?,
        deleted: Boolean = false,
        schemaFingerprint: String = "f",
    ): StateEventRecord = StateEventRecord.of(
        ref = ORDER.ref("t", "o-1"),
        version = version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Change",
        commitTime = 0,
        events = listOf(StateEventPayload.of("Changed", 1, WowJson.mapper.readTree("{}"))),
        state = state?.let { PublishedState.of(version, schemaFingerprint, WowJson.mapper.readTree(it)) },
        deleted = deleted,
        appendId = "append-$version",
    )

    @Test
    fun `each commit should write its state, a later delivery of an older one nothing`() = runBlocking<Unit> {
        sink.write(listOf(recordOf(1, """{"item":"book","quantity":1}"""), recordOf(2, """{"item":"pen","added":1}""")))
        caches.of<OrderView>().get(key).assert().isEqualTo(OrderView("pen"))
        sink.write(listOf(recordOf(1, """{"item":"book"}""")))
        caches.of<OrderView>().get(key).assert().isEqualTo(OrderView("pen"))
    }

    @Test
    fun `a deleting commit should write a tombstone that a redelivered older commit does not undo`() =
        runBlocking<Unit> {
            sink.write(listOf(recordOf(1, """{"item":"book"}"""), recordOf(2, null, deleted = true)))
            caches.of<OrderView>().get(key).assert().isNull()
            sink.write(listOf(recordOf(1, """{"item":"book"}""")))
            caches.of<OrderView>().get(key).assert().isNull()
            sink.toString().assert().contains("wow.shop.order")
        }

    @Test
    fun `a record without its state should fail the write`() {
        assertThrownBy<IllegalStateException> { runBlocking { sink.write(listOf(recordOf(1, null))) } }
    }

    @Test
    fun `states written for a lifetime of their own should be read as written`() = runBlocking<Unit> {
        val writer = caches.writerOf(OrderView::class.java, Duration.ofMinutes(5))
        StateViewSink(OrderView::class.java, writer, null, EPOCH_CLOCK).write(
            listOf(
                recordOf(1, """{"item":"book"}"""),
                recordOf(2, null, deleted = true),
                recordOf(3, """{"item":"pen"}""")
            ),
        )
        caches.of<OrderView>().get(key).assert().isEqualTo(OrderView("pen"))
        writer.delete(key, 4).assert().isTrue()
        caches.of<OrderView>().get(key).assert().isNull()
    }

    @StateView("shop.order")
    data class OrderViewWithExtra(val item: String, val quantity: Int? = null, val secretTag: String? = null)

    @Test
    fun `a sink with a mismatched schema fingerprint evicts instead of writing truncated or unmasked data`() =
        runBlocking<Unit> {
            val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
            coEvery { snapshots.state("o-1") } returns rawStateOf(
                "o-1",
                2,
                """{"item":"pen","secretTag":"******"}""",
            )
            runtimeOn(backend).use { node ->
                val nodeCaches = StateViewCaches(CoCacheFactory(node)) { queryApiOf(snapshots) }
                val sink10 = StateViewSink(
                    OrderView::class.java,
                    nodeCaches.writerOf(OrderView::class.java),
                    mask = null,
                    clock = EPOCH_CLOCK,
                    schemaFingerprint = "fp-10.0",
                )
                // Version 1 matches 10.0's schema fingerprint and is cached.
                sink10.write(listOf(recordOf(1, """{"item":"book"}""", schemaFingerprint = "fp-10.0")))
                nodeCaches.of<OrderView>().get(key).assert().isEqualTo(OrderView("book"))

                // Version 2 was committed by 10.1 (different fingerprint, adding a newly @Sensitive field).
                // The 10.0 sink must NOT write raw/truncated v2 and lock version 2; it evicts stale v1 instead.
                sink10.write(
                    listOf(
                        recordOf(
                            2,
                            """{"item":"pen","secretTag":"raw-secret"}""",
                            schemaFingerprint = "fp-10.1",
                        ),
                    ),
                )
                // A 10.1 reader misses (stale v1 was evicted), loads properly-masked v2 from the 10.1 owner,
                // and caches version 2 cleanly without being blocked by a locked version barrier.
                runtimeOn(backend).use { reader11 ->
                    val v11 = StateViewCaches(CoCacheFactory(reader11)) { queryApiOf(snapshots) }
                        .of<OrderViewWithExtra>()
                    v11.get(key).assert().isEqualTo(OrderViewWithExtra("pen", secretTag = "******"))
                }
                // Replaying version 1 from 10.0 does not overwrite version 2.
                sink10.write(listOf(recordOf(1, """{"item":"book"}""", schemaFingerprint = "fp-10.0")))
                nodeCaches.of<OrderView>().get(key).assert().isEqualTo(OrderView("pen"))
            }
        }

    data class Placed(val item: String)
    data class Priced(val item: String, val quantity: Int = 0)
    data class Order(var item: String = "", var quantity: Int? = null)

    private val newer = aggregate<Order>("shop", "order") {
        initial { Order() }
        evolve<Priced>("shop.order.OrderPlaced") {
            item = it.item
            quantity = it.quantity
        }
    }

    /** What an older node makes of a newer node's event in [log], whose `quantity` it does not know. */
    private suspend fun olderSnapshotOf(log: InMemoryEventLog, ref: AggregateRef): SnapshotRecord {
        val older = aggregate<Order>("shop", "order") {
            initial { Order() }
            evolve<Placed>("shop.order.OrderPlaced") { item = it.item }
        }
        val codec = EventCodec()
        val state = checkNotNull(Kernel(log, codec).stateAt(older, ref, 1))
        return codec.snapshotOf(
            older,
            ref,
            codec.stateText(state.state),
            state.version,
            state.scope,
            1,
            1,
            appendId = "append-1",
            access = emptyMap(),
            leftOut = state.leftOut,
        )
    }

    /** Neither the record an older node publishes nor the snapshot it wrote is what a reader of the cache gets. */
    @Test
    fun `a state computed without a field of its events is evicted, and the read after it is the log's`() =
        runBlocking<Unit> {
            val ref = ORDER.ref("t", "o-1")
            val log = InMemoryEventLog(partitions = 1)
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = 1,
                    commandId = "c-1",
                    requestId = "r-1",
                    commandType = "shop.order.Place",
                    commitTime = 1,
                    events = listOf(EventRecord("shop.order.OrderPlaced", 1, """{"item":"book","quantity":7}""")),
                    scope = Scope.NONE,
                    appendId = "append-1",
                ),
            )
            val row = olderSnapshotOf(log, ref)
            val rows = InMemorySnapshotStore().apply { save(row) }
            val reads = KernelStateReads(
                ModelRegistry(listOf(newer)),
                mapOf("shop" to KernelStateReads.ContextReads(Kernel(log), rows)),
            )
            val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
            coEvery { snapshots.state("o-1") } coAnswers {
                val read = checkNotNull(reads.latest(ref))
                rawStateOf("o-1", read.version, read.state.toString())
            }
            runtimeOn(backend).use { node ->
                val nodeCaches = StateViewCaches(CoCacheFactory(node)) { queryApiOf(snapshots) }
                val writer = nodeCaches.writerOf(OrderView::class.java)
                StateViewSink(
                    OrderView::class.java,
                    writer,
                    null,
                    EPOCH_CLOCK,
                    EventCodec().stateSchemaFingerprint(newer),
                )
                    .write(listOf(recordOf(1, row.state, schemaFingerprint = row.schemaFingerprint)))
                nodeCaches.of<OrderView>().get(key).assert().isEqualTo(OrderView("book", 7))
            }
        }

    @Test
    fun `auto-configured sinks enforce the manifest state fingerprint on incoming records`() = runBlocking<Unit> {
        val shop = shopManifest()
        val context = shop.contexts.single()
        val aggregate = context.aggregates.single()
        val fingerprinted = shop.copyWith(
            contexts = listOf(
                context.copyWith(
                    aggregates = listOf(
                        aggregate.copyWith(state = aggregate.state.copyWith(fingerprint = "fp-10.0")),
                    ),
                ),
            ),
        )
        val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
        coEvery { snapshots.state("o-1") } returns rawStateOf("o-1", 2, """{"item":"from-10.1"}""")
        runtimeOn(backend).use { node ->
            val nodeCaches = StateViewCaches(CoCacheFactory(node)) { queryApiOf(snapshots) }
            val autoSink = WowCoCacheAutoConfiguration.sinksByTypeOf(
                publish = listOf("shop.order"),
                ttl = HOUR,
                manifest = fingerprinted,
                views = mapOf(ORDER to OrderView::class.java),
                caches = nodeCaches,
                masks = PayloadMasks(fingerprinted),
                clock = EPOCH_CLOCK,
            ).getValue(ORDER)
            // Matching fingerprint writes into cache.
            autoSink.write(listOf(recordOf(1, """{"item":"book"}""", schemaFingerprint = "fp-10.0")))
            nodeCaches.of<OrderView>().get(key).assert().isEqualTo(OrderView("book"))
            // Mismatched fingerprint evicts stale v1 so readers load v2 from owner instead of reading truncated/stale state.
            autoSink.write(listOf(recordOf(2, """{"item":"truncated"}""", schemaFingerprint = "fp-10.1")))
            nodeCaches.of<OrderView>().get(key).assert().isEqualTo(OrderView("from-10.1"))
            // A subsequent mismatched fingerprint still evicts without repeating the one-time warning.
            coEvery { snapshots.state("o-1") } returns rawStateOf("o-1", 3, """{"item":"from-10.2"}""")
            autoSink.write(listOf(recordOf(3, """{"item":"truncated-again"}""", schemaFingerprint = "fp-10.2")))
            nodeCaches.of<OrderView>().get(key).assert().isEqualTo(OrderView("from-10.2"))
        }
    }
}
