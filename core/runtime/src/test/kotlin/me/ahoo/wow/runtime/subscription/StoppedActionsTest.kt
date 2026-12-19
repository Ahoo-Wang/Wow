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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * A retry or a skip that a stop of its partition ends answers as its KDoc promises, [RetryOutcome.NOT_HERE] or false
 * (#9783), so its caller ([ParkedOps]) leaves the request for the next owner. On `main` it threw the stop's
 * `CancellationException` out of the caller's own coroutine. A running retry, a queued skip and a running skip are held
 * in `ParkedRetryRunTest`, `StopAbandonsTest` and `SubscriptionParkingTest`; this one queues a skip behind a retry.
 */
class StoppedActionsTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val failing = AtomicBoolean(true)
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** Held at that read of `x`'s entry (0 for none); [entered] completes there. */
    private val holdAtRead = AtomicInteger(0)
    private val reads = AtomicInteger()
    private val entered = CompletableDeferred<Unit>()

    private val ledger = object : FailureLedger by inner {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            if (ref == cart("x") && reads.incrementAndGet() == holdAtRead.get()) hold()
            return inner.parked(subscription, ref)
        }

        private suspend fun hold() {
            entered.complete(Unit)
            awaitCancellation()
        }
    }

    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(
            Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "x" && entry.version == 2 && failing.get()) error("x-2 is broken")
            },
        ),
        testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds),
    ).also { started += it }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    private suspend fun parkedFromTwo() {
        repeat(3) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { inner.parked(ID, cart("x")) != null }
        failing.set(false)
    }

    @Test
    fun `#9783 a skip queued behind a running retry answers false when the partition stops`(): Unit = runBlocking {
        parkedFromTwo()
        // The retry's run holds at its own read of the entry in the lane (the third read); the skip queues behind it.
        reads.set(0)
        holdAtRead.set(3)
        val retrying = async { runtime.retry(NAME, cart("x")) }
        entered.await()
        val skipping = async { runCatching { runtime.skip(NAME, cart("x")) } }
        // Time for the skip to queue in the lane behind the retry: nothing it does there can be observed.
        delay(200.milliseconds)
        runtime.stopPartition(0)

        skipping.await().getOrThrow().assert().isFalse()
        retrying.await().assert().isEqualTo(RetryOutcome.NOT_HERE)
        inner.parked(ID, cart("x")).assert().isNotNull()
    }

    private companion object {
        const val NAME = "stopping"
        val ID = SubscriptionId("shop", NAME)
    }
}
