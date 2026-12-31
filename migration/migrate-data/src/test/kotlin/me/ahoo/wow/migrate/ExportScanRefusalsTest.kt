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

package me.ahoo.wow.migrate

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** What the scan of an export refuses before anything is written: an id the map excludes, a revision it gives another event. */
class ExportScanRefusalsTest {
    private val order = NineXAggregate("example-service", "order")
    private val nineX = InMemoryNineXEventSource(NineXExample.streams())
    private val target = InMemoryNineXEventTarget(nineX)
    private val log = InMemoryEventLog(4)
    private val checkpoints = InMemoryCheckpointRepository()
    private val converter = StreamConverter(NineXExample.plan) { NineXExample.IMPORTED_AT }
    private val first = NineXExample.stream("order-stream-v1.json")
    private val held = nineX.collection("order")

    private fun exporter(plan: MigrationPlan) = EventStreamExporter(plan, { log }, target, checkpoints)

    private suspend fun append(stream: EventStreamRecord) {
        log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    /** V10's first stream of the order [id], which 9.x reads. */
    private fun received(id: String): EventStreamRecord = converter.convert(first).let { stream ->
        stream.copyWith(
            ref = stream.ref.type.ref(stream.ref.tenantId, id),
            commandId = "v10-$id",
            requestId = "v10-$id",
            commandType = "example.order.ReceiptOrder",
            events = listOf(EventRecord("example.order.OrderReceived", 1, "{}")),
        )
    }

    private fun assertNothingWritten() {
        target.written.assert().isEmpty()
        nineX.collection("order").assert().isEqualTo(held)
    }

    @Test
    fun `a stream at an id the map excludes is refused, the very one 9x holds too`(): Unit = runTest {
        // Of the same tenant, context and command as the stream 9.x holds.
        append(converter.convert(first))
        val orderId = first.aggregateId.id
        val excluding = exporter(NineXExample.planExcluding(orderId))
        excluding.scan(NineXExample.CONTEXT).also { scan ->
            scan.passed.assert().isFalse()
            scan.sharedIds.assert().isTrue()
            scan.conflicted.assert().isEqualTo(1)
            scan.missing.assert().isEqualTo(0)
            scan.conflicts.single().assert()
                .isEqualTo("example.order/(0)/$orderId v1 is excluded by the map and cannot be exported to 9.x")
        }
        // Not excluded, it is the one 9.x holds.
        val passed = exporter(NineXExample.plan).scan(NineXExample.CONTEXT)
        passed.passed.assert().isTrue()
        // An export refuses it by itself, whatever the scan said, before a page is written or recorded.
        assertThrows<MigrationException> { excluding.export(passed) }
            .message.assert().contains("example.order/(0)/$orderId v1 is excluded by the map")
        assertNothingWritten()
        checkpoints.load().exportOf(NineXExample.CONTEXT)!!.partitions.assert().isEmpty()
    }

    @Test
    fun `a first stream at an excluded id 9x holds later ones of alone is refused, and the others with it`(): Unit = runTest {
        val second = NineXExample.stream("order-stream-v2.json")
        val headless = second.copy(id = "headless", aggregateId = second.aggregateId.copy(id = "headless-order"))
        val source = InMemoryNineXEventSource(NineXExample.streams() + headless)
        val target = InMemoryNineXEventTarget(source)
        // 9.x holds its second stream and not its first, so no lookup of the first finds a conflict.
        target.stored(order, listOf(1, 2).map { NineXStreamKey("headless-order", it) }).keys
            .assert().containsExactly(NineXStreamKey("headless-order", 2))
        listOf("headless-order", "order-1", "order-2").forEach { append(received(it)) }

        val excluding =
            EventStreamExporter(NineXExample.planExcluding("headless-order"), { log }, target, checkpoints)
        val scan = excluding.scan(NineXExample.CONTEXT)
        scan.passed.assert().isFalse()
        scan.sharedIds.assert().isTrue()
        scan.missing.assert().isEqualTo(2)
        scan.problems.assert().isEmpty()
        scan.conflicts.assert()
            .containsExactly("example.order/(0)/headless-order v1 is excluded by the map and cannot be exported to 9.x")
        assertThrows<IllegalStateException> { excluding.export(scan) }
        target.written.assert().isEmpty()
        checkpoints.load().exportOf(NineXExample.CONTEXT).assert().isNull()
    }

    @Test
    fun `an id the map excludes of another context's aggregate of the name is refused, but for a stream 9x holds`(): Unit = runTest {
        val beside = NineXAggregate("other-service", "order")
        val second = NineXExample.stream("order-stream-v2.json")
        fun stream(id: String, version: Int, aggregate: NineXAggregate) = second.copy(
            id = "$aggregate-$id-$version",
            aggregate = aggregate,
            aggregateId = second.aggregateId.copy(id = id),
            commandId = "9x-$id-$version",
            requestId = "9x-$id-$version",
            version = version,
        )
        // 9.x keeps both contexts' orders in one collection, by id and version: of the excluded ones, the second alone.
        val both = stream("both", 1, order)
        val source = InMemoryNineXEventSource(
            NineXExample.streams() + stream("headless", 2, beside) + stream("both", 2, beside) + both,
        )
        val map = NineXExample.map.let { map ->
            val mapping = map.aggregates.first { it.source() == order }
            map.copy(
                aggregates = map.aggregates + mapping.copy(from = "$beside", to = "other.order"),
                excluded = listOf("headless", "both").map {
                    Exclusion(aggregate = "$beside", reason = "A 9.x defect", stream = it)
                },
            )
        }
        append(received("headless"))
        append(converter.convert(both))
        val target = InMemoryNineXEventTarget(source)
        val scan = EventStreamExporter(MigrationPlan(map, NineXExample.manifest), { log }, target, checkpoints)
            .scan(NineXExample.CONTEXT)
        scan.missing.assert().isEqualTo(0)
        scan.sharedIds.assert().isTrue()
        scan.conflicts.assert().containsExactly(
            "example.order/(0)/headless v1 has an id the map excludes of other-service.order, which 9.x keeps in the " +
                "same collection",
        )
        target.written.assert().isEmpty()
    }

    @Test
    fun `an event of no 9x revision but one a mapping of its own takes is refused`(): Unit = runTest {
        append(received("order-1"))
        val apart = EventMapping("order_received", to = "OrderDelivered", fromRevision = NineXStream.DEFAULT_REVISION)
        val map = NineXExample.map
        val aggregates = map.aggregates.map { if (it.source() == order) it.copy(events = it.events + apart) else it }
        val plan = MigrationPlan(map.copy(aggregates = aggregates), NineXExample.manifest)
        val scan = exporter(plan).scan(NineXExample.CONTEXT)
        scan.problems.assert().isEqualTo(
            mapOf(
                "the V10 event example.order.OrderReceived@1 of example.order has no 9.x revision of order_received " +
                    "that maps back to example.order.OrderReceived@1" to 1L,
            ),
        )
        scan.closedAt.assert().isEqualTo(first.createTime)
        assertNothingWritten()
    }

    @Test
    fun `a stop asked for while the scan merges the keys it spilled ends it there`(): Unit = runTest {
        val single = InMemoryEventLog(1)
        (1..12).forEach { single.append(received("order-$it")) }
        val merging = EventStreamExporter(
            NineXExample.plan,
            { single },
            target,
            checkpoints,
            // Every entry is of one page, asked of once it is read, so the first ask is a merge's.
            running = { false },
            keys = { PendingStreamKeys(maxInMemory = 2) },
        )
        assertThrows<RunStopped> { merging.scan(NineXExample.CONTEXT) }
            .where.assert().contains("comparing the ids of the streams 9.x lacks in [example]")
        assertNothingWritten()
    }
}
