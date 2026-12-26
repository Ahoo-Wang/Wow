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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * An operator's request the owner cannot do (#7335): a retry of an entry that can only be skipped. The owner takes it
 * off the entry and runs nothing, rather than claim it, which nothing would ever settle.
 */
class ParkedRequestRefusedTest {
    private val id = SubscriptionId("shop", "refused")
    private val ref = cart("x")
    private val ledger = InMemoryFailureLedger()
    private val retries = ParkedRetries(
        { testGroup("group") },
        ledger,
        ParkedRetryOptions(ParkedRetrySpec(maxRetries = 0)),
        TestClock(),
        ParkedNotifier.NONE,
    )
    private val calls = AtomicInteger()
    private val worker = mockk<SubscriptionWorker> {
        every { paused } returns null
        every { retryPermits } returns Semaphore(1)
        coEvery { retry(ref, any()) } coAnswers {
            calls.incrementAndGet()
            RetryOutcome.PARKED
        }
    }

    @Test
    fun `a retry asked of an entry that can only be skipped is refused, its request taken off, and nothing runs`():
        Unit = runTest {
        ParkedAggregates(
            ledger
        ).park(ParkedAggregate.of(id, ref, 0, 1, "gone", 0, skipOnly = true, request = LedgerRequest.RETRY))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            retries.scan(scope, listOf(id), setOf(0)) { entries -> entries.map { worker } }
            testScheduler.runCurrent()

            calls.get().assert().isEqualTo(0)
            val refused = ledger.parked(id, ref)!!
            refused.request.assert().isNull()
            refused.nextAttemptAt.assert().isNull()
        } finally {
            scope.cancel()
        }
    }
}
