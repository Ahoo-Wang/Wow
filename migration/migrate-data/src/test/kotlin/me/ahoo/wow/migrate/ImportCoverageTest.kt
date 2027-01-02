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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.ref.WeakReference
import java.time.Instant

class ImportCoverageTest {
    private val order = NineXAggregate("example-service", "order")
    private val log = InMemoryEventLog(4)
    private val checkpoints = InMemoryCheckpointRepository()
    private val printed = mutableListOf<String>()

    // The full import starts at START: versions 1 and 2 were committed long before it, 3 and 4 while the tail
    // followed 9.x.
    private val streams = NineXExample.streams().filter { it.aggregate == order }.mapIndexed { index, stream ->
        stream.copy(createTime = if (index < 2) START - 10_000 else START + (index - 1) * 1_000L)
    }
    private val fifth = streams.last().copy(
        id = "stream-5",
        version = 5,
        commandId = "command-5",
        requestId = "command-5",
        createTime = START + 5_000,
    )
    private val source = InMemoryNineXEventSource(streams.take(2))

    /** The tool's clock: a tail's checkpoint goes no further than it. */
    private var now = START

    /** 9.x commits [stream] now, by the tool's clock too. */
    private fun commit(stream: NineXStream) {
        source.add(stream)
        now = stream.createTime
    }

    private fun importer(
        options: ImportOptions = ImportOptions(lookbackMillis = LOOKBACK),
        plan: MigrationPlan = NineXExample.plan,
    ) = EventStreamImporter(source, plan, { log }, checkpoints, options, { now })

    private fun coverage(
        options: CoverageOptions = CoverageOptions(lookbackMillis = LOOKBACK, marginMillis = 0),
        plan: MigrationPlan = NineXExample.plan,
        now: Long = this.now,
    ) = ImportCoverage(source, plan, { log }, checkpoints, options, { printed += it }, clock = { now })

    /** The full import, then the tail bringing in versions 3 and 4. */
    private suspend fun tailed() {
        importer().importAll(order)
        streams.drop(2).forEach(::commit)
        importer().tailOnce(order).imported.assert().isEqualTo(2)
    }

    private fun at(time: Long) = Instant.ofEpochMilli(time)

    @Test
    fun `the log holds what the tail imported, and the next check reads only what 9x committed since`() = runTest {
        tailed()
        coverage().check(order).also {
            it.passed.assert().isTrue()
            it.streams.assert().isEqualTo(2)
            it.instances.assert().isEqualTo(1)
        }
        printed.single().assert().isEqualTo(
            "example-service.order imported streams checked: 2 streams 9.x committed from ${at(START - LOOKBACK)} " +
                "to ${at(START + 2_000)}, of 1 instances; the log holds the latest of each",
        )
        checkpoints.load().coverageOf(order).assert().isEqualTo(CoverageCheckpoint(START + 2_000))
        commit(fifth)
        importer().tailOnce(order).imported.assert().isEqualTo(1)
        // From where the last check ended, less the look-back: version 4 again, and version 5.
        coverage().check(order).also {
            it.passed.assert().isTrue()
            it.from.assert().isEqualTo(START + 2_000 - LOOKBACK)
            it.streams.assert().isEqualTo(2)
        }
        // A page a stream reads the same.
        coverage(CoverageOptions(pageSize = 1, lookbackMillis = LOOKBACK, marginMillis = 0, restart = true))
            .check(order).also {
                it.streams.assert().isEqualTo(3)
                it.instances.assert().isEqualTo(1)
            }
    }

