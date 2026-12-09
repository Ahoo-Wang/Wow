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

package me.ahoo.wow.benchmark.load

import com.sun.tools.attach.VirtualMachine
import java.lang.management.GarbageCollectorMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryMXBean
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.management.remote.JMXConnectorFactory
import javax.management.remote.JMXServiceURL
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The heap allocations of another JVM on this machine, read with the JDK alone: the Attach API starts the JVM's local
 * management agent (or finds it started), and its `ThreadMXBean` answers the bytes all its threads, the finished ones
 * included, allocated since it started (JDK 21), and its collectors and heap ([Reader.readGc]: each collector's count
 * and time, the heap used and committed), so a run reads its servers' GC at the phase's edges over the same
 * connection and needs no `jstat` process (#8664). [connect] attaches once, before the measured phase (B.O-2: starting
 * the agent costs the target a moment); each read after is one call over the open connection, which waits at most
 * [READ_TIMEOUT] for the answer: a call whose answer the connection lost hung for minutes, past the run's drain
 * (#7109).
 */
object Allocations {
    /** How long a read waits for the JVM's answer before it gives the figure up. */
    val READ_TIMEOUT: Duration = 5.seconds

    /**
     * An open connection to one JVM's `ThreadMXBean`, whose [allocated] call each [read] makes on a thread of its own,
     * waiting at most [timeout]. A read that fails or does not answer in time gives no figure, and [missing] says why.
     */
    class Reader internal constructor(
        private val connector: AutoCloseable,
        private val allocated: () -> Long,
        private val collected: () -> Gc = { error("no collector beans") },
        private val timeout: Duration = READ_TIMEOUT,
    ) : AutoCloseable {
        /** Why the last read gave no figure; null while every read answered. */
        @Volatile
        var missing: String? = null
            private set

        private val calls = Executors.newSingleThreadExecutor { task ->
            Thread(task, "allocation-read").apply { isDaemon = true }
        }

        fun read(): Long? = timed("allocation", allocated)

        /** The collectors and the heap now, or null when the read failed or did not answer in time. */
        fun readGc(): Gc? = timed("collector", collected)

        private fun <T : Any> timed(what: String, read: () -> T): T? {
            val call = calls.submit(Callable { read() })
            return try {
                call.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                call.cancel(true)
                missed("the $what read did not answer in $timeout")
            } catch (failure: ExecutionException) {
                missed("cannot read the ${what}s: ${failure.cause}")
            }
        }

        private fun <T> missed(reason: String): T? {
            System.err.println("[alloc] $reason")
            missing = reason
            return null
        }

        override fun close() {
            calls.shutdownNow()
            try {
                connector.close()
            } catch (_: java.io.IOException) {
                // The JVM is gone (a hand-over's stopped node): nothing to close.
            }
        }
    }

    /** A JVM's collectors (name to count and milliseconds) and its heap used and committed, in bytes, at one read. */
    data class Gc(val collectors: Map<String, Pair<Long, Long>>, val heapUsed: Long, val heapCommitted: Long)

    /**
     * The collectors' work between two reads, in `jstat -gc`'s terms so the reports read either: `YGC` and `YGCT` the
     * young (stop-the-world) collections, `FGC` and `FGCT` the full ones, `CGC` and `CGCT` the concurrent cycles'
     * pauses, `GCT` their time together, times in seconds. A collector is young, full or concurrent by its name (G1's
     * "G1 Young Generation", "G1 Old Generation", "G1 Concurrent GC"; Parallel's, Serial's and ZGC's pauses alike);
     * ZGC's "Cycles" beans count and time whole concurrent cycles, not pauses, and are left out.
     */
    fun gcDelta(before: Gc, after: Gc): Map<String, Double> {
        val sums = mutableMapOf("YGC" to 0.0, "YGCT" to 0.0, "FGC" to 0.0, "FGCT" to 0.0, "CGC" to 0.0, "CGCT" to 0.0)
        after.collectors.filterKeys { !it.endsWith("Cycles") }.forEach { (name, counts) ->
            val (count, millis) = counts
            val (countBefore, millisBefore) = before.collectors[name] ?: (0L to 0L)
            val kind = when {
                YOUNG.any { it in name } -> "Y"
                FULL.any { it in name } -> "F"
                else -> "C"
            }
            sums.merge("${kind}GC", (count - countBefore).toDouble(), Double::plus)
            sums.merge("${kind}GCT", (millis - millisBefore) / MILLIS_PER_SECOND, Double::plus)
        }
        return sums + ("GCT" to (sums.getValue("YGCT") + sums.getValue("FGCT") + sums.getValue("CGCT")))
    }

    private val YOUNG = listOf("Young", "Scavenge", "Copy", "ParNew", "Minor")
    private val FULL = listOf("Old", "MarkSweep", "MarkCompact", "Major")
    private const val MILLIS_PER_SECOND = 1_000.0

    fun connect(pid: Long): Reader? = try {
        val vm = VirtualMachine.attach(pid.toString())
        val address = try {
            vm.startLocalManagementAgent()
        } finally {
            vm.detach()
        }
        val connector = JMXConnectorFactory.connect(JMXServiceURL(address))
        val bean = ManagementFactory.newPlatformMXBeanProxy(
            connector.mBeanServerConnection,
            ManagementFactory.THREAD_MXBEAN_NAME,
            com.sun.management.ThreadMXBean::class.java,
        )
        val connection = connector.mBeanServerConnection
        val collectors = ManagementFactory.getPlatformMXBeans(connection, GarbageCollectorMXBean::class.java)
        val memory = ManagementFactory.newPlatformMXBeanProxy(
            connection,
            ManagementFactory.MEMORY_MXBEAN_NAME,
            MemoryMXBean::class.java,
        )
        Reader(connector, { bean.totalThreadAllocatedBytes }, {
            val heap = memory.heapMemoryUsage
            Gc(collectors.associate { it.name to (it.collectionCount to it.collectionTime) }, heap.used, heap.committed)
        })
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        System.err.println("[alloc] cannot attach to pid $pid: $failure")
        null
    }
}
