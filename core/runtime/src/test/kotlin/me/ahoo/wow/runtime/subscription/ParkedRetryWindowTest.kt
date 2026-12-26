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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A parked aggregate's retry streams its entries on the log and on a command topic ([ParkedRetryRun]), holding at most
 * one page rather than the aggregate's whole history, stopping early on failure, and propagating external cancellation.
 */
class ParkedRetryWindowTest {
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    @Test
    fun `a log retry streams one page at a time rather than loading the whole history before handling`(): Unit =
        runBlocking {
            val inner = InMemoryEventLog(partitions = 1)
            val appender = Appender(inner)
            val pagesRead = AtomicInteger()
            val emitted = AtomicInteger()
            val log = pagedLog(inner, pagesRead, emitted)
            val ledger = InMemoryFailureLedger()
            val failing = AtomicBoolean(true)
            val pagesAtFirstRetryHandle = AtomicInteger(-1)
            val emittedAtFirstRetryHandle = AtomicInteger(-1)
            val handled = AtomicInteger()
            val lastVersion = AtomicInteger()

            val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 2 && failing.get()) error("v2 fails")
                if (!failing.get() && entry.version == 2) {
                    pagesAtFirstRetryHandle.compareAndSet(-1, pagesRead.get())
                    emittedAtFirstRetryHandle.compareAndSet(-1, emitted.get())
                }
                handled.incrementAndGet()
                lastVersion.set(entry.version)
            }
            val checkpoints = RecordingCheckpoints()
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(subscription),
                testOptions(maxAttempts = 1),
            ).also { started += it }

            val total = VersionPages.SIZE * 3 + 100
            repeat(total) { appender.append("x") }
            runtime.start(setOf(0))
            eventually {
                ledger.parked(ID, cart("x")) != null && checkpoints.loadCheckpoint(testGroup("group"), NAME, 0)?.position == total.toLong()
            }
            failing.set(false)
            pagesRead.set(0)
            emitted.set(0)

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            // Every stream handled in order, and the first retried entry ran after at most one backend page was read.
            handled.get().assert().isEqualTo(total)
            lastVersion.get().assert().isEqualTo(total)
            pagesAtFirstRetryHandle.get().assert().isEqualTo(1)
            emittedAtFirstRetryHandle.get().assert().isLessThanOrEqualTo(VersionPages.SIZE)
            pagesRead.get().assert().isEqualTo(4)
        }

    @Test
    fun `a log retry that fails early stops reading subsequent pages`(): Unit = runBlocking {
        val inner = InMemoryEventLog(partitions = 1)
        val appender = Appender(inner)
        val pagesRead = AtomicInteger()
        val emitted = AtomicInteger()
        val log = pagedLog(inner, pagesRead, emitted)
        val ledger = InMemoryFailureLedger()
        val failAt = AtomicInteger(2)

        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.version == failAt.get()) error("v${entry.version} fails")
        }
        val checkpoints = RecordingCheckpoints()
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 1),
        ).also { started += it }

        val total = VersionPages.SIZE * 3 + 100
        repeat(total) { appender.append("x") }
        runtime.start(setOf(0))
        eventually {
            ledger.parked(ID, cart("x"))?.fromVersion == 2 && checkpoints.loadCheckpoint(testGroup("group"), NAME, 0)?.position == total.toLong()
        }
        failAt.set(3)
        pagesRead.set(0)
        emitted.set(0)

        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)

        ledger.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(3)
        // Stopped at v3 on page 1: pages 2..4 were never read.
        pagesRead.get().assert().isEqualTo(1)
        emitted.get().assert().isEqualTo(2)
    }

    @Test
    fun `a command topic retry streams messages and stops reading on failure`(): Unit = runBlocking {
        val topics = InMemoryTopics(1).also { it.create(COMMANDS, 1) }
        val boundedEmitted = AtomicInteger()
        val countingSource = object : PartitionedSource by topics {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                topics.read(topic, partition, from, until).onEach {
                    if (until != null) boundedEmitted.incrementAndGet()
                }
        }
        val entries = MessageEntries.commands(COMMANDS, countingSource, 1)
        val ref = cart("x")
        val partition = Partitioner.partitionOf(ref, 1)
        val ledger = InMemoryFailureLedger()
        val failCommand = AtomicInteger(0)

        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            val wire = entry.message as CommandWire
            if (wire.id == "c-${failCommand.get()}") error("command ${wire.id} fails")
        }
        val checkpoints = RecordingCheckpoints()
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            entries,
            checkpoints,
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 1),
        ).also { started += it }

        val messages = (0 until 200).map { index ->
            val wire = ClusterCodec.wire("shop.cart.Act", Command("c-$index", "r-$index", ref, mapOf("n" to index)))
            CommandMessages.command(wire, partition)
        }
        topics.send(COMMANDS, messages)
        runtime.start(setOf(0))
        eventually {
            ledger.parked(ID, ref)?.fromPosition == 0L && checkpoints.loadCheckpoint(testGroup("group"), NAME, 0)?.position == 200L
        }

        // Next retry succeeds on c-0 and fails on c-1: stops reading immediately without reading c-2..c-199.
        failCommand.set(1)
        boundedEmitted.set(0)

        runtime.retry(NAME, ref).assert().isEqualTo(RetryOutcome.PARKED)

        ledger.parked(ID, ref)!!.fromPosition.assert().isEqualTo(1L)
        boundedEmitted.get().assert().isEqualTo(2)
    }

    @Test
    fun `cancelling a streaming retry during collection abandons it and leaves the aggregate parked`(): Unit =
        runBlocking {
            val inner = InMemoryEventLog(partitions = 1)
            val appender = Appender(inner)
            val enteredSecond = CompletableDeferred<Unit>()
            val holding = AtomicBoolean(false)
            val log = object : EventLog by inner {
                override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                    inner.readEntries(ref, fromVersion, toVersion).onEach { entry ->
                        if (holding.get() && entry.stream.version == 3) {
                            enteredSecond.complete(Unit)
                            awaitCancellation()
                        }
                    }
            }
            val ledger = InMemoryFailureLedger()
            val failing = AtomicBoolean(true)
            val handled = Handled()
            val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 2 && failing.get()) error("v2 fails")
                handled.record(entry)
            }
            val checkpoints = RecordingCheckpoints()
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(subscription),
                testOptions(maxAttempts = 1),
            ).also { started += it }

            repeat(5) { appender.append("x") }
            runtime.start(setOf(0))
            eventually {
                ledger.parked(ID, cart("x")) != null && checkpoints.loadCheckpoint(testGroup("group"), NAME, 0)?.position == 5L
            }
            failing.set(false)
            holding.set(true)

            val retrying = async { runCatching { runtime.retry(NAME, cart("x")) } }
            enteredSecond.await()
            runtime.stopPartition(0)

            // External cancellation from partition hand-off is never swallowed by takeWhile: the retry answers that
            // the partition stopped here (#9783).
            retrying.await().getOrThrow().assert().isEqualTo(RetryOutcome.NOT_HERE)
            ledger.parked(ID, cart("x")).assert().isNotNull()
            // v2 was handled before the flow suspended on v3.
            handled.versionsOf("x").assert().containsExactly(1, 2)
        }

    /** [inner] whose [EventLog.readEntries] pages through [VersionPages.byVersion], counting pages and emitted rows. */
    private fun pagedLog(inner: InMemoryEventLog, pagesRead: AtomicInteger, emitted: AtomicInteger): EventLog =
        object : EventLog by inner {
            override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                VersionPages.byVersion(fromVersion, toVersion, { it.stream.version }) { from ->
                    pagesRead.incrementAndGet()
                    inner.readEntries(ref, from, toVersion).toList().take(VersionPages.SIZE)
                }.onEach { emitted.incrementAndGet() }
        }

    private companion object {
        const val NAME = "windowed"
        const val COMMANDS = "shop.commands"
        val ID = SubscriptionId("shop", NAME)
    }
}