    @Test
    fun `a stream the tail went past is missing, where the state comparison cannot see it`() = runTest {
        tailed()
        // Committed before the tail's checkpoint, it became visible after the tail had read past it.
        source.add(fifth.copy(createTime = START + 1_500))
        // 9.x's snapshot is at version 4, as its version_offset strategy leaves it: the states compare equal.
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val snapshots = InMemoryNineXSnapshotSource(NineXExample.snapshots(), source)
        StateComparison(
            snapshots,
            source,
            NineXExample.plan,
            models,
            { log },
            checkpoints,
            codec = EventCodec(),
        ).compare(order).passed.assert().isTrue()
        val id = streams.first().aggregateId
        coverage().check(order).also {
            it.passed.assert().isFalse()
            it.missing.assert().isEqualTo(1)
            it.render().assert().endsWith("of 1 instances; 1 of them are missing from the log")
        }
        printed.first().assert().isEqualTo(
            "MISSING example-service.order $id v5: 9.x stream stream-5 (command command-5), committed at " +
                "${at(START + 1_500)}, is not in the log, which holds v4",
        )
        // Nothing is recorded: the next check reads it again, until it is imported.
        checkpoints.load().coverageOf(order).assert().isNull()
        coverage().check(order).passed.assert().isFalse()
        importer(ImportOptions(lookbackMillis = 10_000)).tailOnce(order).imported.assert().isEqualTo(1)
        coverage().check(order).passed.assert().isTrue()
    }

    @Test
    fun `another command at the version, or no version at all, is missing too`() = runTest {
        tailed()
        val id = streams.first().aggregateId
        val other = NineXAggregateId("order-other", id.tenantId)
        val target = InMemoryNineXEventSource(
            streams.map { it.copy(commandId = "replaced-${it.commandId}") } +
                streams.first().copy(id = "other-1", aggregateId = other, createTime = START + 1_000),
        )
        val options = CoverageOptions(lookbackMillis = LOOKBACK, marginMillis = 0)
        ImportCoverage(target, NineXExample.plan, { log }, checkpoints, options, { printed += it }, clock = { now })
            .check(order).missing.assert().isEqualTo(2)
        printed.assert().contains(
            "MISSING example-service.order $id v4: 9.x stream ${streams.last().id} (command replaced-" +
                "${streams.last().commandId}), committed at ${at(START + 2_000)}, is not in the log, which holds " +
                "another command, ${streams.last().commandId}, at v4",
            "MISSING example-service.order $other v1: 9.x stream other-1 (command ${streams.first().commandId}), " +
                "committed at ${at(START + 1_000)}, is not in the log, which holds none of its versions",
        )
    }

    /** #10402: 9.x served again after the first window, by a commit time a little before the tool's clock too. */
    @Test
    fun `where no tail follows 9x, what it committed since is checked to the end`() = runTest {
        importer().importAll(order)
        source.add(fifth.copy(aggregateId = NineXAggregateId("excluded", "(0)"), version = 1))
        val excluding = NineXExample.planExcluding("excluded")
        coverage(plan = excluding).check(order).passed.assert().isTrue()
        source.add(streams[2].copy(createTime = START - LOOKBACK))
        coverage(plan = excluding).check(order).missing.assert().isEqualTo(1)
        importer(ImportOptions(lookbackMillis = LOOKBACK), excluding).importAll(order).imported.assert().isEqualTo(1)
        coverage(plan = excluding).check(order).passed.assert().isTrue()

        // A tail that follows it still reads on by itself; one whose last pass is too old does not.
        importer(plan = excluding).tailOnce(order)
        source.add(streams[3].copy(createTime = START + 9_000))
        val aged = CoverageOptions(lookbackMillis = LOOKBACK, marginMillis = 0, maxTailAgeMillis = 1_000)
        coverage(aged, excluding, now = START + 1_000).check(order).passed.assert().isTrue()
        coverage(aged, excluding, now = START + 1_001).check(order).missing.assert().isEqualTo(1)
        importer(plan = excluding).importAll(order).imported.assert().isEqualTo(1)
        coverage(aged, excluding, now = START + 1_001).check(order).passed.assert().isTrue()
    }

    @Test
    fun `an excluded instance and the margin are not checked, and to the end where the tail never ran`() = runTest {
        importer().importAll(order)
        coverage().check(order).also {
            it.passed.assert().isTrue()
            // Neither of its two streams was committed since the import started, less the look-back.
            it.streams.assert().isEqualTo(0)
        }
        streams.drop(2).forEach(::commit)
        importer().tailOnce(order)
        // Within the margin before the tail's checkpoint, the tail may still be reading what is visible late.
        coverage(CoverageOptions(lookbackMillis = LOOKBACK, marginMillis = 2_000)).check(order).also {
            it.to.assert().isEqualTo(START)
            it.streams.assert().isEqualTo(0)
        }
        coverage(CoverageOptions(lookbackMillis = 0, marginMillis = 2_001)).check(order).render().assert().isEqualTo(
            "example-service.order imported streams not checked: the tail's checkpoint is within 2001 ms of where " +
                "the check starts",
        )
        source.add(fifth.copy(aggregateId = NineXAggregateId("excluded", "(0)"), version = 1, createTime = START + 1))
        coverage(plan = NineXExample.planExcluding("excluded")).check(order).passed.assert().isTrue()
        coverage(
            CoverageOptions(lookbackMillis = LOOKBACK, marginMillis = 0, restart = true)
        ).check(order).passed.assert()
            .isFalse()
    }

