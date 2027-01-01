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
package me.ahoo.wow.spi.observation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** Several observers as one: each told of everything in order, one that fails isolated from the work and the others. */
class CompositeObserverTest {
    private val ref = AggregateType("shop", "cart").ref("t", "c-1")
    private val command = Command("c", "r", ref, Any())
    private val stream =
        EventStreamRecord(ref, 1, "c", "r", "shop.cart.Open", 0, listOf(EventRecord("e", 1, "{}")), Scope.NONE)
    private val timer = Timer(
        id = "i",
        owner = ref,
        key = "k",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = ref,
        commandType = "shop.cart.Close",
        body = "{}",
        sourceRequestId = "req-i",
        sourceAppendId = "append-1",
    )
    private val told = CopyOnWriteArrayList<String>()

    private class Trace(name: String) : TraceContext() {
        override val fields: Map<String, String> = mapOf("traceparent" to name)
    }

    /** An observer that records what it is told under [name], its stages in [traced] when it traces. */
    private inner class Recording(private val name: String, private val traced: Trace? = null) : Observer {
        private fun stage(stage: String): Observation = object : Observation {
            override val context: CoroutineContext = traced as CoroutineContext? ?: EmptyCoroutineContext

            override fun outcome(outcome: ObservedOutcome) {
                told += "$name $stage $outcome"
            }

            override fun failed(error: Throwable) {
                told += "$name $stage failed"
            }

            override fun end() {
                told += "$name $stage end"
            }
        }

        override fun admitting(context: String, aggregate: String, command: String, trace: Map<String, String>) =
            stage("admit")

        override fun executing(command: Command<*>, commandType: String) = stage("execute")

        override fun deciding(command: Command<*>) = stage("decide")

        override fun appending(stream: EventStreamRecord) = stage("append")

        override fun handling(
            group: CheckpointGroup,
            subscription: String,
            context: String,
            stream: EventStreamRecord,
            trace: Map<String, String>,
            topic: String?,
        ) = stage("handle")

        override fun firing(timer: Timer) = stage("fire")

        override fun observed(event: ObservedEvent) {
            told += "$name ${event.javaClass.simpleName}"
        }

        override fun resuming(trace: Map<String, String>): CoroutineContext =
            traced as CoroutineContext? ?: EmptyCoroutineContext
    }

    /** An observer that fails at whatever it is told. */
    private object Failing : Observer {
        override fun executing(command: Command<*>, commandType: String): Observation = error("broken")

        override fun observed(event: ObservedEvent) = error("broken")

        override fun resuming(trace: Map<String, String>): CoroutineContext = error("broken")
    }

    @Test
    fun `none should be no observer, and one should be guarded as several are`() {
        Observer.of(emptyList()).assert().isSameAs(Observer.NONE)
        val one = Observer.of(listOf(Recording("a")))
        one.executing(command, "shop.cart.Open").end()
        told.assert().containsExactly("a execute end")
        // One that fails alone fails no work either: not at its stage, its event, nor its trace.
        val failing = Observer.of(listOf(Failing))
        failing.executing(command, "shop.cart.Open").assert().isSameAs(Observation.NONE)
        failing.observed(ObservedEvent.ReservationLost("shop"))
        failing.resuming(emptyMap()).assert().isSameAs(EmptyCoroutineContext)
        Observer.of(listOf(Observer.NONE)).deciding(command).assert().isSameAs(Observation.NONE)
    }

    @Test
    fun `every observer should be told of every stage and event, in order`() {
        val observer = Observer.of(listOf(Recording("a"), Recording("b")))
        listOf(
            observer.admitting("shop", "cart", "Open", emptyMap()),
            observer.executing(command, "shop.cart.Open"),
            observer.deciding(command),
            observer.appending(stream),
            observer.handling(CheckpointGroup.of(LeaseGroup.of("", "shop")), "s", "shop", stream, emptyMap(), null),
            observer.firing(timer),
        ).forEach { observation ->
            observation.outcome(ObservedOutcome.OK)
            observation.failed(IllegalStateException())
            observation.end()
        }
        observer.observed(ObservedEvent.ReservationLost("shop"))
        told.filter { it.startsWith("a ") }.map { it.removePrefix("a ") }.assert()
            .isEqualTo(told.filter { it.startsWith("b ") }.map { it.removePrefix("b ") })
        told.take(2).assert().containsExactly("a admit ok", "b admit ok")
        told.takeLast(2).assert().containsExactly("a ReservationLost", "b ReservationLost")
        observer.toString().assert().startsWith("CompositeObserver(")
    }

    @Test
    fun `the work should go on in the first observer's trace, or none`() {
        val first = Trace("first")
        val observer = Observer.of(
            listOf(Recording("plain"), Recording("traced", first), Recording("late", Trace("late")))
        )
        observer.executing(command, "shop.cart.Open").context.assert().isSameAs(first)
        observer.resuming(mapOf("traceparent" to "t")).assert().isSameAs(first)
        Observer.of(
            listOf(Recording("a"), Recording("b"))
        ).resuming(emptyMap()).assert().isSameAs(EmptyCoroutineContext)
        // A stage no observer observes is no observation.
        Observer.of(listOf(Observer.NONE, Observer.NONE)).deciding(command).assert().isSameAs(Observation.NONE)
    }

