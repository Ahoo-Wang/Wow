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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class EventStreamExporterTest {
    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val orderType = AggregateType("example", "order")
    private val cartType = AggregateType("example", "cart")
    private val log = InMemoryEventLog(4)
    private val nineX = InMemoryNineXEventSource(NineXExample.streams())
    private val target = InMemoryNineXEventTarget(nineX)
    private val checkpoints = InMemoryCheckpointRepository()
    private val reports = mutableListOf<ExportProgress>()
    private val converter = StreamConverter(NineXExample.plan) { NineXExample.IMPORTED_AT }

    private fun exporter(options: ExportOptions = ExportOptions(pageSize = 2), into: NineXEventTarget = target) =
        EventStreamExporter(NineXExample.plan, { log }, into, checkpoints, options, { 1_000L }, { reports += it })

    @BeforeEach
    fun imported(): Unit = runTest {
        val importer = EventStreamImporter(nineX, NineXExample.plan, { log }, InMemoryCheckpointRepository())
        importer.importAll(order)
        importer.importAll(cart)
    }

    private val lastOrder: EventStreamRecord
        get() = converter.convert(NineXExample.stream("order-stream-v4.json"))

    /** V10's first stream after the cut-over: the order received (v5). */
    private val received: EventStreamRecord
        get() = lastOrder.copyWith(
            version = 5,
            commandId = "v10-receive",
            requestId = "v10-receive",
            commandType = "example.order.ReceiptOrder",
            commitTime = lastOrder.commitTime + 10,
            events = listOf(EventRecord("example.order.OrderReceived", 1, "{}")),
        )

    /** V10's own streams after the cut-over: the order [received], and a new cart of two streams. */
    private suspend fun writtenByV10(): List<EventStreamRecord> {
        val firstCart = converter.convert(NineXExample.stream("cart-stream-v1.json"))
        val cartRef = cartType.ref(firstCart.ref.tenantId, "v10-cart")
        val added = firstCart.copyWith(ref = cartRef, commandId = "v10-add", requestId = "v10-add")
        val changed = converter.convert(NineXExample.stream("cart-stream-v3.json"))
            .copyWith(ref = cartRef, version = 2, commandId = "v10-change", requestId = "v10-change")
        return listOf(received, added, changed).onEach {
            log.append(it).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    @Test
    fun `the streams V10 wrote after the cut-over should go back to 9x, and nothing twice`(): Unit = runTest {
        val written = writtenByV10()
        val scan = exporter().scan(NineXExample.CONTEXT)
        scan.passed.assert().isTrue()
        scan.missing.assert().isEqualTo(3)
        scan.streams.assert().isEqualTo(mapOf(cartType to 6L, orderType to 5L))
        scan.render().assert().contains("example: 11 streams up to the heads, 3 not in 9.x")
            .contains("VERDICT example: roll back by export: 3 streams go back to 9.x")
        scan.closedAt.assert().isNull()

        val progress = exporter().export(scan)
        progress.exported.assert().isEqualTo(3)
        progress.already.assert().isEqualTo(8)
        progress.done.assert().isTrue()
        progress.render().assert().contains("3 streams exported to 9.x, 8 already there")
        target.written.map { converter.convert(it).copyWith(appendId = "") }.toSet()
            .assert().isEqualTo(written.map { it.copyWith(appendId = "") }.toSet())
        exporter().verify(scan).all { it.passed }.assert().isTrue()
        exporter().verify(scan).map { it.render() }.assert()
            .contains("EQUAL example-service.order <- example.order: V10 5 streams, 9.x 5 streams")
        checkpoints.load().exportOf(NineXExample.CONTEXT)!!.exported.assert().isEqualTo(3)

        // Again from the checkpoint: nothing left; with --restart: every stream is already there.
        exporter().export(exporter().scan(NineXExample.CONTEXT)).exported.assert().isEqualTo(3)
        target.written.size.assert().isEqualTo(3)
        exporter(ExportOptions(restart = true)).export(exporter().scan(NineXExample.CONTEXT)).also {
            it.exported.assert().isEqualTo(0)
            it.already.assert().isEqualTo(11)
        }
        target.written.size.assert().isEqualTo(3)
    }

    @Test
    fun `a resumed export should write only what V10 appended after its checkpoint`(): Unit = runTest {
        val written = writtenByV10()
        exporter().export(exporter().scan(NineXExample.CONTEXT))
        val shipped = written.first().copyWith(
            version = 6,
            commandId = "v10-again",
            requestId = "v10-again",
            events = listOf(EventRecord("example.order.OrderReceived", 1, "{}")),
        )
        log.append(shipped)
        val again = exporter().export(exporter().scan(NineXExample.CONTEXT))
        again.exported.assert().isEqualTo(4)
        target.written.last().version.assert().isEqualTo(6)
    }

    @Test
    fun `a V10-only type should refuse the export, naming it, before anything is written`(): Unit = runTest {
        log.append(
            lastOrder.copyWith(
                ref = orderType.ref(lastOrder.ref.tenantId, "v10-order"),
                version = 1,
                commandId = "v10-create",
                requestId = "v10-create",
                commandType = "example.order.CreateOrder",
                events = listOf(EventRecord("example.order.OrderCreated", 2, "{}")),
            ),
        )
        val scan = exporter().scan(NineXExample.CONTEXT)
        scan.passed.assert().isFalse()
        scan.problems.assert().isEqualTo(
            mapOf("the V10 event example.order.OrderCreated@2 of example.order has no 9.x event in the map" to 1L),
        )
        scan.render().assert().contains("REFUSED the V10 event example.order.OrderCreated@2")
            .contains("(1 streams, the first committed at ${java.time.Instant.ofEpochMilli(lastOrder.commitTime)})")
        scan.closedAt.assert().isEqualTo(lastOrder.commitTime)
        scan.verdict.assert().isEqualTo(
            "VERDICT example: no rollback by export: the window closed at " +
                "${java.time.Instant.ofEpochMilli(lastOrder.commitTime)}, when V10 first committed a type 9.x cannot read",
        )
        assertThrows<IllegalStateException> { exporter().export(scan) }
        target.written.assert().isEmpty()
    }

    @Test
    fun `a stream 9x holds otherwise should be a conflict`(): Unit = runTest {
        writtenByV10()
        nineX.add(
            NineXExample.stream("order-stream-v4.json").let {
                it.copy(id = "9x-after", version = 5, commandId = "9x-command", requestId = "9x-command")
            },
        )
        val scan = exporter().scan(NineXExample.CONTEXT)
        scan.conflicts.single().assert().contains("v5 is command v10-receive in V10 and command 9x-command")
        scan.render().assert().contains("CONFLICT")
        scan.verdict.assert().isEqualTo("VERDICT example: no rollback by export: 9.x was written after the cut-over")
        scan.passed.assert().isFalse()
    }

    @Test
    fun `9x streams V10 does not hold should make the counts differ`(): Unit = runTest {
        nineX.add(
            NineXExample.stream("cart-stream-v1.json").let {
                it.copy(id = "9x-only", aggregateId = it.aggregateId.copy(id = "9x-cart"))
            }
        )
        val scan = exporter().scan(NineXExample.CONTEXT)
        exporter().export(scan)
        exporter().verify(scan).single { !it.passed }.render().assert()
            .isEqualTo("DIFFERS example-service.cart <- example.cart: V10 4 streams, 9.x 5 streams")
    }

    @Test
    fun `an instance the map excludes stays in 9x and is not counted, while a 9x-only stream still is`(): Unit = runTest {
        val excludedOrder = NineXExample.ORDER_STREAMS.map(NineXExample::stream).map { stream ->
            stream.copy(id = stream.id + "-excluded", aggregateId = stream.aggregateId.copy(id = "excluded-order"))
        }
        val source = InMemoryNineXEventSource(NineXExample.streams() + excludedOrder)
        val plan = NineXExample.planExcluding("excluded-order")
        val v10 = InMemoryEventLog(4)
        val importer = EventStreamImporter(source, plan, { v10 }, InMemoryCheckpointRepository())
        plan.aggregates.keys.forEach { importer.importAll(it) }
        v10.append(received).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val exporter =
            EventStreamExporter(plan, { v10 }, InMemoryNineXEventTarget(source), InMemoryCheckpointRepository())
        val scan = exporter.scan(NineXExample.CONTEXT)
        exporter.export(scan).exported.assert().isEqualTo(1)
        exporter.verify(scan).map { it.render() }.assert().containsExactly(
            "EQUAL example-service.order <- example.order: V10 5 streams, 9.x 5 streams",
            "EQUAL example-service.cart <- example.cart: V10 4 streams, 9.x 4 streams",
        )
        source.add(
            NineXExample.stream("order-stream-v1.json").let {
                it.copy(id = "9x-only", aggregateId = it.aggregateId.copy(id = "9x-order"))
            }
        )
        exporter.verify(scan).first().render().assert()
            .isEqualTo("DIFFERS example-service.order <- example.order: V10 5 streams, 9.x 6 streams")
    }

    @Test
    fun `an aggregate whose every instance the map excludes counts no stream on either side`(): Unit = runTest {
        val plan = NineXExample.planExcluding(NineXExample.stream("order-stream-v1.json").aggregateId.id)
        val v10 = InMemoryEventLog(4)
        val importer = EventStreamImporter(nineX, plan, { v10 }, InMemoryCheckpointRepository())
        plan.aggregates.keys.forEach { importer.importAll(it) }
        val exporter = EventStreamExporter(plan, { v10 }, target, InMemoryCheckpointRepository())
        val scan = exporter.scan(NineXExample.CONTEXT)
        scan.streams.keys.assert().containsExactly(cartType)
        exporter.verify(scan).first { it.aggregate == order }.render().assert()
            .isEqualTo("EQUAL example-service.order <- example.order: V10 0 streams, 9.x 0 streams")
    }

    @Test
    fun `a stream 9x got after the scan should be skipped when it is V10's own, and stop the export otherwise`(): Unit = runTest {
        val written = writtenByV10()
        val scan = exporter().scan(NineXExample.CONTEXT)
        // A run stopped before its checkpoint wrote the received order already.
        target.insert(order, listOf(StreamReverter(NineXExample.plan) { _, _ -> emptyList() }.revert(written.first())))
        exporter().export(scan).also {
            it.exported.assert().isEqualTo(2)
            it.already.assert().isEqualTo(9)
        }

        val other = InMemoryNineXEventTarget(InMemoryNineXEventSource(NineXExample.streams()))
        val racing = object : NineXEventTarget by other {
            override fun insert(aggregate: NineXAggregate, streams: List<NineXStream>): Set<NineXStreamKey> {
                other.insert(aggregate, streams.map { it.copy(id = "${it.id}-9x", commandId = "9x-command") })
                return streams.map { NineXStreamKey(it.aggregateId.id, it.version) }.toSet()
            }
        }
        val fresh = InMemoryCheckpointRepository()
        val exporter = EventStreamExporter(NineXExample.plan, { log }, racing, fresh, ExportOptions())
        assertThrows<MigrationException> { exporter.export(exporter.scan(NineXExample.CONTEXT)) }
            .message.assert().contains("9.x was written since the scan")
    }

    @Test
    fun `a log V10 has not written to since the import should be rolled back by switching back`(): Unit = runTest {
        exporter().scan(NineXExample.CONTEXT).verdict.assert()
            .isEqualTo("VERDICT example: roll back by switching back: 9.x holds every stream V10 holds")
    }

    @Test
    fun `a log holding the context schedule aggregate passes the scan, exports the others and counts none of the job`(): Unit =
        runTest {
            val scheduleType = ScheduleJobs.typeOf(NineXExample.CONTEXT)
            val job1 = lastOrder.copyWith(
                ref = scheduleType.ref("(0)", "nightly"),
                version = 1,
                commandId = "v10-enable-1",
                requestId = "v10-enable-1",
                commandType = ScheduleJobs.ENABLE_JOB,
                events = listOf(EventRecord(ScheduleJobs.JOB_ENABLED, 1, """{"job":"nightly"}""")),
            )
            val job2 = job1.copyWith(
                version = 2,
                commandId = "v10-tick-1",
                requestId = "v10-tick-1",
                commandType = ScheduleJobs.TICK_JOB,
                events = listOf(EventRecord(ScheduleJobs.JOB_TICKED, 1, """{"timer":"tick","slot":1}""")),
            )
            log.append(job1).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.append(job2).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            // With only the schedule aggregate written by V10, 9.x already holds every stream that goes back.
            val beforeDomain = exporter().scan(NineXExample.CONTEXT)
            beforeDomain.passed.assert().isTrue()
            beforeDomain.missing.assert().isEqualTo(0)
            beforeDomain.streams[scheduleType].assert().isEqualTo(2L)
            beforeDomain.render().assert().contains("example.schedule: 2 streams (stay in V10)")
            beforeDomain.verdict.assert()
                .isEqualTo("VERDICT example: roll back by switching back: 9.x holds every stream V10 holds")
            exporter().export(beforeDomain).also {
                it.exported.assert().isEqualTo(0)
                it.already.assert().isEqualTo(8)
            }

            // Beside V10's own domain streams, the schedule streams stay in V10 and are counted in neither exported nor already.
            val written = writtenByV10()
            val scan = exporter(ExportOptions(pageSize = 2, restart = true)).scan(NineXExample.CONTEXT)
            scan.passed.assert().isTrue()
            scan.missing.assert().isEqualTo(3)
            scan.streams.assert().isEqualTo(mapOf(cartType to 6L, orderType to 5L, scheduleType to 2L))
            scan.render().assert()
                .contains("example.schedule: 2 streams (stay in V10)")
                .contains("3 not in 9.x")
                .contains("VERDICT example: roll back by export: 3 streams go back to 9.x")
            scan.closedAt.assert().isNull()

            val progress = exporter(ExportOptions(pageSize = 2, restart = true)).export(scan)
            progress.exported.assert().isEqualTo(3)
            progress.already.assert().isEqualTo(8)
            checkpoints.load().exportOf(NineXExample.CONTEXT)!!.already.assert().isEqualTo(8)
            target.written.map { converter.convert(it).copyWith(appendId = "") }.toSet()
                .assert().isEqualTo(written.map { it.copyWith(appendId = "") }.toSet())
            exporter().verify(scan).all { it.passed }.assert().isTrue()

            exporter(ExportOptions(pageSize = 2, restart = true)).export(exporter().scan(NineXExample.CONTEXT)).also {
                it.exported.assert().isEqualTo(0)
                it.already.assert().isEqualTo(11)
            }
        }

    @Test
    fun `a type of the service without a 9x aggregate still refuses the export`(): Unit = runTest {
        val invoice = lastOrder.copyWith(
            ref = AggregateType(NineXExample.CONTEXT, "invoice").ref(lastOrder.ref.tenantId, "inv-1"),
            version = 1,
            commandId = "v10-invoice",
            requestId = "v10-invoice",
            commandType = "example.invoice.IssueInvoice",
            events = listOf(EventRecord("example.invoice.InvoiceIssued", 1, "{}")),
        )
        log.append(invoice).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val scan = exporter().scan(NineXExample.CONTEXT)
        scan.passed.assert().isFalse()
        scan.problems.assert().isEqualTo(
            mapOf("the V10 aggregate example.invoice has no 9.x aggregate in the map" to 1L),
        )
        assertThrows<IllegalStateException> { exporter().export(scan) }
        target.written.assert().isEmpty()
    }

    @Test
    fun `the options should be checked`() {
        listOf(0, ImportOptions.MAX_PAGE_SIZE + 1).forEach { pageSize ->
            assertThrows<IllegalArgumentException> { ExportOptions(pageSize = pageSize) }.message.assert()
                .isEqualTo("A page holds 1 to 100000 entries, not $pageSize.")
        }
        ExportOptions(pageSize = ImportOptions.MAX_PAGE_SIZE).pageSize.assert().isEqualTo(100_000)
        assertThrows<IllegalArgumentException> { ExportOptions(concurrency = 0) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an export over a tail that waits at a missing entry never reports itself done`(): Unit = runTest {
        writtenByV10()
        val scan = exporter().scan(NineXExample.CONTEXT)
        val (holePartition, head) = scan.heads.entries.first { it.value >= 2L }
        var reachedHole = CompletableDeferred<Unit>()
        val holed = object : EventLog by log {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> {
                if (partition != holePartition) return log.tail(partition, after)
                return flow {
                    log.tail(partition, after).collect { entry ->
                        if (entry.position.sequence < head) {
                            emit(entry)
                        } else {
                            reachedHole.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
            }
        }

        val exporting = async(UnconfinedTestDispatcher(testScheduler)) {
            EventStreamExporter(
                NineXExample.plan,
                { holed },
                target,
                checkpoints,
                ExportOptions(pageSize = 100),
                { 1_000L },
                { reports += it },
            ).export(scan)
        }
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { reachedHole.await() } }
        advanceTimeBy(1.hours)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeoutOrNull(300.milliseconds) { exporting.join() } }.assert().isNull()
        exporting.isCompleted.assert().isFalse()
        reports.none { it.done }.assert().isTrue()
        (checkpoints.load().exportOf(NineXExample.CONTEXT)?.partitions?.get(holePartition) ?: 0L)
            .assert().isLessThan(head)
        exporting.cancelAndJoin()

        reachedHole = CompletableDeferred()
        val scanning = async(UnconfinedTestDispatcher(testScheduler)) {
            EventStreamExporter(NineXExample.plan, { holed }, target, checkpoints, ExportOptions(pageSize = 100))
                .scan(NineXExample.CONTEXT)
        }
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { reachedHole.await() } }
        advanceTimeBy(1.hours)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeoutOrNull(300.milliseconds) { scanning.join() } }.assert().isNull()
        scanning.isCompleted.assert().isFalse()
        scanning.cancelAndJoin()
    }

    @Test
    fun `a scan should refuse two tenants that share an aggregate id across different partitions`(): Unit = runTest {
        val first = converter.convert(NineXExample.stream("cart-stream-v1.json"))
        val tenantA = "tenant-a"
        val refA = cartType.ref(tenantA, "shared-cart")
        val committedA = log.append(first.copyWith(ref = refA, commandId = "cmd-a", requestId = "req-a"))
            as AppendOutcome.Committed
        val probe = InMemoryEventLog(log.partitions)
        val tenantB = (1..100).map { "tenant-b-$it" }.first { candidate ->
            val probeCommitted = probe.append(
                first.copyWith(
                    ref = cartType.ref(candidate, "shared-cart"),
                    commandId = "p-$candidate",
                    requestId = "p-$candidate"
                ),
            ) as AppendOutcome.Committed
            probeCommitted.position.partition != committedA.position.partition
        }
        val refB = cartType.ref(tenantB, "shared-cart")
        val committedB = log.append(first.copyWith(ref = refB, commandId = "cmd-b", requestId = "req-b"))
            as AppendOutcome.Committed
        committedA.position.partition.assert().isNotEqualTo(committedB.position.partition)

        val scan = exporter().scan(NineXExample.CONTEXT)
        scan.passed.assert().isFalse()
        scan.conflicts.single().assert().contains("shared-cart")
    }

    /** Appends to [log] the stream [template] made V10's own at the order [id] of [tenant], at [version]. */
    private suspend fun wrote(
        id: String,
        tenant: String,
        version: Int = 1,
        template: EventStreamRecord = received,
        log: EventLog = this.log,
    ) {
        val request = "$tenant-$id-$version"
        val ref = template.ref.type.ref(tenant, id)
        log.append(template.copyWith(ref = ref, version = version, commandId = request, requestId = request))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private val sharedIdsVerdict = "VERDICT example: no rollback by export: 9.x keeps one instance of an aggregate name " +
        "and id, whatever its tenant or context, and V10 wrote others"

    @Test
    fun `streams of two tenants at one id should refuse the export, both counted and named once`(): Unit = runTest {
        wrote("shared-order", "tenant-a")
        wrote("shared-order", "tenant-b")
        wrote("shared-order", "tenant-b", version = 2)
        val scan = exporter().scan(NineXExample.CONTEXT)
        scan.missing.assert().isEqualTo(3)
        scan.problems.assert().isEmpty()
        scan.conflicted.assert().isEqualTo(2)
        scan.conflicts.single().assert().contains(
            "example.order/tenant-a/shared-order v1",
            "example.order/tenant-b/shared-order v1",
            "9.x keeps one stream of an aggregate name, id and version",
        )
        scan.verdict.assert().isEqualTo(sharedIdsVerdict)
        scan.render().assert().contains("CONFLICT 2 streams in all")
        assertThrows<IllegalStateException> { exporter().export(scan) }
        target.written.assert().isEmpty()
        checkpoints.load().exportOf(NineXExample.CONTEXT).assert().isNull()
    }

    @Test
    fun `aggregates of one name in two contexts should refuse the export of each at an id they share`(): Unit = runTest {
        val otherOrder = AggregateType("other", "order")
        val map = NineXExample.map.let { map ->
            val mapping = map.aggregates.first { it.source() == order }
            map.copy(aggregates = map.aggregates + mapping.copy(from = "other-service.order", to = "$otherOrder"))
        }
        val otherLog = InMemoryEventLog(4)
        val template = received.copyWith(
            ref = otherOrder.ref("(0)", "template"),
            events = listOf(EventRecord("other.order.OrderReceived", 1, "{}")),
        )
        wrote("shared-order", "(0)")
        wrote("shared-order", "(0)", template = template, log = otherLog)
        wrote("other-order", "(0)", template = template, log = otherLog)
        val exporter = EventStreamExporter(
            MigrationPlan(map, NineXExample.manifest),
            { context -> if (context == "other") otherLog else log },
            target,
            checkpoints,
        )
        val scans = exporter.scan(setOf(NineXExample.CONTEXT, "other"))
        scans.map { it.context }.assert().containsExactly(NineXExample.CONTEXT, "other")
        scans.map { it.missing }.assert().containsExactly(1L, 2L)
        scans.forEach { scan ->
            scan.passed.assert().isFalse()
            scan.sharedIds.assert().isTrue()
            scan.conflicted.assert().isEqualTo(1)
            scan.conflicts.single().assert()
                .contains("example.order/(0)/shared-order v1", "other.order/(0)/shared-order v1")
            scan.render().assert().doesNotContain("streams in all")
        }
        // Each line begins with the context's own stream; one context alone shares its id with none.
        scans.map {
            it.conflicts.single().substringBefore(
                "/"
            )
        }.assert().containsExactly("example.order", "other.order")
        exporter.scan("other").passed.assert().isTrue()
    }

    @Test
    fun `an id 9x holds in another tenant or context, or that the map excludes, should be a shared one`(): Unit = runTest {
        val cartId = NineXExample.CART_ID
        val firstCart = converter.convert(NineXExample.stream("cart-stream-v1.json"))
        wrote(cartId, "tenant-b", template = firstCart)
        exporter().scan(NineXExample.CONTEXT).also { scan ->
            scan.missing.assert().isEqualTo(0)
            scan.conflicts.single().assert()
                .contains(
                    "example.cart/tenant-b/$cartId v1 is command tenant-b-$cartId-1 in V10",
                    "of tenant (0) in 9.x"
                )
            scan.passed.assert().isFalse()
            scan.verdict.assert().isEqualTo(sharedIdsVerdict)
        }

        // Another context's stream at the key is never V10's own, even one of the same tenant and command.
        val inContext = InMemoryNineXEventSource(NineXExample.streams())
        inContext.add(
            NineXExample.stream("order-stream-v1.json").let {
                it.copy(
                    id = "other",
                    aggregate = NineXAggregate("other-service", "order"),
                    aggregateId = it.aggregateId.copy(id = "context-order"),
                    commandId = "(0)-context-order-1",
                )
            },
        )
        val v10 = InMemoryEventLog(4)
        wrote("context-order", "(0)", log = v10)
        EventStreamExporter(NineXExample.plan, { v10 }, InMemoryNineXEventTarget(inContext), checkpoints)
            .scan(NineXExample.CONTEXT).also { scan ->
                scan.conflicts.single().assert().contains("of tenant (0), of the context other-service in 9.x")
                scan.verdict.assert().isEqualTo(sharedIdsVerdict)
            }

        // 9.x kept an excluded instance from before the cut-over, so nothing says it was written after it.
        val orderId = NineXExample.stream("order-stream-v1.json").aggregateId.id
        val fresh = InMemoryEventLog(4)
        wrote(orderId, "(0)", log = fresh)
        EventStreamExporter(NineXExample.planExcluding(orderId), { fresh }, target, checkpoints)
            .scan(NineXExample.CONTEXT).also { scan ->
                scan.conflicts.single().assert()
                    .isEqualTo("example.order/(0)/$orderId v1 is excluded by the map and cannot be exported to 9.x")
                scan.verdict.assert().isEqualTo(sharedIdsVerdict)
            }
    }

    @Test
    fun `many shared ids should be counted whole and named up to a limit, the same in memory and spilled`(): Unit = runTest {
        val template = received
        val v10 = InMemoryEventLog(4)
        listOf("tenant-a", "tenant-b").forEach { tenant ->
            (1..50).forEach { id -> (1..30).forEach { wrote("order-$id", tenant, it, template, v10) } }
        }
        val scans = listOf(
            ExportOptions(concurrency = 1) to { PendingStreamKeys() },
            ExportOptions(pageSize = 7) to { PendingStreamKeys(maxInMemory = 4) },
        ).map { (options, keys) ->
            EventStreamExporter(NineXExample.plan, { v10 }, target, checkpoints, options, keys = keys)
                .scan(NineXExample.CONTEXT)
        }
        scans.forEach { scan ->
            scan.conflicted.assert().isEqualTo(3_000)
            scan.conflicts.size.assert().isEqualTo(MappingCheck.LISTED)
            // One line an id, not one a version.
            scan.conflicts.map { it.substringBefore(" ").substringAfterLast("/") }.distinct().size.assert()
                .isEqualTo(MappingCheck.LISTED)
            scan.render().assert().contains("CONFLICT 3000 streams in all")
        }
        scans.first().assert().isEqualTo(scans.last())
    }

    @Test
    fun `many streams 9x holds otherwise should be counted whole and named up to a limit`(): Unit = runTest {
        val template = received
        val first = NineXExample.stream("order-stream-v1.json")
        (10..34).forEach { number ->
            wrote("order-$number", "(0)", template = template)
            nineX.add(
                first.copy(
                    id = "9x-$number",
                    aggregateId = first.aggregateId.copy(id = "order-$number"),
                    commandId = "9x-$number",
                ),
            )
        }
        val scans = listOf(ExportOptions(concurrency = 1), ExportOptions(pageSize = 1)).map { options ->
            exporter(options).scan(NineXExample.CONTEXT)
        }
        scans.forEach { scan ->
            scan.conflicted.assert().isEqualTo(25)
            scan.conflicts.map { it.substringBefore(" ") }.assert()
                .isEqualTo((10..29).map { "example.order/(0)/order-$it" })
            scan.render().assert().contains("CONFLICT 25 streams in all")
            scan.verdict.assert().isEqualTo(
                "VERDICT example: no rollback by export: 9.x was written after the cut-over"
            )
        }
    }

    @Test
    fun `an id of two aggregate names, and the versions of one instance, should go back, scanned again or not`(): Unit = runTest {
        val firstCart = converter.convert(NineXExample.stream("cart-stream-v1.json"))
        wrote("same-id", "tenant-a")
        wrote("same-id", "tenant-a", version = 2)
        wrote("same-id", "tenant-b", template = firstCart)
        val exporter = EventStreamExporter(
            NineXExample.plan,
            { log },
            target,
            checkpoints,
            keys = { PendingStreamKeys(maxInMemory = 2) },
        )
        val scan = exporter.scan(NineXExample.CONTEXT)
        scan.passed.assert().isTrue()
        scan.missing.assert().isEqualTo(3)
        exporter.scan(NineXExample.CONTEXT).assert().isEqualTo(scan)
        exporter.export(scan).exported.assert().isEqualTo(3)
        exporter.verify(scan).all { it.passed }.assert().isTrue()
    }
}
