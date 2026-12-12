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
        // Were the schedule not moved on by the pause, a third of the flushes would start up to half a second after
        // they were due, late and timed through it. Lateness itself (a millisecond) is not asserted: a paced flush's
        // start is the thread's wake-up, which a loaded machine delays by more than that with no pause at all.
        step.p99FlushMs.assert().isLessThan(150.0)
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
