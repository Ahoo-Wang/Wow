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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * A fatal error below what the work of a subscription failed with is the node's, as one thrown bare is (#11233): no
 * attempt follows it, and nothing is parked for it. A stack overflow below a failure, and a cancellation a fatal error
 * caused, stay the entry's own failures.
 */
class NestedFatalFailuresTest {
    private val filter = SubscriptionFilter("shop")

    private class Ended(val fatals: NodeFatals, val parked: Boolean)

    /** How [subscription] ends the first entry of an aggregate: with a fatal error of the node's, or parked. */
    private suspend fun endedBy(subscription: Subscription): Ended {
        val log = InMemoryEventLog(partitions = 1)
        val ledger = InMemoryFailureLedger()
        val fatals = NodeFatals("node-1")
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 2, stopTimeout = 100.milliseconds),
            fatals = fatals,
        )
        suspend fun parked() = ledger.parked(SubscriptionId("shop", NAME), cart("x")) != null
        runtime.start(setOf(0))
        try {
            Appender(log).append("x")
            eventually { fatals.isFatal || parked() }
        } finally {
            runtime.stop()
        }
        return Ended(fatals, parked())
    }

    private suspend fun assertFatalAlone(
        wrapper: (Throwable?) -> Throwable = { IllegalStateException("The wrapper.", it) },
        harmless: List<Throwable> = listOf(overflown(wrapper), cancelledByFatal()),
        failing: (Throwable) -> Subscription,
    ) {
        carrying(OutOfMemoryError("heap"), wrapper).forEach { failure ->
            val ended = endedBy(failing(failure))
            ended.fatals.first!!.component.assert().isEqualTo(Component.SUBSCRIPTION)
            ended.fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
            ended.parked.assert().describedAs(failure.toString()).isFalse()
        }
        harmless.forEach { failure ->
            val ended = endedBy(failing(failure))
            ended.fatals.isFatal.assert().describedAs(failure.toString()).isFalse()
            ended.parked.assert().describedAs(failure.toString()).isTrue()
        }
    }

    @Test
    fun `below what a handler failed with`(): Unit = runBlocking {
        assertFatalAlone { failure -> Subscription(NAME, filter) { throw failure } }
    }

    @Test
    fun `below the rejection a handler ended with`(): Unit = runBlocking {
        val rejected = { cause: Throwable? ->
            HandlingRejectedException(ErrorInfo("cart.forbidden", "No."), "x is refused.", cause)
        }
        assertFatalAlone(rejected, listOf(overflown(rejected))) { failure ->
            Subscription(NAME, filter) { throw failure }
        }
    }

    @Test
    fun `below what a run failed with`(): Unit = runBlocking {
        assertFatalAlone { failure ->
            Subscription.batching(NAME, filter, maxRun = 16, runHandler = { throw failure }) {
                error("It fails alone too.")
            }
        }
    }

    @Test
    fun `below what decoding an entry of a run failed with`(): Unit = runBlocking {
        assertFatalAlone { failure ->
            Subscription.batching(
                NAME,
                filter,
                maxRun = 16,
                decoder = EntryDecoder { _, _, _ -> throw failure },
                runHandler = { entries -> RunHandled(entries.size, null) },
            ) {}
        }
    }

    /** Whether a sink whose preparing throws [failure] makes the node fatal, rather than pausing the partition. */
    private suspend fun preparingIsFatal(failure: Throwable): Boolean {
        val sink = object : PreparableSink {
            override suspend fun prepare(): Unit = throw failure
        }
        val subscription = Subscription.sink(
            name = NAME,
            filter = filter,
            startFrom = StartFrom.BEGINNING,
            decoder = EntryDecoder.RECORDS,
            takesEventless = false,
            externalSink = ExternalSink(preparation = SinkPreparation(sink)),
        ) {}
        val fatals = NodeFatals("node-1")
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            InMemoryEventLog(partitions = 1),
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(subscription),
            testOptions(stopTimeout = 100.milliseconds),
            fatals = fatals,
        )
        runtime.start(setOf(0))
        try {
            eventually { fatals.isFatal || runtime.paused().isNotEmpty() }
        } finally {
            runtime.stop()
        }
        return fatals.isFatal
    }

    @Test
    fun `below what preparing a sink failed with`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("heap")
        val cancelled = CancellationException("The client's own.").apply { addSuppressed(fatal) }
        (carrying(fatal) + cancelled).forEach { failure ->
            preparingIsFatal(failure).assert().describedAs(failure.toString()).isTrue()
        }
        listOf(overflown(), cancelledByFatal()).forEach { failure ->
            preparingIsFatal(failure).assert().describedAs(failure.toString()).isFalse()
        }
    }

    private companion object {
        const val NAME = "nested"
    }
}
