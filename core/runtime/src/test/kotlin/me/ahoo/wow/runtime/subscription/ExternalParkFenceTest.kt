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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * A park the due scan reads from the ledger is not applied to a worker that resolved the aggregate since the read
 * (#9781). On `main` an operator's skip between the scan's read and its park parked the aggregate again in the worker's
 * memory, by an entry the ledger no longer held: its next entry was completed unhandled, and the checkpoint moved past
 * it.
 */
class ExternalParkFenceTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()

    /** Set to hold the next scan's read that finds `x` unscheduled; [read] completes there, [release] ends it. */
    private val holding = AtomicBoolean(false)
    private val read = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()

    /** Run once by the next read of a parked entry, after it read the entry and before it answers. */
    private var afterRead: (suspend () -> Unit)? = null

    /** Run once by the next resolve, after the ledger resolved and before it answers. */
    private var afterResolve: (suspend () -> Unit)? = null

    private val ledger = object : FailureLedger by inner {
        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
            inner.replace(before, after).also {
                if (before != null && after == null) {
                    afterResolve?.also { afterResolve = null }?.invoke()
                }
            }

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            inner.row(subscription, ref).also { afterRead?.also { afterRead = null }?.invoke() }

        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> = inner.due(subscription, partitions, now, after, limit).also { page ->
            val unscheduled = page.any { it.ref == cart("x") && it.nextAttemptAt == null }
            if (unscheduled && holding.compareAndSet(true, false)) {
                read.complete(Unit)
                release.await()
            }
        }
    }

    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(
            Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "x" && entry.version == 2) error("x-2 is broken")
                handled.record(entry)
            },
        ),
        testOptions(maxAttempts = 1).copyWith(
            parked = ParkedRetryOptions(
                ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.hours),
                scanInterval = 5.milliseconds,
            ),
        ),
    )

    @AfterEach
    fun stop(): Unit = runBlocking {
        runtime.stop()
    }

    @Test
    fun `#9781 a skip between the scan's read and its park leaves the aggregate unparked`(): Unit = runBlocking {
        holding.set(true)
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        // The scan has read x's entry, not yet scheduled; the operator's skip resolves it before the scan parks it.
        read.await()
        runtime.skip(NAME, cart("x")).assert().isTrue()
        release.complete(Unit)

        appender.append("x")
        eventually { 3 in handled.versionsOf("x") }
        inner.parked(ID, cart("x")).assert().isNull()
    }

    @Test
    fun `#9781 a skip between a peer's notice's read and its park leaves the aggregate unparked`(): Unit = runBlocking {
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { inner.parked(ID, cart("x"))?.nextAttemptAt != null }
        // A peer's notice reads x's entry; the operator's skip resolves it before the notice parks it here.
        afterRead = { runtime.skip(NAME, cart("x")).assert().isTrue() }
        runtime.parkedExternally(ID, 0, cart("x"))
        inner.parked(ID, cart("x")).assert().isNull()

        appender.append("x")
        eventually { 3 in handled.versionsOf("x") }
    }

    /**
     * x parked; an operator's skip resolves the parking in the ledger, and before it ends in its worker a new failure
     * parks x anew as [anew] makes it of the one resolved (scheduled, so the scan leaves it), which its writer reads back
     * under a mark; the skip ends while that read is open. The new parking holds x's later entries back.
     */
    private suspend fun CoroutineScope.parkedAfterSkip(anew: (ParkedAggregate) -> ParkedAggregate) {
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { inner.parked(ID, cart("x"))?.nextAttemptAt != null }
        val first = inner.parked(ID, cart("x"))!!
        val resolved = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        afterResolve = {
            resolved.complete(Unit)
            gate.await()
        }
        val skip = async { runtime.skip(NAME, cart("x")) }
        resolved.await()
        ParkedAggregates(inner).park(anew(first).copyWith(nextAttemptAt = Long.MAX_VALUE)).changed.assert().isTrue()
        afterRead = {
            gate.complete(Unit)
            skip.await().assert().isTrue()
        }
        runtime.parkedStanding(ID, cart("x")).first.assert().isNotNull()

        // Its later entries are held back by the new parking, not handled live past it.
        appender.append("x")
        appender.append("y")
        eventually { 1 in handled.versionsOf("y") }
        delay(200)
        handled.versionsOf("x").assert().doesNotContain(3)
    }

    @Test
    fun `#9781 a parking written after a skip resolved the one before stays parked though the skip ends during its read`():
        Unit = runBlocking {
        parkedAfterSkip { it.copyWith(parkingId = "park-later", failedAt = it.failedAt + 1) }
    }

    @Test
    fun `#9781 a later parking by a node whose clock is behind stays parked though the skip ends during its read`():
        Unit = runBlocking {
        parkedAfterSkip {
            it.copyWith(
                parkingId = "park-clock-behind",
                failedAt = it.failedAt - 1,
                fromVersion = it.fromVersion + 1,
            )
        }
    }

    @Test
    fun `#9781 a later parking in the same millisecond stays parked though the skip ends during its read`(): Unit =
        runBlocking {
            parkedAfterSkip {
                it.copyWith(parkingId = "park-same-ms", fromVersion = it.fromVersion + 1)
            }
        }

    @Test
    fun `#9781 a skip between the deriving park's read and its park leaves the aggregate unparked`(): Unit = runBlocking {
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { inner.parked(ID, cart("x"))?.nextAttemptAt != null }
        // The deriving park reads back the parking it wrote; the operator's skip resolves it before the park.
        afterRead = { runtime.skip(NAME, cart("x")).assert().isTrue() }
        runtime.parkedStanding(ID, cart("x")).first.assert().isNotNull()
        inner.parked(ID, cart("x")).assert().isNull()

        appender.append("x")
        eventually { 3 in handled.versionsOf("x") }
    }

    @Test
    fun `the deriving park's read answers the entry and that the owner is elsewhere when no worker runs here`():
        Unit = runBlocking {
        ParkedAggregates(inner).park(ParkedAggregate.of(ID, cart("x"), 0, 1, "failed", 1)).changed.assert().isTrue()
        runtime.parkedStanding(ID, cart("x")).assert().isEqualTo(inner.parked(ID, cart("x")) to true)
        runtime.parkedStanding(ID, cart("y")).assert().isEqualTo(null to false)
    }

    private companion object {
        const val NAME = "fenced"
        val ID = SubscriptionId("shop", NAME)
    }
}