    @Test
    fun `excluding the empty id leaves the instance whose id is its name checked`() = runTest {
        tailed()
        listOf("", RefusedIds.EMPTY).forEachIndexed { index, id ->
            val named = NineXAggregateId(id, "(0)")
            source.add(fifth.copy(id = "named-$index", aggregateId = named, version = 1, createTime = START + 1))
        }
        coverage(plan = NineXExample.planExcluding(RefusedIds.EMPTY)).check(order).missing.assert().isEqualTo(1)
        printed.single { it.startsWith("MISSING ") }.assert()
            .startsWith("MISSING example-service.order (0)/(empty) v1: 9.x stream named-1 ")
    }

    @Test
    fun `an instance spanning pages is checked only at its true latest version (#7986)`() = runTest {
        tailed()
        val id = streams.first().aggregateId
        val sixth = fifth.copy(
            id = "stream-6",
            version = 6,
            commandId = "command-6",
            requestId = "command-6",
            createTime = START + 1_800,
        )
        // Both v5 and v6 are missing from the log and fall on different pages when pageSize = 1.
        source.add(fifth.copy(createTime = START + 1_200))
        source.add(sixth)
        coverage(CoverageOptions(pageSize = 1, lookbackMillis = LOOKBACK, marginMillis = 0, restart = true))
            .check(order).also {
                it.passed.assert().isFalse()
                it.instances.assert().isEqualTo(1)
                it.missing.assert().isEqualTo(1)
            }
        printed.filter { it.startsWith("MISSING ") }.assert().containsExactly(
            "MISSING example-service.order $id v6: 9.x stream stream-6 (command command-6), committed at " +
                "${at(START + 1_800)}, is not in the log, which holds v4",
        )
    }

    @Test
    fun `a mismatch at an older version on an earlier page does not flag an instance whose latest matches (#7986)`() =
        runTest {
            tailed()
            val v3Mismatched = streams[2].copy(commandId = "different-v3-command")
            val target = InMemoryNineXEventSource(listOf(streams[0], streams[1], v3Mismatched, streams[3]))
            val options = CoverageOptions(pageSize = 1, lookbackMillis = LOOKBACK, marginMillis = 0, restart = true)
            ImportCoverage(target, NineXExample.plan, { log }, checkpoints, options, { printed += it }, clock = { now })
                .check(order).also {
                    it.passed.assert().isTrue()
                    it.instances.assert().isEqualTo(1)
                    it.missing.assert().isEqualTo(0)
                }
            printed.none { it.startsWith("MISSING ") }.assert().isTrue()
        }

    @Test
    fun `the log check honours the stop signal between batches (#7986)`() = runTest {
        tailed()
        val id = streams.first().aggregateId
        val other = NineXAggregateId("order-other", id.tenantId)
        source.add(streams.first().copy(id = "other-1", aggregateId = other, createTime = START + 1_500))
        val options = CoverageOptions(pageSize = 1, lookbackMillis = LOOKBACK, marginMillis = 0, restart = true)
        var checks = 0
        // 3 streams in window -> 3 stops while paging source (pageSize = 1), 4th stop fires between log-check batches.
        val stopped = runCatching {
            ImportCoverage(
                source,
                NineXExample.plan,
                { log },
                checkpoints,
                options,
                { printed += it },
                clock = { now },
            ) {
                checks++
                checks < 4
            }.check(order)
        }.exceptionOrNull()
        stopped.assert().isInstanceOf(RunStopped::class.java)
        stopped!!.message.assert().contains("checking the latest streams of example-service.order in the log")
        checkpoints.load().coverageOf(order).assert().isNull()
    }

