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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * A retry that fails again reparks its aggregate marked as a park marks it (#9784): an unrecoverable failure, or a
 * rejection on a subscription whose rejections are unrecoverable, leaves the entry [Recoverable.UNRECOVERABLE], so the
 * parked retries leave it to an operator. On `main` the repark kept the entry retryable.
 */
class ReparkRecoverabilityTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()

    /** Whether the ledger applies the next repark, its answer lost; then, whether its next read fails too. */
    private val answerLost = AtomicBoolean(false)
    private var readToo = false
    private val readFails = AtomicBoolean(false)
    private val replaces = AtomicInteger()
    private val replacedAfter = CopyOnWriteArrayList<ParkedAggregate?>()
    private val ledger = object : FailureLedger by inner {
        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
            inner.replace(before, after).also { changed ->
                if (changed) {
                    replaces.incrementAndGet()
                    replacedAfter += after
                }
                if (before != null && after != null && answerLost.getAndSet(false)) {
                    readFails.set(readToo)
                    error("The connection broke before the answer.")
                }
            }

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            check(!readFails.getAndSet(false)) { "The connection broke again." }
            return inner.row(subscription, ref)
        }
    }
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** What `x`'s version 2 fails with: a transient failure first, so the aggregate parks retryable. */
    private val failure = AtomicReference<Throwable?>(IllegalStateException("x-2 is broken for now"))

    private fun runtime(subscription: Subscription) = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds),
    ).also { started += it }

    private fun failingAtTwo(ref: AggregateRef, version: Int) {
        if (ref.id == "x" && version == 2) failure.get()?.let { throw it }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** Parks `x` from version 2 on [runtime], retryable; then has its retry fail with [then]. */
    private suspend fun reparkedAfter(runtime: SubscriptionRuntime, id: SubscriptionId, then: Throwable): Recoverable {
        repeat(3) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { ledger.parked(id, cart("x")) != null }
        ledger.parked(id, cart("x"))!!.recoverable.assert().isNotEqualTo(Recoverable.UNRECOVERABLE)
        failure.set(then)
        runtime.retry(id.name, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
        return ledger.parked(id, cart("x"))!!.recoverable
    }

    @Test
    fun `#9784 a retry that fails unrecoverably reparks its aggregate unrecoverable`(): Unit = runBlocking {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            failingAtTwo(entry.ref, entry.version)
        }
        reparkedAfter(runtime(subscription), ID, StorageRefusedException("The store refuses the value."))
            .assert().isEqualTo(Recoverable.UNRECOVERABLE)
    }

    @Test
    fun `#9784 a rejection reparks unrecoverable on a subscription whose rejections are`(): Unit = runBlocking {
        val subscription = Subscription.messages(NAME, "shop", rejectionsUnrecoverable = true) { entry ->
            failingAtTwo(entry.ref, entry.version)
            HandledEntry.NOTHING
        }
        val rejected = HandlingRejectedException(ErrorInfo("stock.refused", "No."), "The compensation is refused.")
        reparkedAfter(runtime(subscription), ID, rejected).assert().isEqualTo(Recoverable.UNRECOVERABLE)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `#10879 a repark whose answer was lost is marked unrecoverable all the same`(twice: Boolean): Unit =
        runBlocking {
            val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                failingAtTwo(entry.ref, entry.version)
            }
            answerLost.set(true)
            readToo = twice
            reparkedAfter(runtime(subscription), ID, StorageRefusedException("The store refuses the value."))
                .assert().isEqualTo(Recoverable.UNRECOVERABLE)
            answerLost.get().assert().isFalse()
            readFails.get().assert().isFalse()
        }

    @Test
    fun `a retry that fails transiently again reparks its aggregate retryable, as before`(): Unit = runBlocking {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            failingAtTwo(entry.ref, entry.version)
        }
        reparkedAfter(runtime(subscription), ID, IllegalStateException("x-2 is still broken"))
            .assert().isNotEqualTo(Recoverable.UNRECOVERABLE)
    }

    @Test
    fun `an unrecoverable retry failure persists UNRECOVERABLE in a single replace with no intermediate window`():
        Unit = runBlocking {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            failingAtTwo(entry.ref, entry.version)
        }
        val runtime = runtime(subscription)
        repeat(3) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { ledger.parked(ID, cart("x")) != null }
        val initial = checkNotNull(ledger.parked(ID, cart("x")))
        ParkedAggregates(inner).markRecoverable(initial.token, Recoverable.RECOVERABLE).changed.assert().isTrue()

        replaces.set(0)
        replacedAfter.clear()
        failure.set(StorageRefusedException("The store refuses the value."))
        runtime.retry(ID.name, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)

        replaces.get().assert().isEqualTo(1)
        replacedAfter.single()!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        ledger.parked(ID, cart("x"))!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
    }

    @Test
    fun `a transient retry failure preserves an operator's concurrent recoverable change on the standing entry`():
        Unit = runBlocking {
        val markedConcurrently = AtomicBoolean(false)
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x" && entry.version == 2 && markedConcurrently.get()) {
                val standing = checkNotNull(inner.parked(ID, cart("x")))
                ParkedAggregates(inner).markRecoverable(standing.token, Recoverable.RECOVERABLE)
                    .changed.assert().isTrue()
            }
            failingAtTwo(entry.ref, entry.version)
        }
        val runtime = runtime(subscription)
        repeat(3) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { ledger.parked(ID, cart("x")) != null }
        ledger.parked(ID, cart("x"))!!.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)

        markedConcurrently.set(true)
        failure.set(IllegalStateException("x-2 fails transiently while operator marks RECOVERABLE"))
        runtime.retry(ID.name, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)

        ledger.parked(ID, cart("x"))!!.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
    }

    private companion object {
        const val NAME = "reparking"
        val ID = SubscriptionId("shop", NAME)
    }
}
