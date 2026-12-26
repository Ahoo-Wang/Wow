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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.source.ForeignTopicRecordException
import me.ahoo.wow.runtime.source.TopicIncarnationException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

/**
 * #11255: failing partition reads of a [SubscriptionRuntime] group into outages ([ReadOutages]): one `WARN` as the
 * outage starts, one `ERROR` once `error-after-attempts` is spent (naming the failing partitions), `DEBUG` between,
 * and one `INFO` on recovery (or `DEBUG` without claiming recovery on stop/hand-off).
 */
class ReadOutagesTest {
    private val log = LoggerFactory.getLogger(ReadOutages::class.java.name) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var previousLevel: Level? = null
    private var now = 0L

    @BeforeEach
    fun attach() {
        previousLevel = log.level
        log.level = Level.DEBUG
        appender.start()
        log.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        log.detachAppender(appender)
        appender.stop()
        log.level = previousLevel
    }

    private fun pass(duration: Duration) {
        now += duration.inWholeNanoseconds
    }

    private fun events(level: Level): List<ILoggingEvent> = appender.list.filter { it.level == level }

    private fun rendered(event: ILoggingEvent): String =
        buildString {
            append(event.formattedMessage)
            var current = event.throwableProxy
            while (current != null) {
                append(' ')
                append(current.className)
                append(' ')
                append(current.message)
                current = current.cause
            }
        }

    @Test
    fun `source-wide availability outages should group across partitions and classes, escalating and recovering once`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val p1 = outages.reader(1)
        val p2 = outages.reader(2)

        // First failure logs one WARN (redacted), then other partitions flipping across unavailable/timeout log DEBUG.
        p0.failed({ "read partition 0" }, StorageUnavailableException("secret-db-host"), 1, 3, 100.milliseconds)
        pass(100.milliseconds)
        p1.failed(
            { "read partition 1" },
            StorageTimeoutException(JavaDuration.ofSeconds(5), RuntimeException("secret-timeout-detail")),
            1,
            3,
            100.milliseconds,
        )
        p2.failed({ "read partition 2" }, TransportUnavailableException("secret-broker-url"), 1, 3, 100.milliseconds)

        events(Level.WARN).assert().hasSize(1)
        events(Level.ERROR).assert().isEmpty()
        events(Level.DEBUG).assert().hasSize(2)
        events(Level.INFO).assert().isEmpty()
        appender.list.forEach {
            val text = rendered(it)
            text.assert().doesNotContain("secret-db-host")
            text.assert().doesNotContain("secret-timeout-detail")
            text.assert().doesNotContain("secret-broker-url")
        }

        // Second failure of p0 is DEBUG; third spends maxAttempts -> one ERROR naming all currently failing partitions.
        pass(100.milliseconds)
        p0.failed({ "read partition 0" }, StorageUnavailableException("secret-2"), 2, 3, 200.milliseconds)
        events(Level.ERROR).assert().isEmpty()

        pass(200.milliseconds)
        p0.failed({ "read partition 0" }, StorageUnavailableException("secret-3"), 3, 3, 5.seconds)
        events(Level.ERROR).assert().hasSize(1)
        events(Level.ERROR).single().formattedMessage.assert().contains("[0, 1, 2]")

        // Further partitions spending maxAttempts do not emit a second ERROR.
        p1.failed({ "read partition 1" }, StorageTimeoutException(JavaDuration.ofSeconds(5)), 2, 3, 200.milliseconds)
        p1.failed({ "read partition 1" }, StorageTimeoutException(JavaDuration.ofSeconds(5)), 3, 3, 5.seconds)
        p2.failed({ "read partition 2" }, TransportUnavailableException("down"), 2, 3, 200.milliseconds)
        p2.failed({ "read partition 2" }, TransportUnavailableException("down"), 3, 3, 5.seconds)
        events(Level.ERROR).assert().hasSize(1)

        // Partial recovery logs nothing yet; last failing reader logs one INFO with duration and all partitions.
        pass(1.seconds)
        p0.succeeded()
        p1.succeeded()
        events(Level.INFO).assert().isEmpty()

        pass(600.milliseconds)
        p2.succeeded()
        events(Level.INFO).assert().hasSize(1)
        events(Level.INFO).single().formattedMessage.assert().contains("[0, 1, 2]").contains("2s")