    @Test
    fun `a checkpoint left ahead of the clock checks to the end and saves no future coverage`() = runTest {
        importer().importAll(order)
        val ahead = START + 86_400_000L
        now = START + 10_000L
        // As an earlier version left it once its tail read a stream stamped a day ahead.
        checkpoints.update {
            it.with(order, AggregateCheckpoint(START, completed = true, tailedTo = ahead, tailedAt = now))
        }
        // With nothing missing yet, compare checks to the end and saves no future CoverageCheckpoint.
        coverage().check(order).passed.assert().isTrue()
        checkpoints.load().coverageOf(order).assert().isNull()

        val missing = streams[2].copy(createTime = START + 5_000L)
        source.add(missing)

        coverage().check(order).also {
            it.passed.assert().isFalse()
            it.missing.assert().isEqualTo(1)
            it.from.assert().isEqualTo(START - LOOKBACK)
            it.to.assert().isEqualTo(START + 5_000L)
        }
        checkpoints.load().coverageOf(order).assert().isNull()

        // Once the stream is imported, a future coverage position left by an earlier compare is ignored too.
        importer().tailOnce(order).imported.assert().isEqualTo(1)
        checkpoints.update { it.with(order, CoverageCheckpoint(ahead)) }
        val later = streams[3].copy(createTime = START + 4_500L)
        source.add(later)
        coverage().check(order).also {
            it.passed.assert().isFalse()
            it.missing.assert().isEqualTo(1)
            it.from.assert().isEqualTo(START - LOOKBACK)
        }
        importer().tailOnce(order).imported.assert().isEqualTo(1)
        coverage().check(order).also {
            it.passed.assert().isTrue()
            it.from.assert().isEqualTo(START - LOOKBACK)
            it.to.assert().isEqualTo(START + 5_000L)
        }
        checkpoints.load().coverageOf(order).assert().isEqualTo(CoverageCheckpoint(START + 5_000L))
    }

    @Test
    fun `options refuse impossible values`() {
        listOf(0, ImportOptions.MAX_PAGE_SIZE + 1).forEach { pageSize ->
            assertThrows<IllegalArgumentException> { CoverageOptions(pageSize = pageSize) }.message.assert()
                .isEqualTo("A page holds 1 to 100000 streams, not $pageSize.")
        }
        CoverageOptions(pageSize = ImportOptions.MAX_PAGE_SIZE).pageSize.assert().isEqualTo(100_000)
        assertThrows<IllegalArgumentException> { CoverageOptions(concurrency = 0) }
        assertThrows<IllegalArgumentException> { CoverageOptions(lookbackMillis = -1) }
        assertThrows<IllegalArgumentException> { CoverageOptions(marginMillis = -1) }
    }

    private companion object {
        const val START = 1_800_000_000_000L
        const val LOOKBACK = 500L
    }

    @Test
    fun `the check keeps no stream it read once its page is read, only the latest's keys (#9851)`() = runTest {
        tailed()
        // Each stream the check reads is a copy of its own, its events a list of their own too, held by nothing but
        // the check.
        val read = mutableListOf<WeakReference<Any>>()
        val copying = object : NineXEventSource by source {
            override fun committedSince(
                aggregate: NineXAggregate,
                from: Long,
                after: NineXPosition?,
                limit: Int,
                until: NineXPosition?,
                excluded: Set<String>,
            ): List<NineXStream> = source.committedSince(aggregate, from, after, limit, until, excluded)
                .map { stream ->
                    stream.copy(events = stream.events.toList()).also {
                        read += WeakReference(it)
                        read += WeakReference(it.events)
                    }
                }
        }
        var heldAtLookup: Int? = null
        val counting = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
                if (heldAtLookup == null) {
                    System.gc()
                    heldAtLookup = read.count { it.get() != null }
                }
                return log.read(ref, fromVersion, toVersion)
            }
        }
        val options = CoverageOptions(pageSize = 1, lookbackMillis = LOOKBACK, marginMillis = 0)
        ImportCoverage(
            copying,
            NineXExample.plan,
            { counting },
            checkpoints,
            options,
            { printed += it },
            clock = { now },
        ).check(order).passed.assert().isTrue()
        read.size.assert().isEqualTo(4)
        heldAtLookup.assert().isEqualTo(0)
    }
}
