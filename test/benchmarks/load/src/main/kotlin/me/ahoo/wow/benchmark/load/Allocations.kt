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
import javax.management.remote.JMXConnector
import javax.management.remote.JMXConnectorFactory
import javax.management.remote.JMXServiceURL
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The heap allocations, collectors, heap usage, and process CPU time of another JVM, read with the JDK alone:
 * either locally via the Attach API ([connect] with a PID) or remotely over JMX RMI ([connect] with a [JmxTarget],
 * `--jmx-targets=<name:host:port,...>`).
 *
 * `ThreadMXBean` answers the bytes all threads (finished ones included) allocated since the JVM started (JDK 21),
 * `GarbageCollectorMXBean` and `MemoryMXBean` answer collector counts/times and heap used/committed ([Reader.readGc]),
 * and `OperatingSystemMXBean.processCpuTime` answers cumulative JVM process CPU time ([Reader.readProcessCpuSeconds]).
 *
 * Connections open once, before the measured phase (B.O-2); each read after is one call over the open connection,
 * waiting at most [READ_TIMEOUT] so a dropped connection never hangs a run past its drain (#7109).
 */
object Allocations {
    /** How long a read waits for the JVM's answer before it gives the figure up. */
    val READ_TIMEOUT: Duration = 5.seconds

    private const val MAX_PORT = 65_535
    private const val NANOS_PER_SECOND = 1_000_000_000.0

    /** A remote JVM's JMX RMI target (`<name>:<host>:<port>`). */
    data class JmxTarget(val name: String, val host: String, val port: Int) {
        init {
            require(name.isNotBlank()) { "JMX target name must not be blank." }
            require(host.isNotBlank()) { "JMX target host must not be blank." }
            require(port in 1..MAX_PORT) { "JMX target port must be in 1..$MAX_PORT, got $port." }
        }

        val serviceUrl: String get() = "service:jmx:rmi:///jndi/rmi://$host:$port/jmxrmi"

        companion object {
            /** Parses `<name>:<host>:<port>`, e.g. `node-1:10.128.0.22:19999`. */
            fun parse(spec: String): JmxTarget {
                val firstColon = spec.indexOf(':')
                val lastColon = spec.lastIndexOf(':')
                require(firstColon > 0 && lastColon > firstColon && lastColon < spec.length - 1) {
                    "Invalid JMX target '$spec': expected <name>:<host>:<port>."
                }
                val name = spec.substring(0, firstColon).trim()
                val host = spec.substring(firstColon + 1, lastColon).trim()
                val port = spec.substring(lastColon + 1).trim().toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid port in JMX target '$spec'.")
                return JmxTarget(name, host, port)
            }
        }
    }

    /**
     * An open connection to one JVM's platform MXBeans, whose calls each run on a dedicated daemon thread, waiting
     * at most [timeout]. A read that fails or does not answer in time gives no figure, and [missing] says why.
     */
    class Reader internal constructor(
        private val connector: AutoCloseable,
        private val allocated: () -> Long,
        private val collected: () -> Gc = { error("no collector beans") },
        private val processCpuTime: () -> Long = { -1L },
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

        /** Cumulative JVM process CPU time in nanoseconds, or null when unavailable or the read failed/timed out. */
        fun readProcessCpuTime(): Long? = timed("process CPU", processCpuTime)?.takeIf { it >= 0L }

        /** Cumulative JVM process CPU time in seconds, or null when unavailable or the read failed/timed out. */
        fun readProcessCpuSeconds(): Double? = readProcessCpuTime()?.let { it / NANOS_PER_SECOND }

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
        connectUrl(address, "pid $pid")
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        System.err.println("[alloc] cannot attach to pid $pid: $failure")
        null
    }

    /** Connects to a remote JVM over JMX RMI (`service:jmx:rmi:///jndi/rmi://<host>:<port>/jmxrmi`). */
    fun connect(target: JmxTarget): Reader? =
        connectUrl(target.serviceUrl, "${target.name} (${target.host}:${target.port})")

    /** Connects to a JVM given its full JMX service URL. */
    fun connectUrl(url: String, label: String = url): Reader? = try {
        val connector = JMXConnectorFactory.connect(JMXServiceURL(url))
        try {
            readerOf(connector)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            runCatching { connector.close() }
            throw failure
        }
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        System.err.println("[alloc] cannot connect to $label: $failure")
        null
    }

    private fun readerOf(connector: JMXConnector): Reader {
        val connection = connector.mBeanServerConnection
        val bean = ManagementFactory.newPlatformMXBeanProxy(
            connection,
            ManagementFactory.THREAD_MXBEAN_NAME,
            com.sun.management.ThreadMXBean::class.java,
        )
        val collectors = ManagementFactory.getPlatformMXBeans(connection, GarbageCollectorMXBean::class.java)
        val memory = ManagementFactory.newPlatformMXBeanProxy(
            connection,
            ManagementFactory.MEMORY_MXBEAN_NAME,
            MemoryMXBean::class.java,
        )
        val os = runCatching {
            ManagementFactory.newPlatformMXBeanProxy(
                connection,
                ManagementFactory.OPERATING_SYSTEM_MXBEAN_NAME,
                com.sun.management.OperatingSystemMXBean::class.java,
            )
        }.getOrNull()
        return Reader(
            connector = connector,
            allocated = { bean.totalThreadAllocatedBytes },
            collected = {
                val heap = memory.heapMemoryUsage
                Gc(
                    collectors.associate { it.name to (it.collectionCount to it.collectionTime) },
                    heap.used,
                    heap.committed
                )
            },
            processCpuTime = { os?.processCpuTime ?: -1L },
        )
    }
}
