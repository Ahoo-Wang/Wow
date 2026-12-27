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

package me.ahoo.wow.kernel

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.IOException

/**
 * What the kernel logs of a failure: one a describer knows without its messages, which may quote a value, by its reason
 * and its classes, and any other as it is.
 */
class KernelFailureLogTest {
    class Note(val id: String) {
        var lines = 0
    }

    data class Write(val text: String)
    data class Written(val text: String)
    data class Amount(val amount: Int)

    /** What the next decisions throw; null to decide. */
    private var failing: RuntimeException? = null

    private val model = aggregate<Note>("shop", "note") {
        initial { Note(it.id) }
        decide<Write>(Creation.ALLOWED) { _, command ->
            failing?.let { throw it }
            Decision.events(Written(command.text))
        }
        evolve<Written> { lines++ }
    }

    private val ref = model.type.ref("t", "n-1")

    private class Lookups(private val log: EventLog) : EventLog by log {
        var failure: Exception? = null

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            failure?.let { throw it }
            return log.findByRequestId(ref, requestId)
        }
    }

    private val log = Lookups(InMemoryEventLog())
    private val kernel = Kernel(log, options = KernelOptions(recentRequests = 1))

    private fun quoting(secret: String): RuntimeException =
        runCatching { WowJson.mapper.readValue("""{"amount":"$secret"}""", Amount::class.java) }
            .exceptionOrNull() as RuntimeException

    private suspend fun written() {
        repeat(3) { kernel.execute(model, Command("c-$it", "r-$it", ref, Write("a"))) }
    }

    private suspend fun retry() = runCatching { kernel.execute(model, Command("c-9", "r-0", ref, Write("a"))) }

    /** What the kernel logs while [block] runs: each line at [level] or above with its whole throwable. */
    private suspend fun logged(name: String, level: Level = Level.WARN, block: suspend () -> Unit): String {
        val logger = LoggerFactory.getLogger(name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val before = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = before
        }
        return appender.list.filter { it.level.isGreaterOrEqual(level) }.joinToString("\n") { event ->
            event.formattedMessage + "\n" + event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
        }
    }

    private val kernelLogger = Kernel::class.java.name

    @Test
    fun `a lookup that fails is logged with the command's failure suppressed in it, neither's values told`(): Unit =
        runBlocking {
            written()
            val secret = "SECRET-LOOKUP-1"
            failing = quoting(secret)
            log.failure = IOException("The store does not answer for $secret.")
            val lines = logged(kernelLogger) { retry() }
            lines.assert().contains("Looking up the request of", "java.io.IOException", "MismatchedInputException")
                .doesNotContain(secret)
        }

    @Test
    fun `a store that is unavailable is logged with the command's failure suppressed in it, neither's values told`():
        Unit = runBlocking {
        written()
        val secret = "SECRET-LOOKUP-2"
        failing = quoting(secret)
        log.failure = StorageUnavailableException("The store is unavailable for $secret.")
        val lines = logged(kernelLogger) { retry() }
        lines.assert().contains("Looking up the request of", "StorageUnavailableException", "MismatchedInputException")
            .doesNotContain(secret)
    }

    @Test
    fun `a retry that fails on a committed request is logged by its reason, and an application's failure as it is`():
        Unit = runBlocking {
        written()
        val secret = "SECRET-RETRY-3"
        failing = quoting(secret)
        logged(kernelLogger, Level.DEBUG) { retry() }.assert()
            .contains("failed on a request its log holds", "MismatchedInputException").doesNotContain(secret)

        failing = UnsupportedOperationException("the printer is out of paper")
        logged(kernelLogger, Level.DEBUG) { retry() }.assert().contains("the printer is out of paper")
    }

    @Test
    fun `a snapshot store's outage is logged without what its failure quotes, at each level`(): Unit = runBlocking {
        val secret = "SECRET-SNAPSHOT-4"
        val memory: SnapshotStore = InMemorySnapshotStore()
        val store = object : SnapshotStore by memory {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? = throw quoting(secret)

            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
                throw quoting(secret)
        }
        val tolerant = TolerantSnapshots(store, Observer.NONE)
        val lines = logged("me.ahoo.wow.kernel", Level.DEBUG) {
            repeat(2) { tolerant.load(ref).assert().isNull() }
            tolerant.loadAll(listOf(ref)).assert().isEmpty()
        }
        lines.assert().contains(
            "Loading the snapshot of",
            "It failed with",
            "MismatchedInputException",
            "wow.store.fallbacks"
        )
            .doesNotContain(secret)
    }
}
