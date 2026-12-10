/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */

package me.ahoo.wow.postgres

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.spi.log.Append
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.reflect.Proxy
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import com.sun.management.ThreadMXBean as AllocatingThreads

/**
 * A probe of #8735, not a test: the bytes one PostgreSQL append allocates, on every thread (the JVM's total allocated
 * bytes around the appends), single appends and groups of [GROUP], after a warm-up, and the distinct statement texts
 * the appends prepared. Runs only when `WOW_PROBE_8735` names a directory, where it writes `allocation.txt` and a JFR
 * recording of the measured phase (`allocation.jfr`, allocation samples). The same file runs on the build before #8730
 * and after it.
 */
class AppendAllocationProbe : PostgresLogFixtures() {
    @Test
    fun `bytes per append`() {
        val out = System.getenv("WOW_PROBE_8735")
        assumeTrue(out != null, "a probe: set WOW_PROBE_8735 to an output directory")
        val dir = File(out!!).apply { mkdirs() }
        val texts = ConcurrentHashMap<String, AtomicLong>()
        // WOW_PROBE_8735_QUIET: the server sends no notice below an error (client_min_messages), on connections
        // opened afresh, to tell what the warnings of SET LOCAL outside a transaction block cost.
        if (System.getenv("WOW_PROBE_8735_QUIET") != null) {
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("DO \$\$ BEGIN EXECUTE format('ALTER DATABASE %I SET client_min_messages = error', current_database()); END \$\$")
                }
            }
            PostgresFixture.dataSource.hikariPoolMXBean.softEvictConnections()
        }
        // The bytes are measured on the pool's own connections; the texts are counted afterwards through a proxy,
        // whose reflection would add allocations of its own.
        val log = PostgresEventLog(PostgresFixture.dataSource, context, 1).also { it.createSchema() }
        val counted = PostgresEventLog(counting(PostgresFixture.dataSource, texts), context, 1)
        val threads = ManagementFactory.getThreadMXBean() as AllocatingThreads
        var id = 0
        fun single(n: Int) = runBlocking { repeat(n) { log.append(stream("s${id++}", 1), null) } }
        fun group(n: Int) = runBlocking {
            repeat(n) { log.appendAll((1..GROUP).map { Append.of(stream("g${id++}", 1)) }) }
        }
        fun bytesPer(n: Int, unit: Int, run: (Int) -> Unit): Long {
            System.gc()
            val before = threads.totalThreadAllocatedBytes
            run(n)
            return (threads.totalThreadAllocatedBytes - before) / (n.toLong() * unit)
        }
        single(WARM_UP)
        group(WARM_UP / GROUP)
        val recording = jdk.jfr.Recording().apply {
            enable("jdk.ObjectAllocationSample").with("throttle", "1000/s")
            start()
        }
        val singles = (1..ROUNDS).map { bytesPer(SINGLES, 1, ::single) }
        val groups = (1..ROUNDS).map { bytesPer(SINGLES / GROUP, GROUP, ::group) }
        recording.stop()
        recording.dump(File(dir, "allocation.jfr").toPath())
        runBlocking {
            repeat(TEXT_APPENDS) { counted.append(stream("t${id++}", 1), null) }
            repeat(TEXT_APPENDS / GROUP) { counted.appendAll((1..GROUP).map { Append.of(stream("t${id++}", 1)) }) }
        }
        val lines = listOf(
            "single append, bytes per append, $ROUNDS rounds of $SINGLES: $singles",
            "group of $GROUP, bytes per stream, $ROUNDS rounds of ${SINGLES / GROUP} groups: $groups",
            "distinct statement texts prepared by $TEXT_APPENDS single appends and ${TEXT_APPENDS / GROUP} groups: ${texts.size}",
        ) + texts.entries.sortedByDescending { it.value.get() }.map { (text, count) ->
            "  ${count.get()} x ${text.length} chars: ${text.take(TEXT_HEAD).replace('\n', ' ')}"
        }
        File(dir, "allocation.txt").writeText(lines.joinToString("\n", postfix = "\n"))
        lines.forEach(::println)
    }

    /** [source] whose connections count each text they prepare, by its content, into [texts]. */
    private fun counting(source: DataSource, texts: ConcurrentHashMap<String, AtomicLong>): DataSource =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DataSource::class.java)) { _, method, args ->
            val result = method.invoke(source, *(args ?: emptyArray()))
            if (result is Connection) {
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, call, callArgs ->
                    if (call.name == "prepareStatement" && callArgs?.firstOrNull() is String) {
                        texts.computeIfAbsent(callArgs[0] as String) { AtomicLong() }.incrementAndGet()
                    }
                    try {
                        call.invoke(result, *(callArgs ?: emptyArray()))
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.targetException
                    }
                } as Connection
            } else {
                result
            }
        } as DataSource

    private companion object {
        const val GROUP = 8
        const val WARM_UP = 4_000
        const val SINGLES = 4_000
        const val ROUNDS = 3
        const val TEXT_HEAD = 120
        const val TEXT_APPENDS = 400
    }
}
