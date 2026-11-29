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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's skip or retry of a parked aggregate while its partition moves to another node (#7309): the action is
 * the partition's owner's, taken from a request it reads from the ledger, never resolved behind its back, so the new
 * owner, which read the aggregate as parked when it started the partition, does not keep it parked.
 */
class ParkedHandoffTest {
    private val log = InMemoryEventLog(partitions = PARTITIONS)
    private val appender = Appender(log)
    private val checkpoints = InMemoryCheckpointStore()
    private val failing = AtomicBoolean(true)
    private val handled = CopyOnWriteArrayList<String>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** A runtime of the subscription over the shared log and checkpoints and [ledger], scanning its parked each [scan]. */
    private fun runtime(ledger: FailureLedger, scan: Duration = 1.hours): SubscriptionRuntime {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id.startsWith("x") && failing.get()) error("${entry.ref.id} is broken")
            handled += "${entry.ref.id}@${entry.version}"
        }
        val options = testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(SPEC, scanInterval = scan))
        return SubscriptionRuntime("group", log, checkpoints, ledger, listOf(subscription), options)
            .also { started += it }
    }

    /**
     * [runtime]'s operations, whose runner answers that it acts on an entry, then waits for [proceed] before it acts:
     * the window in which the partition moves.
     */
    private fun gated(
        runtime: SubscriptionRuntime,
        acted: CompletableDeferred<Unit>,
        proceed: CompletableDeferred<Unit>,
    ): ParkedOps {
        val scope = ParkedOps.Scope.of(runtime)
        val runner = checkNotNull(scope.runner())
        val gate = object : ParkedOps.Runner by runner {
            override suspend fun acts(subscription: String, ref: AggregateRef): Boolean =
                runner.acts(subscription, ref).also {
                    acted.complete(Unit)
                    proceed.await()
                }
        }
        val gatedScope = ParkedOps.Scope(scope.group, scope.ids, scope.ledger, scope.options, { gate }, scope.covers)
        return ParkedOps { listOf(gatedScope) }
    }

    /** Parks `x1` on [owner], which runs both partitions. */
    private suspend fun parkedOn(owner: SubscriptionRuntime, ledger: FailureLedger): ParkedAggregate {
        appender.append("x1")
        owner.start(setOf(0, 1))
        eventually { ledger.parked(ID, cart("x1")) != null }
        return checkNotNull(ledger.parked(ID, cart("x1")))
    }

    /** Hands both partitions from [old] to [next], which reads its parked aggregates as it starts them. */
    private suspend fun handOff(old: SubscriptionRuntime, next: SubscriptionRuntime) {
        old.stop()
        next.start(setOf(0, 1))
    }

    /** Waits until [runtime] has passed every entry appended so far, handled or held back. */
    private suspend fun passed(runtime: SubscriptionRuntime) =
        eventually { runtime.positions().all { it.watermark == (appender.ends[it.partition] ?: 0L) } }

    @Test
    fun `a skip whose partition moves after this node acts on it is left to the new owner, which handles what follows`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val old = runtime(ledger)
            val next = runtime(ledger, scan = 10.milliseconds)
            val parked = parkedOn(old, ledger)
            val acted = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()

            val skipping = async { gated(old, acted, proceed).skip(ID, cart("x1"), parked.failedAt) }
            acted.await()
            handOff(old, next)
            proceed.complete(Unit)
            val outcome = skipping.await()

            // The skip is the new owner's: it resolves the entry through its own worker, which parks it no longer.
            eventually { ledger.parked(ID, cart("x1")) == null }
            failing.set(false)
            appender.append("x1")
            passed(next)
            handled.assert().containsExactly("x1@2")
            outcome.assert().isEqualTo(ParkedOps.Outcome.REQUESTED)
        }

    @Test
    fun `a retry whose partition moves after this node acts on it is left to the new owner, not refused`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val old = runtime(ledger)
            val next = runtime(ledger, scan = 10.milliseconds)
            parkedOn(old, ledger)
            failing.set(false)
            val acted = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()

            val retrying = async { runCatching { gated(old, acted, proceed).retry(ID, cart("x1")) } }
            acted.await()
            handOff(old, next)
            proceed.complete(Unit)

            retrying.await().getOrThrow().assert().isEqualTo(ParkedOps.Outcome.REQUESTED)
            eventually { ledger.parked(ID, cart("x1")) == null }
            handled.assert().containsExactly("x1@1")
        }

    @Test
    fun `a worker that stops between its lookup and the action answers that the action is not its own`(): Unit =
        runBlocking {
            val inner = InMemoryFailureLedger()
            val armed = AtomicBoolean(false)
            var lookedUp = CompletableDeferred<Unit>()
            var proceed = CompletableDeferred<Unit>()
            // The runtime looks its worker up, then reads the ledger: the partition stops meanwhile.
            val ledger = object : FailureLedger by inner {
                override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
                    if (armed.compareAndSet(true, false)) {
                        lookedUp.complete(Unit)
                        proceed.await()
                    }
                    return inner.parked(subscription, ref)
                }
            }
            val runtime = runtime(ledger)
            parkedOn(runtime, ledger)

            /** [action] on [runtime], whose partitions stop between its worker's lookup and its call. */
            suspend fun <T> stoppedBetween(action: suspend () -> T): T {
                lookedUp = CompletableDeferred()
                proceed = CompletableDeferred()
                armed.set(true)
                val acting = async { runCatching { action() } }
                lookedUp.await()
                runtime.stop()
                proceed.complete(Unit)
                return acting.await().getOrThrow()
            }

            stoppedBetween { runtime.skip(NAME, cart("x1")) }.assert().isFalse()
            inner.parked(ID, cart("x1")).assert().isNotNull()
            runtime.start(setOf(0, 1))
            stoppedBetween { runtime.retry(NAME, cart("x1")) }.assert().isNull()
            inner.parked(ID, cart("x1")).assert().isNotNull()
            // Not running at all: neither acts, and a subscription the runtime does not have is refused all the same.
            assertThrows<IllegalArgumentException> { runBlocking { runtime.skip("Other.onCart", cart("x1")) } }
            runtime.skip(NAME, cart("x1")).assert().isFalse()
            runtime.retry(NAME, cart("x1")).assert().isNull()
            inner.parked(ID, cart("x1")).assert().isNotNull()
        }

    /**
     * The owner's scan takes [request] of `x1` from the ledger, and the partition stops before its worker acts on it:
     * the request is left again, for the partition's next owner.
     */
    private suspend fun leftAgainWhenStopped(request: LedgerRequest) {
        val inner = InMemoryFailureLedger()
        val taken = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val ledger = object : FailureLedger by inner {
            override suspend fun amend(
                subscription: SubscriptionId,
                ref: AggregateRef,
                amendment: ParkedAmendment,
            ): ParkedAggregate? = inner.amend(subscription, ref, amendment).also {
                if (amendment is ParkedAmendment.TakeRequest && it != null && taken.complete(Unit)) {
                    proceed.await()
                    resumed.complete(Unit)
                }
            }
        }
        val owner = runtime(ledger, scan = 10.milliseconds)
        parkedOn(owner, ledger)
        inner.amend(ID, cart("x1"), ParkedAmendment.Request(request))

        taken.await()
        val partition = Partitioner.partitionOf(cart("x1"), PARTITIONS)
        owner.stopPartition(partition)
        // The other one too: the scan then reads nothing, and nothing else waits for the ledger.
        owner.stopPartition(PARTITIONS - 1 - partition)
        proceed.complete(Unit)
        resumed.await()
        // Past its only wait: the run's rest takes the ledger uncontended and ends before the stop's join does.
        owner.stop()

        inner.parked(ID, cart("x1"))?.request.assert().isEqualTo(request)
    }

    @Test
    fun `a retry the owner took when its partition stopped is left again for the next owner`(): Unit = runBlocking {
        leftAgainWhenStopped(LedgerRequest.RETRY)
    }

    @Test
    fun `a skip the owner took when its partition stopped is left again for the next owner`(): Unit = runBlocking {
        leftAgainWhenStopped(LedgerRequest.SKIP)
    }

    private companion object {
        const val NAME = "ops"
        const val PARTITIONS = 2
        val ID = SubscriptionId("shop", NAME)
        val SPEC = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    }
}
