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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Owner-side parked amendments (`Schedule`, `ClaimRetry`, `TakeRequest`, `ClaimRequest`) and automatic retries name
 * the parking they were decided against (`failedAt`), so a resolve and new park at revision 0 is never touched (#9385).
 */
class ParkedAmendmentFenceTest {
    private val subscriptionId = SubscriptionId("shop", NAME)
    private val spec = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 1.seconds)

    private fun entry(
        ref: AggregateRef,
        fromVersion: Int,
        reason: String,
        failedAt: Long,
        recoverable: Recoverable = Recoverable.UNKNOWN,
        skipOnly: Boolean = false,
        request: LedgerRequest? = null,
    ): ParkedAggregate = ParkedAggregate.of(
        subscription = subscriptionId,
        ref = ref,
        partition = 0,
        fromVersion = fromVersion,
        reason = reason,
        failedAt = failedAt,
        skipOnly = skipOnly,
        recoverable = recoverable,
        request = request,
    )

    private suspend fun setupRuntime(
        groupName: String,
        refs: List<AggregateRef>,
        ledger: FailureLedger,
        clock: TestClock,
        handler: suspend (SubscribedEntry) -> Unit = {},
    ): SubscriptionRuntime {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        refs.forEach { ref ->
            appender.append(ref.id)
            appender.append(ref.id)
        }
        val checkpoints = InMemoryCheckpointStore()
        checkpoints.saveAll(testGroup(groupName), listOf(Checkpoint.of(NAME, 0, refs.size * 2L)))
        val subscription = Subscription(NAME, SubscriptionFilter("shop"), handler = handler)
        return SubscriptionRuntime(
            testGroup(groupName),
            log,
            checkpoints,
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 1).copyWith(
                parked = ParkedRetryOptions(spec = spec, scanInterval = 5.milliseconds),
            ),
            clock,
        )
    }

    private fun holdBeforeAmend(
        stored: InMemoryFailureLedger,
        matches: (AggregateRef, ParkedAmendment) -> Boolean,
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        result: AtomicReference<ParkedAggregate?>,
    ): FailureLedger {
        val held = AtomicBoolean()
        return object : FailureLedger by stored {
            override suspend fun amend(
                subscription: SubscriptionId,
                ref: AggregateRef,
                amendment: ParkedAmendment,
            ): ParkedAggregate? {
                if (matches(ref, amendment) && held.compareAndSet(false, true)) {
                    entered.complete(Unit)
                    release.await()
                    return stored.amend(subscription, ref, amendment).also { result.set(it) }
                }
                return stored.amend(subscription, ref, amendment)
            }
        }
    }

    @Test
    fun `stale Schedule NEVER from resolved unrecoverable parking must not silence a newly parked recoverable entry`():
        Unit = runBlocking {
        val stored = InMemoryFailureLedger()
        val clock = TestClock()
        val ref = cart("aba-schedule")
        val scheduling = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staleResult = AtomicReference<ParkedAggregate?>()
        val ledger = holdBeforeAmend(
            stored,
            { _, a -> a is ParkedAmendment.Schedule && a.at == ParkedAggregate.NEVER },
            scheduling,
            release,
            staleResult,
        )
        val f1 = entry(ref, 1, "unrecoverable F1", clock.millis(), recoverable = Recoverable.UNRECOVERABLE)
        stored.park(f1).assert().isTrue()

        val retriesRun = AtomicInteger()
        val runtime = setupRuntime("aba-sched", listOf(ref), ledger, clock) { e ->
            if (e.version == 2) retriesRun.incrementAndGet()
        }
        try {
            runtime.start(setOf(0))
            withTimeout(10.seconds) { scheduling.await() }
            stored.resolveAnywhere(subscriptionId, ref, f1.failedAt).assert().isNotNull()
            clock.advance(50.milliseconds)
            stored.park(entry(ref, 2, "transient F2", clock.millis())).assert().isTrue()

            release.complete(Unit)
            clock.advance(5.seconds)
            eventually { stored.parked(subscriptionId, ref) == null }
            staleResult.get().assert().isNull()
            retriesRun.get().assert().isEqualTo(1)
        } finally {
            release.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `stale ClaimRetry from resolved due parking must not claim or execute a newly parked unrecoverable entry`():
        Unit = runBlocking {
        val stored = InMemoryFailureLedger()
        val clock = TestClock()
        val ref = cart("aba-claim")
        val claiming = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staleClaim = AtomicReference<ParkedAggregate?>()
        val ledger = holdBeforeAmend(stored, { _, a -> a is ParkedAmendment.ClaimRetry }, claiming, release, staleClaim)

        val f1 = entry(ref, 1, "transient F1", clock.millis() - 5_000)
        stored.park(f1).assert().isTrue()
        val executedV2 = AtomicInteger()
        val runtime = setupRuntime("aba-claim", listOf(ref), ledger, clock) { e ->
            if (e.version == 2) {
                executedV2.incrementAndGet()
                error("v2 is unrecoverable")
            }
        }
        try {
            runtime.start(setOf(0))
            withTimeout(10.seconds) { claiming.await() }
            stored.resolveAnywhere(subscriptionId, ref, f1.failedAt).assert().isNotNull()
            clock.advance(50.milliseconds)
            stored.park(entry(ref, 2, "unrecoverable F2", clock.millis(), recoverable = Recoverable.UNRECOVERABLE))
                .assert().isTrue()

            release.complete(Unit)
            eventually { stored.parked(subscriptionId, ref)?.nextAttemptAt == ParkedAggregate.NEVER }
            staleClaim.get().assert().isNull()
            executedV2.get().assert().isEqualTo(0)
            stored.parked(subscriptionId, ref)!!.retries.assert().isEqualTo(0)
        } finally {
            release.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `stale TakeRequest must not clear a request on a newly parked entry at revision 0`(): Unit = runBlocking {
        val stored = InMemoryFailureLedger()
        val clock = TestClock()
        val ref = cart("aba-take")
        val taking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staleTake = AtomicReference<ParkedAggregate?>()
        val ledger = holdBeforeAmend(stored, { _, a -> a is ParkedAmendment.TakeRequest }, taking, release, staleTake)

        val f1 = entry(ref, 1, "skip-only F1", clock.millis(), skipOnly = true, request = LedgerRequest.RETRY)
        stored.park(f1).assert().isTrue()
        val runtime = setupRuntime("aba-take", listOf(ref), ledger, clock)
        try {
            runtime.start(setOf(0))
            withTimeout(10.seconds) { taking.await() }
            stored.resolveAnywhere(subscriptionId, ref, f1.failedAt).assert().isNotNull()
            clock.advance(50.milliseconds)
            stored.park(entry(ref, 2, "retryable F2", clock.millis(), request = LedgerRequest.RETRY)).assert().isTrue()

            release.complete(Unit)
            eventually { stored.parked(subscriptionId, ref) == null }
            staleTake.get().assert().isNull()
        } finally {
            release.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `stale ClaimRequest must not claim or skip a newly parked entry at revision 0`(): Unit = runBlocking {
        val stored = InMemoryFailureLedger()
        val clock = TestClock()
        val ref = cart("aba-claim-req")
        val claiming = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staleClaim = AtomicReference<ParkedAggregate?>()
        val ledger =
            holdBeforeAmend(stored, { _, a -> a is ParkedAmendment.ClaimRequest }, claiming, release, staleClaim)

        val f1 = entry(ref, 1, "skip F1", clock.millis(), request = LedgerRequest.SKIP)
        stored.park(f1).assert().isTrue()
        val runtime = setupRuntime("aba-claim-req", listOf(ref), ledger, clock)
        try {
            runtime.start(setOf(0))
            withTimeout(10.seconds) { claiming.await() }
            stored.resolveAnywhere(subscriptionId, ref, f1.failedAt).assert().isNotNull()
            clock.advance(50.milliseconds)
            stored.park(entry(ref, 2, "unrecoverable F2", clock.millis(), recoverable = Recoverable.UNRECOVERABLE))
                .assert().isTrue()

            release.complete(Unit)
            eventually { stored.parked(subscriptionId, ref)?.nextAttemptAt == ParkedAggregate.NEVER }
            staleClaim.get().assert().isNull()
            stored.parked(subscriptionId, ref)!!.fromVersion.assert().isEqualTo(2)
        } finally {
            release.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `automatic retry whose parking is replaced after ClaimRetry must not execute the new parking`(): Unit =
        runBlocking {
            val stored = InMemoryFailureLedger()
            val clock = TestClock()
            val ref = cart("aba-post-claim")
            val claimed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val held = AtomicBoolean()
            val ledger = object : FailureLedger by stored {
                override suspend fun amend(
                    subscription: SubscriptionId,
                    ref: AggregateRef,
                    amendment: ParkedAmendment,
                ): ParkedAggregate? = stored.amend(subscription, ref, amendment).also { result ->
                    if (amendment is ParkedAmendment.ClaimRetry && result != null && held.compareAndSet(false, true)) {
                        claimed.complete(Unit)
                        release.await()
                    }
                }
            }

            val f1 = entry(ref, 1, "transient F1", clock.millis() - 5_000)
            stored.park(f1).assert().isTrue()
            val executedV2 = AtomicInteger()
            val runtime = setupRuntime("aba-post", listOf(ref), ledger, clock) { e ->
                if (e.version == 2) {
                    executedV2.incrementAndGet()
                    error("v2 is unrecoverable")
                }
            }
            try {
                runtime.start(setOf(0))
                withTimeout(10.seconds) { claimed.await() }
                stored.resolveAnywhere(subscriptionId, ref, f1.failedAt).assert().isNotNull()
                clock.advance(50.milliseconds)
                stored.park(entry(ref, 2, "unrecoverable F2", clock.millis(), recoverable = Recoverable.UNRECOVERABLE))
                    .assert().isTrue()

                release.complete(Unit)
                eventually { stored.parked(subscriptionId, ref)?.nextAttemptAt == ParkedAggregate.NEVER }
                executedV2.get().assert().isEqualTo(0)
                stored.parked(subscriptionId, ref)!!.fromVersion.assert().isEqualTo(2)
            } finally {
                release.complete(Unit)
                runtime.stop()
            }
        }

    private companion object {
        const val NAME = "aba-retrying"
    }
}
