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

package me.ahoo.wow.runtime.health

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * What the rounds of a background loop come to ([LoopReport]): a run of failures is told once and kept by the node while
 * it lasts, a round that works or a loop that stops ends it, and nothing a failure says of a business's data is logged.
 */
class LoopReportTest {
    private var now = 0L
    private val fatals = NodeFatals("node-1", nanos = { now })
    private val context = fatals.contextOf(Component.TIMER, "timers")
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + fatals.contextOf(Component.NODE, "test"))

    @AfterEach
    fun stop() {
        scope.cancel()
    }

    /** What the reports log while [block] runs, at debug level too. */
    private suspend fun logged(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(LoopReport::class.java) as Logger
        val level = logger.level
        logger.level = Level.DEBUG
        try {
            return LoggedEvents.of<LoopReport>().use { lines ->
                block()
                lines.events
            }
        } finally {
            logger.level = level
        }
    }

    /** The messages of a logged failure and of its causes. */
    private fun IThrowableProxy.messages(): List<String> = generateSequence(
        this
    ) { it.cause }.map { it.message }.toList()

    @Test
    fun `a run of failed rounds should be one warning, then debug lines, and one line as a round works`(): Unit =
        runBlocking {
            val report = LoopReport.open(context, "reads of shop")
            report.name.assert().isEqualTo("timer/timers/reads of shop")

            val lines = logged {
                repeat(3) {
                    report.attempt<String>("read the timers due") { error("The row of o-1.") }.assert().isNull()
                    now += 5.seconds.inWholeNanoseconds
                }
                report.attempt("read the timers due") { "read" }.assert().isEqualTo("read")
                // A round that works after one that worked says nothing.
                report.attempt("read the timers due") { "read" }.assert().isEqualTo("read")
            }

            lines.map { it.level }.assert().containsExactly(Level.WARN, Level.DEBUG, Level.DEBUG, Level.INFO)
            lines[0].formattedMessage.assert()
                .startsWith(
                    "The loop timer/timers/reads of shop on node node-1 failed to read the timers due; it tries again."
                )
            lines[1].formattedMessage.assert()
                .isEqualTo("The loop timer/timers/reads of shop on node node-1 failed to read the timers due again.")
            lines[3].formattedMessage.assert()
                .isEqualTo(
                    "The loop timer/timers/reads of shop on node node-1 works again after 15s and 3 failed rounds."
                )
        }

    @Test
    fun `a failure should be logged by the classes of its causes, never by their messages`(): Unit = runBlocking {
        val report = LoopReport.open(context, "writes of shop")

        val lines = logged {
            repeat(2) { report.failed("write", IllegalStateException("o-1", IllegalArgumentException("4111 1111"))) }
        }

        lines.forEach { line ->
            line.throwableProxy.messages().assert().containsExactly(
                IllegalStateException::class.java.name,
                IllegalArgumentException::class.java.name,
            )
            line.formattedMessage.assert().doesNotContain("o-1", "4111")
        }
    }

    @Test
    fun `a round of several parts should be logged with the parts that failed, and shown by the first one's class`() {
        val report = LoopReport.open(context, "maintenance")
        val round = runBlocking {
            RoundFailures().apply {
                attempt<Unit>("a table") { error("The store is down.") }
                attempt("another") { "read" }.assert().isEqualTo("read")
                attempt<Unit>("a third") { throw IllegalArgumentException("Refused.") }
            }.failure()!!
        }
        round.suppressed.toList().assert().hasSize(1)

        val lines = runBlocking { logged { report.failed("maintain the tables", round) } }

        lines.single().formattedMessage.assert().contains("failed to maintain the tables: a table, a third failed; ")
        report.failing!!.error.assert().isEqualTo(IllegalStateException::class.java.name)
    }

    @Test
    fun `parts that all work, or are cancelled, should fail no round`(): Unit = runBlocking {
        val failures = RoundFailures()
        failures.attempt("one") { "read" }.assert().isEqualTo("read")
        failures.failure().assert().isNull()
        failures.throwAll()

        assertThrows<CancellationException> {
            failures.attempt<Unit>("two") { throw CancellationException("The loop stops.") }
        }
        failures.failure().assert().isNull()
    }

    @Test
    fun `the node should keep a report from its first failure to the next round that works`(): Unit = runBlocking {
        val report = LoopReport.open(context, "reads of shop")
        fatals.failingLoops.assert().isEmpty()

        now = 7
        report.failed("read", IllegalStateException())
        now = 9
        report.failed("read", IllegalArgumentException())

        fatals.failingLoops.assert().containsExactly(report)
        report.failing.assert().isEqualTo(LoopReport.Failing(7, 9, 2, IllegalArgumentException::class.java.name))
        report.toString().assert().contains("timer/timers/reads of shop", "rounds=2")

        report.succeeded()
        report.failing.assert().isNull()
        fatals.failingLoops.assert().isEmpty()
        // The next failure starts a run of its own.
        now = 20
        report.failed("read", IllegalStateException())
        report.failing!!.since.assert().isEqualTo(20L)
    }

    @Test
    fun `a cleared report should fail no more, and say nothing of it`(): Unit = runBlocking {
        val report = LoopReport.open(context, "writes of shop", onDemand = true)
        report.onDemand.assert().isTrue()
        report.failed("write", IllegalStateException())

        logged { report.clear() }.assert().isEmpty()

        report.failing.assert().isNull()
        fatals.failingLoops.assert().isEmpty()
    }

    @Test
    fun `a cancellation and an error should pass a round's report, counted as no failure of it`(): Unit = runBlocking {
        val report = LoopReport.open(context, "reads of shop")

        assertThrows<CancellationException> {
            report.attempt<Unit>("read") { throw CancellationException("The loop stops.") }
        }
        assertThrows<NotImplementedError> { report.attempt<Unit>("read") { throw NotImplementedError() } }

        report.failing.assert().isNull()
        fatals.failingLoops.assert().isEmpty()
    }

    @Test
    fun `a report outside a node should only log`(): Unit = runBlocking {
        val none = LoopReport.open(NodeFatals.NONE.contextOf(Component.NODE, "alone"), "alone")
        val alone = LoopReport.open(EmptyCoroutineContext, "alone")

        val lines = logged {
            listOf(none, alone).forEach { report ->
                report.name.assert().isEqualTo("alone")
                report.failed("read", IllegalStateException())
            }
            // Called by no loop: told as a failure of the work itself.
            reportRound<Unit>("read") { error("The store is down.") }.assert().isNull()
        }

        lines.map { it.level }.distinct().assert().containsExactly(Level.WARN)
        lines.map { it.formattedMessage.substringBefore(" failed") }.assert()
            .containsExactly("The loop alone", "The loop alone", "The loop read")
        NodeFatals.NONE.failingLoops.assert().isEmpty()
        fatals.failingLoops.assert().isEmpty()
    }

    @Test
    fun `a loop's rounds should report to the loop's own report, cleared as the loop stops`(): Unit = runBlocking {
        val rounds = AtomicInteger()
        val loop = scope.launchLoop("failing") {
            reportRound<Unit>("read") {
                rounds.incrementAndGet()
                error("The store is down.")
            }
            if (rounds.get() == 3) awaitCancellation()
        }
        eventually { rounds.get() == 3 && fatals.failingLoops.singleOrNull()?.failing?.rounds == 3L }
        fatals.failingLoops.single().let {
            it.name.assert().isEqualTo("node/test/failing")
            it.onDemand.assert().isFalse()
        }

        loop.cancelAndJoin()

        eventually { fatals.failingLoops.isEmpty() }
    }

    @Test
    fun `an error should still end a loop whose rounds failed, its end recorded and its report cleared`(): Unit =
        runBlocking {
            val rounds = AtomicInteger()
            val loop = scope.launchLoop("ending", onDemand = true) {
                reportRound<Unit>("read") {
                    if (rounds.incrementAndGet() == 3) throw NotImplementedError("not yet")
                    error("The store is down.")
                }
                delay(1)
            }

            withTimeout(5.seconds) { loop.join() }

            rounds.get().assert().isEqualTo(3)
            fatals.endedLoop!!.loop.assert().isEqualTo("ending")
            fatals.endedLoop!!.error.assert().isEqualTo(NotImplementedError::class.java.name)
            eventually { fatals.failingLoops.isEmpty() }
        }
}
