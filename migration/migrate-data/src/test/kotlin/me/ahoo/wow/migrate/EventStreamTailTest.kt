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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class EventStreamTailTest : EventStreamImporterFixtures() {
    @Test
    fun `the tail imports what 9x committed after the import, and new instances`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val source = InMemoryNineXEventSource(streams.filter { it.version <= 2 })
        now = streams.first().createTime
        importer(source).importAll(order)
        streams.filter { it.version > 2 }.forEach(source::add)
        val created = copyOf(streams.first(), "late", createTime = streams.last().createTime + 1)
        source.add(created)
        now = created.createTime
        importer(source).tailOnce(order).also {
            it.imported.assert().isEqualTo(3)
        }
        checkpoints.load().of(order)!!.tailedTo.assert().isEqualTo(created.createTime)
        importer(source).tailOnce(order).imported.assert().isEqualTo(0)
    }

    @Test
    fun `a stream stamped ahead of the tool's clock takes no later pass past what 9x commits (#10688)`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val source = InMemoryNineXEventSource(listOf(first))
        now = first.createTime
        importer(source).importAll(order)
        // A 9.x node whose clock ran a day ahead committed it.
        source.add(copyOf(first, "ahead", createTime = now + DAY))
        importer(source).tailOnce(order).imported.assert().isEqualTo(1)

        // Committed now, by a right clock, longer after that pass than the look-back reaches.
        now += HOUR
        source.add(copyOf(first, "now", createTime = now))
        importer(source).tailOnce(order).also {
            it.imported.assert().isEqualTo(1)
            it.skipped.assert().describedAs("the first, in the look-back, and the one stamped ahead").isEqualTo(2)
        }
        checkpoints.load().of(order)!!.tailedTo.assert().isEqualTo(now)
        // An import run again reads on from where the tail stands, and so does the final pass.
        now += HOUR
        source.add(copyOf(first, "import", createTime = now))
        importer(source).importAll(order).imported.assert().isEqualTo(1)
        source.add(copyOf(first, "final", createTime = now))
        importer(source, ImportOptions(lookbackMillis = 0)).tailOnce(order).imported.assert().isEqualTo(1)
        // Once its time has come, the tail passes it as any other.
        now += DAY
        source.add(copyOf(first, "after", createTime = now))
        importer(source).tailOnce(order).imported.assert().isEqualTo(1)
        checkpoints.load().of(order)!!.tailedTo.assert().isEqualTo(now)
    }

    @Test
    fun `a tail an earlier version took ahead of its clock reads again from the import's start (#10688)`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val source = InMemoryNineXEventSource(listOf(first))
        val start = first.createTime
        now = start
        importer(source).importAll(order)
        now = start + 2 * HOUR
        val ahead = checkpoints.load().of(order)!!.copy(tailedTo = start + DAY, tailedAt = now)
        listOf<suspend (EventStreamImporter) -> ImportProgress>(
            { it.importAll(order) },
            { it.tailOnce(order) },
        ).forEachIndexed { run, pass ->
            checkpoints.update { it.with(order, ahead) }
            // Committed while the tail stood a day ahead: no pass has read it.
            source.add(copyOf(first, "unread-$run", createTime = start + HOUR))
            pass(importer(source)).imported.assert().isEqualTo(1)
        }
        checkpoints.load().of(order)!!.tailedTo.assert().isEqualTo(start + HOUR)
    }

    @Test
    fun `the tail skips with one log read an instance whose latest stream the log already holds`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val source = InMemoryNineXEventSource(streams)
        now = streams.last().createTime + 1
        importer(source).importAll(order)
        // A look-back over the whole history reads every stream again: each is already there.
        importer(source, ImportOptions(lookbackMillis = now)).tailOnce(order).also {
            it.imported.assert().isEqualTo(0)
            it.skipped.assert().isEqualTo(streams.size.toLong())
            it.instances.assert().isEqualTo(1)
        }
        // A page a stream: the instance spans the pages, each page after the first meets it reached already, and
        // each of its streams is skipped by its own read.
        importer(source, ImportOptions(pageSize = 1, lookbackMillis = now)).tailOnce(order).also {
            it.imported.assert().isEqualTo(0)
            it.skipped.assert().isEqualTo(streams.size.toLong())
        }
        // Another command at the latest version is not the 9.x stream: the instance is imported, which stops on it.
        source.add(streams.last().copy(id = "other", version = streams.size + 1, commandId = "c-x", requestId = "c-x"))
        importer(source, ImportOptions(lookbackMillis = now)).tailOnce(order).imported.assert().isEqualTo(1)
    }

    @Test
    fun `the tail brings an instance up to date when it meets a later stream first`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val source = InMemoryNineXEventSource(streams.take(1))
        now = streams.first().createTime + 1
        importer(source).importAll(order)
        // Versions 2 and 3 committed before the window the tail scans; version 4 inside it, so it is met first.
        streams.drop(1).dropLast(1).forEach { source.add(it.copy(createTime = 0)) }
        source.add(streams.last())
        importer(source, ImportOptions(lookbackMillis = 0)).tailOnce(order).imported.assert().isEqualTo(3)
        log.read(AggregateRef(NineXExample.orderModel.type, "(0)", streams.first().aggregateId.id)).toList()
            .map { it.version }.assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `the tail imports an instance from its lowest version in the page, whatever the commit times say`(): Unit =
        runTest {
            val streams = NineXExample.streams().filter { it.aggregate == order }
            val source = InMemoryNineXEventSource(streams.take(2))
            now = streams.first().createTime + 1
            importer(source).importAll(order)
            // Versions 3 and 4 committed in the same millisecond, 4 read first: the page holds the instance out of order.
            val at = streams.last().createTime
            source.add(streams[2].copy(id = "b-3", createTime = at))
            source.add(streams[3].copy(id = "a-4", createTime = at))
            now = at + 1
            importer(source).tailOnce(order).imported.assert().isEqualTo(2)
            // A page a stream: version 4 is held, so skipped; version 3, in the next page, is behind what is reached.
            importer(source, ImportOptions(pageSize = 1, lookbackMillis = now)).tailOnce(order).also {
                it.imported.assert().isEqualTo(0)
                it.skipped.assert().isEqualTo(3)
            }
            log.read(AggregateRef(NineXExample.orderModel.type, "(0)", streams.first().aggregateId.id)).toList()
                .map { it.version }.assert().containsExactly(1, 2, 3, 4)
        }

    @Test
    fun `a stream visible after the tail's cursor passed it is read again, under steady writes`(): Unit =
        runTest {
            val first = NineXExample.stream("order-stream-v1.json")
            val start = first.createTime
            val written = (1..WRITES).map { copyOf(first, "written-$it", createTime = start + it * TICK) }
            // Committed between the fifth and the sixth, it becomes visible only once the tail's cursor is past it.
            val late = copyOf(first, "late", createTime = start + 5 * TICK + TICK / 2)
            // The tool's clock goes on with 9.x's: behind it, each pass would read all again and need no look-back.
            val source = SteadyWrites(InMemoryNineXEventSource(listOf(first)), written, late) { now = it }
            val options = ImportOptions(pageSize = 1, concurrency = 1, lookbackMillis = 10 * TICK)
            now = start
            importer(source, options).importAll(order)
            // The tail's passes as `tail` runs them, while 9.x commits a stream at each page the tail reads, four
            // look-backs long; then one more.
            var passes = 0
            while (source.writing) {
                val committedTo = now
                importer(source, options).tailOnce(order)
                checkpoints.load().of(order)!!.tailedTo.assert().isEqualTo(committedTo)
                passes++
            }
            importer(source, options).tailOnce(order)
            // It became visible within the look-back of its commit time, which is what the look-back covers.
            source.lateDelay!!.assert().isLessThan(options.lookbackMillis)
            log.read(NineXExample.orderModel.type.ref("(0)", "late")).toList().map { it.version }.assert()
                .containsExactly(1)
            (written + first).forEach { stream ->
                log.read(NineXExample.orderModel.type.ref("(0)", stream.aggregateId.id)).toList().size.assert()
                    .isEqualTo(1)
            }
            // Each pass ends at the latest stream committed when it starts, so the tail saves its checkpoint, and
            // goes on to the next aggregate, while 9.x writes.
            passes.assert().isGreaterThan(1)
        }

    /**
     * A 9.x store under steady writes: each read by commit time first commits the next of [written], telling
     * [committed] its time; [late], committed early, becomes visible only at the first read whose cursor is past its
     * commit time, [lateDelay] after it.
     */
    private class SteadyWrites(
        private val nineX: InMemoryNineXEventSource,
        written: List<NineXStream>,
        private val late: NineXStream,
        private val committed: (Long) -> Unit,
    ) : NineXEventSource by nineX {
        private val pending = ArrayDeque(written)
        private var committedTo = 0L
        var lateDelay: Long? = null
            private set
        val writing: Boolean
            get() = pending.isNotEmpty()

        override fun committedSince(
            aggregate: NineXAggregate,
            from: Long,
            after: NineXPosition?,
            limit: Int,
            until: NineXPosition?,
            excluded: Set<String>,
        ): List<NineXStream> {
            pending.removeFirstOrNull()?.let {
                nineX.add(it)
                committedTo = it.createTime
                committed(committedTo)
            }
            if (lateDelay == null && after != null && after.createTime > late.createTime) {
                nineX.add(late)
                lateDelay = committedTo - late.createTime
            }
            return nineX.committedSince(aggregate, from, after, limit, until, excluded)
        }
    }

    @Test
    fun `a stream the tail brings in whose request id and first rewrite are taken is imported once`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val source = InMemoryNineXEventSource(
            listOf(
                copyOf(first, "order-a").copy(id = "s1", requestId = "r"),
                copyOf(first, "order-b").copy(id = "s2", requestId = "r#s3"),
            ),
        )
        now = first.createTime
        importer(source).importAll(order).rewritten.assert().isEqualTo(0)
        now += 1
        source.add(copyOf(first, "order-c", createTime = now).copy(id = "s3", requestId = "r"))
        importer(source).tailOnce(order).also {
            it.imported.assert().isEqualTo(1)
            it.rewritten.assert().isEqualTo(1)
            it.skipped.assert().describedAs("the two the look-back reads again").isEqualTo(2)
        }
        importer(source).tailOnce(order).also {
            it.imported.assert().isEqualTo(0)
            it.skipped.assert().isEqualTo(3)
        }
        log.read(NineXExample.orderModel.type.ref("(0)", "order-c")).toList().single().requestId.assert()
            .isEqualTo("r#s3#2")
    }

    @Test
    fun `a tail that excludes the empty id brings in the instance whose id is its name`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val source = InMemoryNineXEventSource(listOf(first))
        val excluding = NineXExample.planExcluding(RefusedIds.EMPTY)
        now = first.createTime
        importer(source, plan = excluding).importAll(order)
        now += 1
        listOf("", RefusedIds.EMPTY).forEach { source.add(copyOf(first, it, createTime = now)) }
        importer(source, plan = excluding).tailOnce(order).imported.assert().isEqualTo(1)
        log.read(NineXExample.orderModel.type.ref("(0)", RefusedIds.EMPTY)).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `the final pass is the tail only when the tail followed 9x until it stopped`(): Unit = runTest {
        val source = InMemoryNineXEventSource(NineXExample.streams().filter { it.aggregate == order })
        suspend fun problem(startedAt: Long = now) = importer(source).finalProblem(order, MAX_TAIL_AGE, startedAt)
        problem().assert().isEqualTo("the full import of $order has not completed")
        checkpoints.save(ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 1)))
        problem().assert().isEqualTo("the full import of $order has not completed")
        importer(source).importAll(order)
        problem().assert().isEqualTo("the tail of $order never ran")
        importer(source).tailOnce(order)
        val tailedAt = now
        checkpoints.load().of(order)!!.tailedAt.assert().isEqualTo(tailedAt)
        problem().assert().isNull()
        // #10688: recent when the command started, however long its own check and its wait for the lease then took; and
        // a pass that ended while the command waited for it is recent too.
        now += 10 * MAX_TAIL_AGE
        problem(startedAt = tailedAt + MAX_TAIL_AGE).assert().isNull()
        problem(startedAt = tailedAt - 1).assert().isNull()
        // Too old when the command started.
        problem(startedAt = tailedAt + MAX_TAIL_AGE + 1).assert().isEqualTo(
            "the tail of $order last ended ${MAX_TAIL_AGE + 1} ms before this command started, more than " +
                "$MAX_TAIL_AGE ms: it did not follow 9.x continuously",
        )
    }

    @Test
    fun `the tail needs a completed full import`(): Unit = runTest {
        assertThrows<MigrationException> { importer(InMemoryNineXEventSource()).tailOnce(order) }
        checkpoints.save(ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 1)))
        assertThrows<MigrationException> { importer(InMemoryNineXEventSource()).tailOnce(order) }
    }

    @Test
    fun `the tail warns once per run for each unmapped header across streams, aggregates, and passes`(): Unit = runTest {
        val map = NineXExample.map.copy(headers = mapOf("app_id" to "app_id"))
        val plan = MigrationPlan(map, NineXExample.manifest)
        val firstOrder = NineXExample.stream("order-stream-v1.json")
        val firstCart = NineXExample.stream("cart-stream-v1.json")
        val source = InMemoryNineXEventSource(listOf(firstOrder, firstCart))
        now = maxOf(firstOrder.createTime, firstCart.createTime) + 1
        importer(source, plan = plan).also {
            it.importAll(order)
            it.importAll(cart)
        }
        warnings.clear()

        // Pass 1: two order streams and one cart stream carry unmapped headers beside a mapped header and framework headers.
        val orderLate1 = copyOf(firstOrder, "late-1", createTime = now + 1).let {
            it.copy(header = it.header + mapOf("app_id" to "web", "x_extra" to "1", "x_second" to "2"))
        }
        val orderLate2 = copyOf(firstOrder, "late-2", createTime = now + 2).let {
            it.copy(header = it.header + mapOf("x_extra" to "3"))
        }
        val cartLate = copyOf(firstCart, "cart-late", createTime = now + 3).let {
            it.copy(header = it.header + mapOf("x_extra" to "4"))
        }
        listOf(orderLate1, orderLate2, cartLate).forEach(source::add)

        val tail = importer(source, ImportOptions(concurrency = 1, lookbackMillis = 10_000L), plan = plan)
        tail.tailOnce(order).imported.assert().isEqualTo(2)
        tail.tailOnce(cart).imported.assert().isEqualTo(1)

        // Pass 2 on the same run: another stream with x_extra must not warn again.
        val orderLate3 = copyOf(firstOrder, "late-3", createTime = now + 4).let {
            it.copy(header = it.header + mapOf("x_extra" to "5"))
        }
        source.add(orderLate3)
        tail.tailOnce(order).imported.assert().isEqualTo(1)

        warnings.assert().hasSize(2)
            .anyMatch { it.startsWith("WARNING 9.x stream ${orderLate1.id} ") && "\"x_extra\"" in it }
            .anyMatch { it.startsWith("WARNING 9.x stream ${orderLate1.id} ") && "\"x_second\"" in it }
        warnings.none { "app_id" in it || NineXHeaders.TRACE_ID in it || NineXHeaders.UPSTREAM_NAME in it }
            .assert().isTrue()
    }

    private companion object {
        const val MAX_TAIL_AGE = 60_000L
        const val WRITES = 40
        const val TICK = 100L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
