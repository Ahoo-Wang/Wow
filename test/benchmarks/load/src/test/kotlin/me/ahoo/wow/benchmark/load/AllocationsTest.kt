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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.lang.management.ManagementFactory
import java.net.ServerSocket
import java.rmi.registry.LocateRegistry
import java.rmi.server.UnicastRemoteObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.management.remote.JMXConnectorServerFactory
import javax.management.remote.JMXServiceURL
import kotlin.time.Duration.Companion.milliseconds

/**
 * An allocation read waits a bounded time for the JVM's answer (#7109): one whose answer never comes gives no figure,
 * and says why, instead of holding the run past its drain.
 */
class AllocationsTest {
    private val closed = CountDownLatch(1)
    private val connector = AutoCloseable { closed.countDown() }

    @Test
    fun `a read that answers should give the figure`() {
        Allocations.Reader(connector, { 42L }).use { reader ->
            reader.read().assert().isEqualTo(42L)
            reader.missing.assert().isNull()
        }
    }

    @Test
    fun `a read that fails should give no figure and say why`() {
        Allocations.Reader(connector, { error("the JVM is gone") }).use { reader ->
            reader.read().assert().isNull()
            reader.missing.assert().contains("cannot read the allocations").contains("the JVM is gone")
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS) // Fails, rather than holds the build, should the bound go.
    fun `a read that does not answer should give the figure up at its bound and say so`() {
        val never = CountDownLatch(1)
        val hanging = {
            never.await()
            1L
        }
        Allocations.Reader(connector, hanging, timeout = 100.milliseconds).use { reader ->
            reader.read().assert().isNull()
            reader.missing.assert().isEqualTo("the allocation read did not answer in 100ms")
        }
        // Closed, the connection that holds the call is closed too.
        closed.count.assert().isZero()
    }

    @Test
    fun `the collectors should be read over the same connection, a failed read saying why`() {
        val gc = Allocations.Gc(mapOf("G1 Young Generation" to (3L to 40L)), 100L, 200L)
        Allocations.Reader(connector, { 1L }, { gc }).use { it.readGc().assert().isEqualTo(gc) }
        Allocations.Reader(connector, { 1L }).use { reader ->
            reader.readGc().assert().isNull()
            reader.missing.assert().contains("cannot read the collectors").contains("no collector beans")
        }
    }

    @Test
    fun `the collectors' work between two reads should be in jstat's terms, ZGC's cycles left out`() {
        val before = Allocations.Gc(
            mapOf(
                "G1 Young Generation" to (10L to 100L),
                "G1 Old Generation" to (0L to 0L),
                "G1 Concurrent GC" to (2L to 5L)
            ),
            0L,
            0L,
        )
        val after = Allocations.Gc(
            mapOf(
                "G1 Young Generation" to (14L to 160L),
                "G1 Old Generation" to (1L to 250L),
                "G1 Concurrent GC" to (4L to 9L)
            ),
            0L,
            0L,
        )
        Allocations.gcDelta(before, after).assert().isEqualTo(
            mapOf(
                "YGC" to 4.0,
                "YGCT" to 0.06,
                "FGC" to 1.0,
                "FGCT" to 0.25,
                "CGC" to 2.0,
                "CGCT" to 0.004,
                "GCT" to 0.06 + 0.25 + 0.004,
            ),
        )
        // ZGC: the pauses count, the cycles (whole concurrent cycles, not pauses) do not; a collector new since the
        // first read counts from zero.
        val z = Allocations.Gc(
            mapOf(
                "ZGC Minor Pauses" to (6L to 3L),
                "ZGC Major Pauses" to (2L to 1L),
                "ZGC Minor Cycles" to (3L to 900L),
                "ZGC Major Cycles" to (1L to 2_000L),
            ),
            0L,
            0L,
        )
        Allocations.gcDelta(Allocations.Gc(emptyMap(), 0L, 0L), z).let {
            it["YGC"].assert().isEqualTo(6.0)
            it["FGC"].assert().isEqualTo(2.0)
            it["CGC"].assert().isEqualTo(0.0)
            it["GCT"].assert().isEqualTo(0.004)
        }
    }

    @Test
    fun `JmxTarget parses name host port specs and rejects malformed input`() {
        val parsed = Allocations.JmxTarget.parse("node-1:10.128.0.22:19999")
        parsed.assert().isEqualTo(Allocations.JmxTarget("node-1", "10.128.0.22", 19_999))
        parsed.serviceUrl.assert().isEqualTo("service:jmx:rmi:///jndi/rmi://10.128.0.22:19999/jmxrmi")

        assertThrows<IllegalArgumentException> { Allocations.JmxTarget.parse("node-1:19999") }
        assertThrows<IllegalArgumentException> { Allocations.JmxTarget.parse("node-1:10.0.0.1:notaport") }
        assertThrows<IllegalArgumentException> { Allocations.JmxTarget.parse("node-1:10.0.0.1:0") }
        assertThrows<IllegalArgumentException> { Allocations.JmxTarget.parse(":10.0.0.1:19999") }
    }

    @Test
    fun `Reader exposes processCpuTime in nanoseconds and seconds`() {
        Allocations.Reader(connector, { 1L }, processCpuTime = { 2_500_000_000L }).use { reader ->
            reader.readProcessCpuTime().assert().isEqualTo(2_500_000_000L)
            reader.readProcessCpuSeconds().assert().isEqualTo(2.5)
        }
        Allocations.Reader(connector, { 1L }, processCpuTime = { -1L }).use { reader ->
            reader.readProcessCpuTime().assert().isNull()
            reader.readProcessCpuSeconds().assert().isNull()
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    fun `connect(JmxTarget) samples allocations, GC, heap, and processCpuTime over a real loopback JMX RMI server`() {
        val port = ServerSocket(0).use { it.localPort }
        val registry = LocateRegistry.createRegistry(port)
        val target = Allocations.JmxTarget("loopback-node", "127.0.0.1", port)
        val server = JMXConnectorServerFactory.newJMXConnectorServer(
            JMXServiceURL(target.serviceUrl),
            null,
            ManagementFactory.getPlatformMBeanServer(),
        )
        server.start()
        try {
            val reader = Allocations.connect(target)
            reader.assert().isNotNull()
            reader!!.use { r ->
                val allocated = r.read()
                allocated.assert().isNotNull()
                (allocated!! > 0L).assert().isTrue()

                val gc = r.readGc()
                gc.assert().isNotNull()
                (gc!!.heapUsed > 0L).assert().isTrue()
                (gc.heapCommitted >= gc.heapUsed).assert().isTrue()
                gc.collectors.isNotEmpty().assert().isTrue()

                val cpuSeconds = r.readProcessCpuSeconds()
                cpuSeconds.assert().isNotNull()
                (cpuSeconds!! >= 0.0).assert().isTrue()
            }
        } finally {
            server.stop()
            UnicastRemoteObject.unexportObject(registry, true)
        }
    }

    @Test
    fun `connect(JmxTarget) returns null cleanly when the port is unreachable`() {
        val unusedPort = ServerSocket(0).use { it.localPort }
        Allocations.connect(Allocations.JmxTarget("dead-node", "127.0.0.1", unusedPort)).assert().isNull()
    }
}
