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
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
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

    /** How many reads of the target's entry pass before holding at [readHeld] until [proceed]; -1 for none. */
    private val holdAt = AtomicInteger(-1)
    private val readHeld = CompletableDeferred<Unit>()
    private val proceed = CompletableDeferred<Unit>()

    private val gated = object : FailureLedger by ledger {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            val found = ledger.parked(subscription, ref)
            val ours = ref == order("o-1") && currentCoroutineContext()[OperatorSkip] != null
            if (ours && holdAt.get() >= 0 && holdAt.getAndDecrement() == 0) {
                readHeld.complete(Unit)
                proceed.await()
            }
            return found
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
            holdAt.set(0)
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

        holdAt.set(0)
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
    fun `a skip held after TimerRunner's own ledger read while a retry parks anew cancels nothing and is stale`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("down")
        store.put(timer("pay"))
        val runner = TimerRunner(SHOP, store, gated, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
        val f1 = parkedAt()!!

        // Read 0 is ParkedOps.locate; read 1 is TimerRunner.skip's own ledger check (#8949).
        holdAt.set(1)
        val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
        val skipping = async(OperatorSkip()) { ops.skip(id, order("o-1"), f1) }
        withTimeout(10.seconds) { readHeld.await() }

        // While skip is paused after its ledger check, a retry resolves F1 and parks pay anew at F2.
        clock.advance(1.seconds)
        runner.retry(order("o-1")).assert().isEqualTo(1)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
        val f2 = parkedAt()!!
        (f2 != f1).assert().isTrue()

        proceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        status("pay").status.assert().isEqualTo(TimerStatus.PARKED)
        parkedAt().assert().isEqualTo(f2)
    }

    @Test
    fun `a retry naming F1 held after locate while a retry parks anew is stale and leaves the new parking intact`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("down")
        store.put(timer("pay"))
        val runner = TimerRunner(SHOP, store, gated, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
        val f1 = parkedAt()!!

        // Read 1 is TimerRunner.retry's own ledger check (#8996).
        holdAt.set(1)
        val ops = ParkedOps { listOf(ParkedOps.Scope.of(testGroup("group"), runner, 1)) }
        val retrying = async(OperatorSkip()) { ops.retry(id, order("o-1"), f1) }
        withTimeout(10.seconds) { readHeld.await() }

        clock.advance(1.seconds)
        runner.retry(order("o-1")).assert().isEqualTo(1)
        awaitUntil { status("pay").status == TimerStatus.PARKED && parkedAt() != null }
        val f2 = parkedAt()!!
        (f2 != f1).assert().isTrue()

        proceed.complete(Unit)
        retrying.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        status("pay").status.assert().isEqualTo(TimerStatus.PARKED)
        parkedAt().assert().isEqualTo(f2)
    }
}
