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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's skip of a parked timer target, acted on at once, names the parking it discards (#7422, as #7421 for a
 * subscription). A retry may resolve that parking and the timer fail again and park its target anew between the
 * check of that time, as `locate` reads the entry, and the cancel: the skip then cancels a parking nobody looked at.
 * It must answer STALE and leave the timer parked.
 */
class TimerSkipStaleTest : TimerRunnerFixtures() {
    private val id = SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION)

    /** Marks the operator's skip's coroutine: the read the gate holds is its own, never a loop's. */
    private class OperatorSkip : AbstractCoroutineContextElement(OperatorSkip) {
        companion object Key : CoroutineContext.Key<OperatorSkip>
    }

    /** Once set, the skip's next read of the target's entry is held at [readHeld] until [proceed]: `locate`'s. */
    private val armed = AtomicBoolean(false)
    private val readHeld = CompletableDeferred<Unit>()
    private val proceed = CompletableDeferred<Unit>()

    private val gated = object : FailureLedger by ledger {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            val found = ledger.parked(subscription, ref)
            val skips = currentCoroutineContext()[OperatorSkip] != null
            if (ref == order("o-1") && skips && armed.compareAndSet(true, false)) {
                readHeld.complete(Unit)
                proceed.await()
            }
            return found
        }
    }

    /** Once set, the skip's next settle cancelling a timer waits at [settleHeld] until [settleProceed]. */
    private val armSettle = AtomicBoolean(false)
    private val settleHeld = CompletableDeferred<Unit>()
    private val settleProceed = CompletableDeferred<Unit>()

    private val gatedStore = object : TimerStore by store {
        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            val skips = currentCoroutineContext()[OperatorSkip] != null
            if (skips && changes.any { it.next.status == TimerStatus.CANCELLED } && armSettle.compareAndSet(true, false)) {
                settleHeld.complete(Unit)
                settleProceed.await()
            }
            return store.settle(changes)
        }
    }

    private suspend fun parkedAt(): Long? = ledger.parked(id, order("o-1"))?.failedAt

    @Test
    fun `a skip of a parking that a retry resolved, the timer parked again since, is stale and cancels nothing`(): Unit =
        runTimerTest {
            answers["pay"] = IllegalStateException("down")
            store.put(timer("pay"))
            val runner = TimerRunner(SHOP, store, gated, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
            val f1 = parkedAt()!!

            // The operator's skip of F1, held once `locate` has read the entry.
            armed.set(true)
            val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
            val skipping = async(OperatorSkip()) { ops.skip(id, order("o-1"), f1) }
            withTimeout(10.seconds) { readHeld.await() }

            // Meanwhile a retry resolves F1, and the timer, sent again, fails again and parks its target at F2.
            clock.advance(1.seconds)
            runner.retry(order("o-1")).assert().isEqualTo(1)
            awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
            val f2 = parkedAt()!!
            (f2 != f1).assert().isTrue()

            proceed.complete(Unit)
            skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
            // The parking at F2 stands: the timer is still parked, its entry still there, for the operator to read.
            status("pay").status.assert().isEqualTo(TimerStatus.PARKED)
            parkedAt().assert().isEqualTo(f2)
            ops.skip(id, order("o-1"), f2).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            status("pay").outcome.assert().isEqualTo(TimerOutcomes.SKIPPED)
        }

    @Test
    fun `a skip of a parking that a retry resolved, nothing parked since, finds nothing to skip`(): Unit = runTimerTest {
        answers["pay"] = IllegalStateException("down")
        store.put(timer("pay"))
        val runner = TimerRunner(SHOP, store, gated, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
        val f1 = parkedAt()!!

        armed.set(true)
        val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
        val skipping = async(OperatorSkip()) { ops.skip(id, order("o-1"), f1) }
        withTimeout(10.seconds) { readHeld.await() }

        // Meanwhile a retry resolves F1, and the timer, sent again, fires.
        answers.remove("pay")
        runner.retry(order("o-1")).assert().isEqualTo(1)
        awaitUntil { status("pay").status == TimerStatus.FIRED }

        proceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        status("pay").outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
        parkedAt().assert().isNull()
    }

    @Test
    fun `a skip held right before timer settle while retry re-parks at F2 cancels nothing and answers STALE (#8949)`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("down")
        store.put(timer("pay"))
        val runner = TimerRunner(SHOP, gatedStore, gated, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
        val f1 = parkedAt()!!

        // Hold the skip AFTER TimerRunner.skip already passed its ledger.parked check, right before store.settle!
        armSettle.set(true)
        val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
        val skipping = async(OperatorSkip()) { ops.skip(id, order("o-1"), f1) }
        withTimeout(10.seconds) { settleHeld.await() }

        // Meanwhile retry resolves F1, and the timer fails again and parks at F2.
        clock.advance(1.seconds)
        runner.retry(order("o-1")).assert().isEqualTo(1)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() == f1 + 1_000 }
        val f2 = parkedAt()!!

        settleProceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        status("pay").status.assert().isEqualTo(TimerStatus.PARKED)
        parkedAt().assert().isEqualTo(f2)
    }

    /** How the operator is left without the answer of a resolve that the ledger applied. */
    enum class Lost { BROKEN_CONNECTION, CALLER_GONE }

    @ParameterizedTest
    @EnumSource(Lost::class)
    fun `#10898 a timer parked while a skip runs keeps its entry though the answer of its resolve is lost`(lost: Lost) =
        runTimerTest {
            val atResolve = CompletableDeferred<Unit>()
            val broken = CompletableDeferred<Unit>()
            val losing = object : FailureLedger by ledger {
                override suspend fun resolveAnywhere(
                    subscription: SubscriptionId,
                    ref: AggregateRef,
                    parking: Long?,
                ): ParkedAggregate? = ledger.resolveAnywhere(subscription, ref, parking).also {
                    atResolve.complete(Unit)
                    broken.await()
                }
            }
            answers["pay"] = IllegalStateException("down")
            store.put(timer("pay"))
            val runner = TimerRunner(SHOP, store, losing, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
            val f1 = parkedAt()!!
            val skipping = async { runCatching { runner.skip(order("o-1"), f1) } }
            withTimeout(10.seconds) { atResolve.await() }

            // Another timer of the target parked before that resolve, whose entry stood for it as well.
            val other = timer("other")
            store.put(other)
            val parked = other.copyWith(status = TimerStatus.PARKED, attempts = 1, outcome = "down")
            store.settle(listOf(TimerChange(other, parked)))
            when (lost) {
                Lost.BROKEN_CONNECTION -> broken.completeExceptionally(IllegalStateException("The connection broke."))
                Lost.CALLER_GONE -> {
                    skipping.cancel()
                    broken.complete(Unit)
                }
            }
            skipping.join()

            status("pay").outcome.assert().isEqualTo(TimerOutcomes.SKIPPED)
            store.parked(order("o-1")).map { it.key }.assert().containsExactly("other")
            parkedAt().assert().isNotNull()
        }

    @Test
    fun `a fenced timer retry is stale when replaced before running and not parked when resolved (#8996)`(): Unit =
        runTimerTest {
            answers["pay"] = IllegalStateException("down")
            store.put(timer("pay"))
            val runner = TimerRunner(SHOP, store, gated, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
            val f1 = parkedAt()!!

            armed.set(true)
            val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
            val retrying = async(OperatorSkip()) { ops.retry(id, order("o-1"), f1) }
            withTimeout(10.seconds) { readHeld.await() }

            clock.advance(1.seconds)
            runner.retry(order("o-1")).assert().isEqualTo(1)
            awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() == f1 + 1_000 }
            val f2 = parkedAt()!!

            proceed.complete(Unit)
            retrying.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
            status("pay").status.assert().isEqualTo(TimerStatus.PARKED)
            parkedAt().assert().isEqualTo(f2)

            // Retrying with F2 resolves it; a subsequent fenced retry of F2 finds NOT_PARKED.
            answers.remove("pay")
            ops.retry(id, order("o-1"), f2).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            awaitUntil { status("pay").status == TimerStatus.FIRED }
            ops.retry(id, order("o-1"), f2).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        }

    @Test
    fun `a fenced timer retry whose parking resolves between locate and retry answers NOT_PARKED (#8996)`(): Unit =
        runTimerTest {
            answers["pay"] = IllegalStateException("down")
            store.put(timer("pay"))
            val runner = TimerRunner(SHOP, store, gated, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
            val f1 = parkedAt()!!

            armed.set(true)
            val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
            val retrying = async(OperatorSkip()) { ops.retry(id, order("o-1"), f1) }
            withTimeout(10.seconds) { readHeld.await() }

            answers.remove("pay")
            runner.retry(order("o-1")).assert().isEqualTo(1)
            awaitUntil { status("pay").status == TimerStatus.FIRED }

            proceed.complete(Unit)
            retrying.await().assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
            status("pay").outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            parkedAt().assert().isNull()
        }
}
