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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.sink.SinkHistory
import me.ahoo.wow.runtime.source.ForeignTopicRecordException
import me.ahoo.wow.runtime.source.TopicIncarnationException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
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
 * outage starts, one `ERROR` once `error-after-attempts` is spent (naming the failing partitions, with bounded
 * follow-ups when newly failing partitions expand the escalated outage), `DEBUG` between, and one `INFO` on recovery
 * naming only recovered partitions (or `DEBUG` without claiming recovery if none recovered).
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
            rendered(it).assert()
                .doesNotContain("secret-db-host")
                .doesNotContain("secret-timeout-detail")
                .doesNotContain("secret-broker-url")
        }

        pass(100.milliseconds)
        p0.failed({ "read partition 0" }, StorageUnavailableException("secret-2"), 2, 3, 200.milliseconds)
        events(Level.ERROR).assert().isEmpty()

        pass(200.milliseconds)
        p0.failed({ "read partition 0" }, StorageUnavailableException("secret-3"), 3, 3, 5.seconds)
        events(Level.ERROR).assert().hasSize(1)
        events(Level.ERROR).single().formattedMessage.assert().contains("[0, 1, 2]")

        // Already-named partitions spending maxAttempts do not emit a second ERROR.
        p1.failed({ "read partition 1" }, StorageTimeoutException(JavaDuration.ofSeconds(5)), 2, 3, 200.milliseconds)
        p1.failed({ "read partition 1" }, StorageTimeoutException(JavaDuration.ofSeconds(5)), 3, 3, 5.seconds)
        p2.failed({ "read partition 2" }, TransportUnavailableException("down"), 2, 3, 200.milliseconds)
        p2.failed({ "read partition 2" }, TransportUnavailableException("down"), 3, 3, 5.seconds)
        events(Level.ERROR).assert().hasSize(1)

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
    fun `non-availability defects should stay isolated per partition and role and preserve safe operator messages`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val p1 = outages.reader(1)
        val catchUpA = outages.reader(3, "sub-a")
        val catchUpB = outages.reader(3, "sub-b")

        p0.failed({ "read partition 0" }, IllegalStateException("secret-row-0"), 1, 3, 100.milliseconds)
        p1.failed({ "read partition 1" }, IllegalStateException("secret-row-1"), 1, 3, 100.milliseconds)
        events(Level.WARN).assert().hasSize(2)
        events(Level.WARN).forEach {
            rendered(it).assert().doesNotContain("secret-row-0").doesNotContain("secret-row-1")
        }

        // Two catch-up subscriptions hitting LeaderEpochRegressionException on the same partition both log WARN.
        val epochA = LeaderEpochRegressionException(testGroup("sales"), "sub-a", 3, 42L, 1, 3)
        val epochB = LeaderEpochRegressionException(testGroup("sales"), "sub-b", 3, 42L, 1, 3)
        catchUpA.failed({ "catch up sub-a" }, epochA, 1, 3, 100.milliseconds)
        catchUpB.failed({ "catch up sub-b" }, epochB, 1, 3, 100.milliseconds)
        events(Level.WARN).assert().hasSize(4)
        events(Level.WARN)[2].formattedMessage.assert().contains("Subscription sub-a")
        events(Level.WARN)[3].formattedMessage.assert().contains("Subscription sub-b")

        // Gap, foreign record (with secret cause redacted), and recreated topic preserve Wow-owned diagnostics.
        val gap = OffsetGapException.of("wow.orders", 0, 10L, 25L, 40L)
        p0.failed({ "read partition 0" }, gap, 2, 3, 200.milliseconds)
        events(Level.WARN).last().formattedMessage.assert()
            .contains("Partition 0 of wow.orders no longer retains offset 10")

        val foreign = ForeignTopicRecordException("wow.orders", 1, 99L, RuntimeException("secret-payload-bytes"))
        p1.failed({ "read partition 1" }, foreign, 1, 3, 100.milliseconds)
        events(Level.WARN).last().formattedMessage.assert()
            .contains("Offset 99 of partition 1 of wow.orders holds a record that is not a Wow envelope")
        rendered(events(Level.WARN).last()).assert().doesNotContain("secret-payload-bytes")

        val incarnation = TopicIncarnationException("wow.orders", "inc-1", "inc-2")
        p1.failed({ "read partition 1" }, incarnation, 1, 1, 5.seconds)
        events(Level.ERROR).last().formattedMessage.assert().contains("Topic wow.orders was created again")
    }

    @Test
    fun `alternating failure classes should escalate at maxAttempts without flooding WARN or ERROR`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val transport = TransportUnavailableException("broker down")
        val foreign = ForeignTopicRecordException("wow.orders", 0, 5L, RuntimeException("bad"))

        // 1: WARN (transport), 2: WARN (foreign), 3: ERROR (transport), 4: ERROR (foreign), 5..8: DEBUG only.
        repeat(8) { index ->
            val failure = if (index % 2 == 0) transport else foreign
            p0.failed({ "read partition 0" }, failure, index + 1, 3, 100.milliseconds)
        }
        events(Level.WARN).assert().hasSize(2)
        events(Level.ERROR).assert().hasSize(2)
        events(Level.DEBUG).filter { it.formattedMessage.startsWith("Failed to ") }.assert().hasSize(4)
        events(Level.INFO).assert().isEmpty()
    }

    @Test
    fun `an escalated outage expanding to more partitions should emit bounded follow-up ERRORs`() {
        val outages = ReadOutages("sales", nanos = { now })
        val readers = (0..3).map { outages.reader(it) }

        // Partition 0 alone escalates at attempt 2 -> ERROR naming [0].
        repeat(2) { readers[0].failed({ "read p0" }, StorageUnavailableException("down"), it + 1, 2, 100.milliseconds) }
        events(Level.ERROR).assert().hasSize(1)
        events(Level.ERROR).single().formattedMessage.assert().contains("[0]")

        // Partitions 1, 2, 3 join and spend maxAttempts -> count doubles (1 -> 4), emitting a follow-up ERROR.
        (1..3).forEach { p ->
            readers[p].failed({ "read p$p" }, StorageUnavailableException("down"), 1, 2, 100.milliseconds)
        }
        readers[1].failed({ "read p1" }, StorageUnavailableException("down"), 2, 2, 200.milliseconds)
        events(Level.ERROR).assert().hasSize(2)
        events(Level.ERROR).last().formattedMessage.assert().contains("[0, 1, 2, 3]")

        // Already-named partitions 2 and 3 spending maxAttempts do NOT emit extra ERRORs.
        readers[2].failed({ "read p2" }, StorageUnavailableException("down"), 2, 2, 200.milliseconds)
        readers[3].failed({ "read p3" }, StorageUnavailableException("down"), 2, 2, 200.milliseconds)
        events(Level.ERROR).assert().hasSize(2)

        // Partial recovery shrinks escalatedPartitions so a later re-expansion emits a fresh ERROR.
        readers[1].succeeded()
        readers[2].succeeded()
        readers[3].succeeded()
        (1..3).forEach { p ->
            readers[p].failed({ "read p$p" }, StorageUnavailableException("down"), 1, 2, 100.milliseconds)
        }
        readers[1].failed({ "read p1" }, StorageUnavailableException("down"), 2, 2, 200.milliseconds)
        events(Level.ERROR).assert().hasSize(3)

        // Adding one more partition past ESCALATION_REPEAT_INTERVAL also escalates even without doubling.
        val p4 = outages.reader(4)
        pass(ReadOutages.ESCALATION_REPEAT_INTERVAL)
        p4.failed({ "read p4" }, StorageUnavailableException("down"), 1, 2, 100.milliseconds)
        p4.failed({ "read p4" }, StorageUnavailableException("down"), 2, 2, 200.milliseconds)
        events(Level.ERROR).assert().hasSize(4)
        events(Level.ERROR).last().formattedMessage.assert().contains("[0, 1, 2, 3, 4]")
    }

    @Test
    fun `rejoining reader that closes and unannounced outage joined by a fresh reader should log accurately`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val p1 = outages.reader(1)

        // F1 residual: p0 recovers, rejoins the still-open outage, then closes -> final INFO names only [1].
        p0.failed({ "read p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p1.failed({ "read p1" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.succeeded()
        p0.failed({ "read p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.close()
        p1.succeeded()
        events(Level.INFO).single().formattedMessage.assert()
            .contains("recovered for partitions [1]")
            .contains("partitions [0] left without recovery")

        // F2 residual: p0 already announced SourceUnavailable then switched to a defect; when p0 opens a new
        // SourceUnavailable outage, p1 joining it still emits the opening WARN.
        p0.failed({ "read p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.failed({ "read p0" }, IllegalStateException("defect"), 2, 3, 100.milliseconds)
        val warnsBefore = events(Level.WARN).size
        p0.failed({ "read p0" }, StorageUnavailableException("down-again"), 3, 5, 100.milliseconds)
        events(Level.WARN).assert().hasSize(warnsBefore)
        p1.failed({ "read p1" }, StorageUnavailableException("down-again"), 1, 5, 100.milliseconds)
        events(Level.WARN).assert().hasSize(warnsBefore + 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `sink history log read failures should escalate without false recovery and clear once log answers`() =
        runTest {
            val base = InMemoryEventLog(partitions = 1)
            val failLogRead = AtomicBoolean(true)
            val ref = AggregateType("shop", "order").ref("t-1", "o-1")
            val mark = CommitMark(ref, 1, 100L, "cmd-1", LogPosition(0, 1))
            val logStore = object : EventLog by base {
                override fun read(
                    ref: me.ahoo.wow.api.aggregate.AggregateRef,
                    fromVersion: Int,
                    toVersion: Int,
                ): Flow<EventStreamRecord> = flow {
                    if (failLogRead.get()) {
                        throw StorageUnavailableException("log read failed during sink check")
                    }
                }
            }
            val sink = object : MarkingSink {
                override val remedy: String = "clear destination"
                override suspend fun markIn(partition: Int): CommitMark = mark
                override suspend fun mark(mark: CommitMark) = Unit
                override suspend fun write(records: List<me.ahoo.wow.spi.state.StateEventRecord>) = Unit
            }
            val history = SinkHistory("my-sink", sink, logStore)
            val outages = ReadOutages("orders", nanos = { now })
            val reader = outages.reader(0, "my-sink")
            val policy = RetryPolicy(maxAttempts = 3, initialBackoff = 50.milliseconds, maxBackoff = 100.milliseconds)

            // (a) Repeated log.read failures inside awaitChecked -> 1 WARN, 1 ERROR, 0 false INFO; stays failing.
            val checkJob = launch(StandardTestDispatcher(testScheduler)) {
                retryForever(policy, { "check sink history" }, log = reader) {
                    history.awaitChecked(0, policy, onLogRead = reader::succeeded)
                    reader.succeeded()
                }
            }
            advanceTimeBy(400.milliseconds)
            events(Level.WARN).assert().hasSize(1)
            events(Level.ERROR).assert().hasSize(1)
            events(Level.INFO).assert().isEmpty()
            reader.failures.of("my-sink", 0, now).assert().isNotNull()

            // (b) Once log.read answers (even returning empty / lost history), the log outage recovers cleanly.
            failLogRead.set(false)
            advanceTimeBy(150.milliseconds)
            events(Level.INFO).assert().hasSize(1)
            reader.failures.of("my-sink", 0, now).assert().isNull()
            checkJob.cancel()
        }

    @Test
    fun `recovery INFO should name only recovered partitions and never claim handed-off or switched ones recovered`() {
        val outages = ReadOutages("sales", nanos = { now })
        val p0 = outages.reader(0)
        val p1 = outages.reader(1)

        // p0 and p1 fail, p0 closes without recovering, p1 recovers -> INFO names only [1], noting [0] left.
        p0.failed({ "read p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p1.failed({ "read p1" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.close()
        p1.succeeded()
        events(Level.INFO).assert().hasSize(1)
        events(Level.INFO).single().formattedMessage.assert()
            .contains("recovered for partitions [1]")
            .contains("partitions [0] left without recovery")

        // p0 recovers, then p1 closes without recovering -> still logs INFO naming [0] (not silent DEBUG).
        p0.failed({ "read p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p1.failed({ "read p1" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.succeeded()
        p1.close()
        events(Level.INFO).assert().hasSize(2)
        events(Level.INFO).last().formattedMessage.assert()
            .contains("recovered for partitions [0]")
            .contains("partitions [1] left without recovery")

        // All failing readers close without recovering -> DEBUG only, no INFO.
        p0.failed({ "read p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        p0.close()
        events(Level.INFO).assert().hasSize(2)
        events(Level.DEBUG).last().formattedMessage.assert().contains("without recovery").contains("[0]")
    }

    @Test
    fun `only tail reads settle past READS_ON and permit waits do not log false recovery or reset attempts`() {
        val outages = ReadOutages("sales", nanos = { now })
        val tail = outages.reader(0)
        val opener = outages.reader(1, "open")

        // Non-tail began() (permit wait / instant search) past READS_ON must NOT log INFO or reset attempts.
        opener.failed({ "open p1" }, StorageUnavailableException("down"), 1, 2, 100.milliseconds)
        opener.began()
        pass(ReadFailures.READS_ON + 1.minutes)
        outages.settle()
        events(Level.INFO).assert().isEmpty()
        opener.failed({ "open p1" }, StorageUnavailableException("down"), 2, 2, 200.milliseconds)
        events(Level.ERROR).assert().hasSize(1)
        opener.succeeded()
        events(Level.INFO).assert().hasSize(1)

        // Tail beganTail() settles quietly once READS_ON passes.
        tail.failed({ "tail p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
        tail.beganTail()
        pass(1.minutes)
        outages.settle()
        events(Level.INFO).assert().hasSize(1)
        tail.failures.of("s", 0, now).assert().isNotNull()

        pass(ReadFailures.READS_ON)
        outages.settle()
        events(Level.INFO).assert().hasSize(2)
        tail.failures.of("s", 0, now).assert().isNull()
    }

    @Test
    fun `healthy hot paths should not invoke nanos clock`() {
        val clockReads = AtomicInteger(0)
        val outages = ReadOutages("sales", nanos = { clockReads.incrementAndGet().toLong() })
        val reader = outages.reader(0)

        reader.succeeded()
        reader.began()
        reader.beganTail()
        reader.close()
        outages.settle()

        clockReads.get().assert().isEqualTo(0)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `CheckpointFlush tick should settle quiet tail outages past READS_ON`() = runTest {
        val outages = ReadOutages("orders", nanos = { now })
        val reader = outages.reader(0)
        val root = SupervisorJob()
        val run = Running(
            root,
            kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + root),
            ParkedAtStart(LogSource(InMemoryEventLog(1)), InMemoryFailureLedger(), this, java.time.Clock.systemUTC()),
            outages,
        )
        val flush = CheckpointFlush(
            testGroup("orders"),
            { testGroup("orders") },
            InMemoryCheckpointStore(),
            100.milliseconds,
        )
        try {
            flush.launchIn(run) {}
            reader.failed({ "tail p0" }, StorageUnavailableException("down"), 1, 3, 100.milliseconds)
            reader.beganTail()
            pass(ReadFailures.READS_ON)
            advanceTimeBy(150.milliseconds)
            runCurrent()

            events(Level.INFO).assert().hasSize(1)
            events(Level.INFO).single().formattedMessage.assert().contains("recovered for partitions [0]")
        } finally {
            root.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a runtime outage across partitions should log once, close cleanly on stopPartition, and recover once`() =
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

                tailAttempts.get().assert().isGreaterThanOrEqualTo(12)
                events(Level.WARN).assert().hasSize(1)
                events(Level.ERROR).assert().hasSize(1)
                events(Level.ERROR).single().formattedMessage.assert().contains("[0, 1, 2, 3]")
                appender.list.forEach { rendered(it).assert().doesNotContain("secret-store-outage") }

                // Handing off partition 3 while failing does not claim recovery for partition 3.
                runtime.stopPartition(3)
                down.set(false)
                val appenderLog = Appender(base)
                repeat(16) { appenderLog.append("a-$it") }
                advanceTimeBy(1.seconds)
                events(Level.INFO).assert().hasSize(1)
                events(Level.INFO).single().formattedMessage.assert()
                    .contains("recovered for partitions [0, 1, 2]")
                    .contains("partitions [3] left without recovery")
            } finally {
                runtime.stop()
            }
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
}