    @Test
    fun `a failing observer should neither fail the work nor keep the others from being told`() {
        val observer = Observer.of(listOf(Failing, Recording("a"), Failing))
        observer.executing(command, "shop.cart.Open").end()
        observer.observed(ObservedEvent.ReservationLost("shop"))
        observer.observed(ObservedEvent.ReservationLost("shop"))
        observer.resuming(emptyMap()).assert().isSameAs(EmptyCoroutineContext)
        told.assert().containsExactly("a execute end", "a ReservationLost", "a ReservationLost")
        // A failing stage of one observer among several is that observer's alone.
        val failingEnd = object : Observer {
            override fun deciding(command: Command<*>): Observation = object : Observation {
                override fun end() = error("broken")
            }
        }
        Observer.of(listOf(failingEnd, Recording("b"))).deciding(command).end()
        told.last().assert().isEqualTo("b decide end")
        // So is the stage of one observer alone, or of the only one of several that observes it.
        Observer.of(listOf(failingEnd)).deciding(command).end()
        Observer.of(listOf(failingEnd, Observer.NONE)).deciding(command).end()
    }

    @Test
    fun `an observer that throws an error should be left out of that call, the others still told`() {
        listOf(NotImplementedError("TODO"), StackOverflowError("deep")).forEach { error ->
            told.clear()
            val erring = object : Observer {
                override fun executing(command: Command<*>, commandType: String): Observation = throw error

                override fun deciding(command: Command<*>): Observation = object : Observation {
                    override fun end() = throw error
                }

                override fun observed(event: ObservedEvent) = throw error

                override fun resuming(trace: Map<String, String>): CoroutineContext = throw error
            }
            val observer = Observer.of(listOf(erring, Recording("a")))
            val thrown = runCatching {
                observer.executing(command, "shop.cart.Open").end()
                observer.deciding(command).end()
                observer.observed(ObservedEvent.ReservationLost("shop"))
                observer.resuming(emptyMap())
            }.exceptionOrNull()
            thrown.assert().describedAs(error.javaClass.name).isNull()
            told.assert().describedAs(error.javaClass.name)
                .containsExactly("a execute end", "a decide end", "a ReservationLost")
        }
    }

    @Test
    fun `an observer's fatal error is thrown as it is`() {
        listOf(OutOfMemoryError("heap"), InternalError("vm")).forEach { failure ->
            val erring = object : Observer {
                override fun executing(command: Command<*>, commandType: String): Observation = throw failure
            }
            val observer = Observer.of(listOf(erring, Recording("a")))
            runCatching { observer.executing(command, "shop.cart.Open") }.exceptionOrNull().assert()
                .describedAs(failure.javaClass.name).isSameAs(failure)
        }
    }

    @Test
    fun `an observer's failure is warned by classes alone, then at most once a minute with the count held back`() {
        val time = TestTimeSource()
        val erring = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation =
                throw NotImplementedError("secret-value")
        }
        val bare = NotImplementedError().apply { stackTrace = emptyArray() }
        val silent = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation = throw bare
        }
        val observer = CompositeObserver(listOf(erring, silent), RepeatedWarnings(1.minutes, time))
        val lines = warnings {
            repeat(3) { observer.executing(command, "shop.cart.Open") }
            time += 1.minutes
            observer.executing(command, "shop.cart.Open")
        }
        val ofErring = lines.filter { it.contains(erring.javaClass.name) }
        ofErring.assert().hasSize(2)
        ofErring[0].assert().contains("failed with kotlin.NotImplementedError at ").doesNotContain("secret-value")
        ofErring[1].assert().contains("(2 more since the last warning)")
        lines.first { it.contains(silent.javaClass.name) }.assert()
            .contains("failed with kotlin.NotImplementedError; the work goes on without it.")
    }

    @Test
    fun `an observer's own cancellation, or an observation whose context throws, should be left out`() {
        val cancelled = CancellationException("its own withTimeout")
        val cancelling = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation = throw cancelled
        }
        val contextless = object : Observer {
            override fun deciding(command: Command<*>): Observation = object : Observation {
                override val context: CoroutineContext get() = throw NotImplementedError("context")
            }
        }
        val interrupting = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation =
                throw InterruptedException("join")
        }
        listOf(
            listOf(cancelling, Recording("a")),
            listOf(interrupting, Recording("a")),
            listOf(contextless),
            listOf(contextless, Recording("a"))
        ).forEach {
            val observer = Observer.of(it)
            runCatching {
                observer.executing(command, "shop.cart.Open").end()
                observer.deciding(command).context
            }.exceptionOrNull().assert().isNull()
            Thread.interrupted().assert().isFalse()
        }
    }

    @Test
    fun `each observer failure is logged at debug with the throwable in full, held back or not`() {
        val erring = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation =
                throw NotImplementedError("secret-value")
        }
        val observer = CompositeObserver(listOf(erring), RepeatedWarnings(1.minutes, TestTimeSource()))
        val debug = records { repeat(3) { observer.executing(command, "shop.cart.Open") } }
            .filter { it.level == java.util.logging.Level.FINE }
        debug.assert().hasSize(3)
        debug.forEach {
            it.thrown.assert().isInstanceOf(NotImplementedError::class.java)
            it.thrown.message.assert().isEqualTo("secret-value")
        }
    }

    private fun warnings(block: () -> Unit): List<String> =
        records(block).filter { it.level == java.util.logging.Level.WARNING }.map { it.message }

    private fun records(block: () -> Unit): List<java.util.logging.LogRecord> {
        val logger = java.util.logging.Logger.getLogger(CompositeObserver::class.java.name)
        val level = logger.level
        logger.level = java.util.logging.Level.ALL
        val records = CopyOnWriteArrayList<java.util.logging.LogRecord>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) {
                records += record
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            block()
            return records.toList()
        } finally {
            logger.removeHandler(handler)
            logger.level = level
        }
    }
}
