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

package me.ahoo.wow.benchmark.transfer.raw

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** A step's edge reads (a layout scan on PostgreSQL) are outside its measured window and its counters' growth. */
class RawStepEdgeTest {
    private val case = RawCase("edge", "row", flushUnits = 1, prices = "test")

    private fun worker(flush: () -> Unit) = object : RawWorker {
        override fun flush(): Flushed {
            flush()
            return Flushed(1)
        }

        override fun close() = Unit
    }

    @Test
    fun `a step's edge reads run with no flush in flight`() {
        val inFlight = AtomicInteger()
        val seen = Collections.synchronizedMap(LinkedHashMap<String, Int>())
        val step = runStep(
            case = case,
            connections = 4,
            pace = Pace(0 to 2),
            cpu = ContainerCpu(null),
            counters = { emptyMap() },
            edge = { suffix ->
                // Of 30 samples across the read, how many saw a flush in flight.
                seen[suffix] = (1..30).count {
                    Thread.sleep(10)
                    inFlight.get() > 0
                }
                mapOf("layout$suffix" to 1.0)
            },
        ) { _ ->
            worker {
                inFlight.incrementAndGet()
                try {
                    Thread.sleep(50)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        step.units.assert().isGreaterThan(0)
        seen.assert().isEqualTo(mapOf("Before" to 0, "After" to 0))
        step.ratios.assert().containsEntry("layoutBefore", 1.0).containsEntry("layoutAfter", 1.0)
    }

    @Test
    fun `a step's edge reads are outside its counters' reads, and its watch between them`() {
        val events = Collections.synchronizedList(ArrayList<String>())
        runStep(
            case = case,
            connections = 2,
            pace = Pace(0 to 1),
            cpu = ContainerCpu(null),
            counters = {
                events += "counters"
                emptyMap()
            },
            watch = {
                events += "watch"
                return@runStep {
                    events += "stop"
                    emptyMap()
                }
            },
            edge = { suffix ->
                events += "edge $suffix"
                emptyMap()
            },
        ) { _ -> worker { Thread.sleep(1) } }
        events.assert().containsExactly("edge Before", "counters", "watch", "stop", "counters", "edge After")
    }

    @Test
    fun `a paced step's edge read in the opening pause moves its schedule on, in no flush's latency`() {
        val step = runStep(
            case = case,
            connections = 2,
            pace = Pace(0 to 1, rate = 100.0),
            cpu = ContainerCpu(null),
            counters = { emptyMap() },
            edge = { suffix ->
                // Half a second: fifty flushes fall due while the opening pause holds the workers.
                if (suffix == EDGE_BEFORE) Thread.sleep(500)
                emptyMap()
            },
        ) { _ -> worker {} }
        step.flushes.assert().isGreaterThan(50)
        // Were the schedule not moved on by the pause, flushes would start up to half a second late, or fire early
        // with negative latency when `due` jumped forward while waiting on `gate.read`.
        step.p50FlushMs.assert().isGreaterThanOrEqualTo(0.0).isLessThan(2.0)
        step.p99FlushMs.assert().isLessThan(150.0)
    }

    @Test
    fun `a paced step with fast workers is not marked systematically late by parkNanos wake-up jitter`() {
        // Reproduces #9156: 2 workers, 100 units/s (10 ms interval, 20 ms per worker), 1 s window, no-op flush.
        // Setup delay also verifies worker construction time is not charged against the schedule.
        val step = runStep(
            case = case,
            connections = 2,
            pace = Pace(0 to 1, rate = 100.0),
            cpu = ContainerCpu(null),
            counters = { emptyMap() },
        ) { _ ->
            Thread.sleep(25)
            worker {}
        }
        step.flushes.assert().isGreaterThan(50)
        // Before the fix, plain parkNanos overshot systematically (~4.9 ms p50, ~96% late); continuous halving keeps
        // median wake-up near zero while staying tolerant of occasional OS preemption spikes on shared CI hosts.
        step.p50FlushMs.assert().isGreaterThanOrEqualTo(0.0).isLessThan(2.0)
        step.late.assert().isLessThan(step.flushes / 2)
    }

    @Test
    fun `a paced schedule halves parks down to the spin window, shifts pauses atomically and classifies lateness`() {
        var now = 1_000_000_000L
        val parks = ArrayList<Long>()
        var spins = 0
        val schedule = PacedSchedule(
            interval = 10_000_000L,
            clock = { now },
            park = { nanos ->
                parks += nanos
                now += nanos
            },
            onSpin = {
                spins++
                now += 100_000L
            },
        )
        // Setup delay before start() is never charged against the first turn.
        now += 50_000_000L
        schedule.start()

        val first = schedule.claim()
        val second = schedule.claim()
        first.due().assert().isEqualTo(now + 10_000_000L)
        second.due().assert().isEqualTo(now + 20_000_000L)

        // A 500 ms pause moves both already-claimed turns and future turns atomically.
        schedule.recordPause(500_000_000L)
        val third = schedule.claim()
        first.due().assert().isEqualTo(now + 510_000_000L)
        second.due().assert().isEqualTo(now + 520_000_000L)
        third.due().assert().isEqualTo(now + 530_000_000L)

        // Awaiting first halves geometrically all the way down to SPIN_NANOS (no jump to wait - 0.1 ms at 2 ms).
        now += 500_000_000L
        first.await().assert().isTrue()
        parks.assert().containsExactly(5_000_000L, 2_500_000L, 1_250_000L, 625_000L, 312_500L, 156_250L)
        spins.assert().isEqualTo(2)
        PacedSchedule.isLate(first.due(), now).assert().isFalse()

        // Stopping aborts await immediately without parking.
        val beforeStop = parks.size
        second.await { true }.assert().isFalse()
        parks.size.assert().isEqualTo(beforeStop)

        // Boundary check on LATE_NANOS.
        PacedSchedule.isLate(due = 100L, started = 100L + LATE_NANOS).assert().isFalse()
        PacedSchedule.isLate(due = 100L, started = 100L + LATE_NANOS + 1L).assert().isTrue()
    }

    @Test
    fun `a paced step whose workers fall behind the target rate still counts late flushes`() {
        // 2 workers each taking 30 ms per flush cap out around 66/s, well below 100/s.
        val step = runStep(
            case = case,
            connections = 2,
            pace = Pace(0 to 1, rate = 100.0),
            cpu = ContainerCpu(null),
            counters = { emptyMap() },
        ) { _ -> worker { Thread.sleep(30) } }
        step.flushes.assert().isGreaterThan(10)
        step.late.assert().isGreaterThan(step.flushes / 2)
    }

    @Test
    fun `wow's run reads its edges outside its counters, the end's once the deposits' snapshots have settled`() {
        val events = ArrayList<String>()
        var clock = 0L
        val reads = WowRunReads(
            settle = { events += "settle" },
            counters = {
                events += "counters"
                mapOf("walBytes" to events.size.toDouble())
            },
            edge = { suffix ->
                events += "edge $suffix"
                mapOf("layout$suffix" to 1.0)
            },
            watch = {
                events += "watch"
                return@WowRunReads {
                    events += "stop"
                    mapOf("xminAgeMax" to 2.0)
                }
            },
            clock = { ++clock },
        )
        reads.onMeasure(true)
        reads.onMeasure(false)
        events.assert().containsExactly(
            "settle",
            "edge Before",
            "counters",
            "watch",
            "stop",
            "settle",
            "counters",
            "edge After",
        )
        reads.before.assert().isEqualTo(mapOf("walBytes" to 3.0))
        reads.after.assert().isEqualTo(mapOf("walBytes" to 7.0))
        (reads.from to reads.to).assert().isEqualTo(1L to 2L)
        reads.diagnostics.assert().isEqualTo(mapOf("xminAgeMax" to 2.0, "layoutBefore" to 1.0, "layoutAfter" to 1.0))
    }
}