        // A later failure after recovery starts a fresh outage at WARN even if retryForever's attempt is already high.
        p0.failed({ "read partition 0" }, StorageUnavailableException("again"), 9, 3, 5.seconds)
        events(Level.WARN).assert().hasSize(2)
        events(Level.ERROR).assert().hasSize(1)
    }

    @Test
    fun `non-availability defects should stay isolated per partition and preserve safe operator messages`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val p1 = outages.reader(1)

        p0.failed({ "read partition 0" }, IllegalStateException("secret-row-0"), 1, 3, 100.milliseconds)
        p1.failed({ "read partition 1" }, IllegalStateException("secret-row-1"), 1, 3, 100.milliseconds)
        events(Level.WARN).assert().hasSize(2)
        events(Level.WARN).forEach {
            rendered(it).assert().doesNotContain("secret-row-0").doesNotContain("secret-row-1")
        }

        // Switching p0 to an OffsetGapException closes its prior defect at DEBUG (not INFO) and logs the gap message.
        val gap = OffsetGapException.of("wow.orders", 0, 10L, 25L, 40L)
        p0.failed({ "read partition 0" }, gap, 2, 3, 200.milliseconds)
        events(Level.INFO).assert().isEmpty()
        events(Level.WARN).assert().hasSize(3)
        events(Level.WARN).last().formattedMessage.assert()
            .contains("Partition 0 of wow.orders no longer retains offset 10")

        // LeaderEpochRegressionException, ForeignTopicRecordException (secret cause redacted), TopicIncarnationException.
        val epoch = LeaderEpochRegressionException(testGroup("sales"), "board", 0, 42L, 1, 3)
        p0.failed({ "read partition 0" }, epoch, 1, 1, 5.seconds)
        events(Level.ERROR).last().formattedMessage.assert().contains("received sequence 42 at leader epoch 1")

        val foreign = ForeignTopicRecordException("wow.orders", 1, 99L, RuntimeException("secret-payload-bytes"))
        p1.failed({ "read partition 1" }, foreign, 1, 3, 100.milliseconds)
        events(Level.WARN).last().formattedMessage.assert()
            .contains("Offset 99 of partition 1 of wow.orders holds a record that is not a Wow envelope")
        rendered(events(Level.WARN).last()).assert().doesNotContain("secret-payload-bytes")

        val incarnation = TopicIncarnationException("wow.orders", "inc-1", "inc-2")
        p1.failed({ "read partition 1" }, incarnation, 1, 3, 100.milliseconds)
        events(Level.WARN).last().formattedMessage.assert().contains("Topic wow.orders was created again")
    }

    @Test
    fun `maxAttempts of 1 should escalate on the first failure with a single ERROR`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)

        p0.failed({ "read partition 0" }, StorageUnavailableException("down"), 1, 1, 5.seconds)
        events(Level.WARN).assert().isEmpty()
        events(Level.ERROR).assert().hasSize(1)
        events(Level.ERROR).single().formattedMessage.assert().contains("[0]")
    }

    @Test
    fun `closing the last failing reader on stop or hand-off should log DEBUG and never claim recovery`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val p1 = outages.reader(1)

        p0.failed({ "read partition 0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p1.failed({ "read partition 1" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.succeeded()
        p1.close()

        events(Level.INFO).assert().isEmpty()
        events(Level.DEBUG).last().formattedMessage.assert().contains("without recovery").contains("[0, 1]")

        // When one partition hands off while another recovers, recovery IS logged once the remaining one succeeds.
        p0.failed({ "read partition 0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p1.failed({ "read partition 1" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.close()
        events(Level.INFO).assert().isEmpty()
        p1.succeeded()
        events(Level.INFO).assert().hasSize(1)
    }

    @Test
    fun `settle should end a quiet partition outage once it has read on for READS_ON`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)

        p0.failed({ "read partition 0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.began()
        pass(1.minutes)
        outages.settle()
        events(Level.INFO).assert().isEmpty()
        p0.failures.of("s", 0, now).assert().isNotNull()

        pass(ReadFailures.READS_ON)
        outages.settle()
        events(Level.INFO).assert().hasSize(1)
        p0.failures.of("s", 0, now).assert().isNull()

        // A failure arriving past READS_ON before settle() ran settles the old outage and starts a fresh WARN.
        p0.failed({ "read partition 0" }, StorageUnavailableException("down-2"), 1, 3, 100.milliseconds)
        p0.began()
        pass(ReadFailures.READS_ON)
        p0.failed({ "read partition 0" }, StorageUnavailableException("down-3"), 2, 3, 200.milliseconds)
        events(Level.INFO).assert().hasSize(2)
        events(Level.WARN).assert().hasSize(3)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a runtime outage across multiple partitions should emit one WARN, one ERROR, and one INFO on recovery`() =
        runTest {
            val base = InMemoryEventLog(partitions = 4)
            val down = AtomicBoolean(true)
            val tailAttempts = AtomicInteger(0)
            val logStore = object : EventLog by base {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
                    if (down.get()) {
                        tailAttempts.incrementAndGet()
                        throw StorageUnavailableException("secret-store-outage-$partition")
                    }
                    base.tail(partition, after).collect { emit(it) }
                }
            }
            val runtime = SubscriptionRuntime(
                testGroup("orders"),
                logStore,
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(Subscription("board", SubscriptionFilter("shop")) {}),
                SubscriptionOptions(
                    readRetry = RetryPolicy(
                        maxAttempts = 3,
                        initialBackoff = 50.milliseconds,
                        maxBackoff = 200.milliseconds,
                    ),
                ),
                context = StandardTestDispatcher(testScheduler),
            )
            try {
                runtime.start(setOf(0, 1, 2, 3))
                advanceTimeBy(1.seconds)

                // All 4 partitions retried multiple times, yet only ONE WARN and ONE ERROR were emitted.
                tailAttempts.get().assert().isGreaterThanOrEqualTo(12)
                events(Level.WARN).assert().hasSize(1)
                events(Level.ERROR).assert().hasSize(1)
                events(Level.ERROR).single().formattedMessage.assert().contains("[0, 1, 2, 3]")
                appender.list.forEach { rendered(it).assert().doesNotContain("secret-store-outage") }

                down.set(false)
                // Emit one stream per partition so every tail receives an entry and reports recovery.
                val appenderLog = Appender(base)
                repeat(16) { appenderLog.append("a-$it") }
                advanceTimeBy(1.seconds)
                events(Level.INFO).assert().hasSize(1)
                events(Level.INFO).single().formattedMessage.assert().contains("[0, 1, 2, 3]")
            } finally {
                runtime.stop()
            }
        }
}
