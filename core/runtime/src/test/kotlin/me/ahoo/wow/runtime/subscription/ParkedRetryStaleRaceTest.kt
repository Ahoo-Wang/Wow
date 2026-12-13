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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.ledger.LedgerCommands
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * FailureLedger concurrency-fence tests covering:
 * - #8996: an operator's retry naming `failedAt` refuses a parking made anew since as STALE without running the
 *   handler, both before enqueue and once queued in the aggregate's lane, via [ParkedOps.retry] and [LedgerCommands].
 * - #8949: a subscription skip (at once and on request via [ParkedRetries]) resolves conditionally in one write,
 *   never erasing a parking made anew right before the resolve.
 * - #8988: an earlier park merged at the same millisecond as a standing parking receives a distinct `failedAt`,
 *   clears standing operator requests, and fences both retries and skips naming the earlier parking.
 */
class ParkedRetryStaleRaceTest {
    private val shop = "shop"
    private val cartType = AggregateType(shop, "cart")
    private val id = SubscriptionId(shop, "s")
    private val ref = cartType.ref("t", "o-1")
    private val runtimes = ArrayList<SubscriptionRuntime>()
    private val handled = AtomicInteger()

    private val subscription = Subscription("s", SubscriptionFilter(shop, setOf("cart"))) { _ ->
        handled.incrementAndGet()
    }

    /**
     * Wraps [InMemoryFailureLedger] to trigger a single concurrent write at a chosen [parked] read, [resolve], or
     * [amend] call.
     */
    private class RacingLedger(
        val delegate: InMemoryFailureLedger = InMemoryFailureLedger()
    ) : FailureLedger by delegate {
        @Volatile
        var armReadAt: Int? = null

        @Volatile
        var onRead: (suspend () -> Unit)? = null

        @Volatile
        var onBeforeResolve: (suspend () -> Unit)? = null

        @Volatile
        var onAfterClaimRequest: (suspend () -> Unit)? = null

        private val reads = AtomicInteger()

        fun resetReads() = reads.set(0)

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            val stored = delegate.parked(subscription, ref)
            val target = armReadAt
            if (target != null && reads.incrementAndGet() == target) {
                armReadAt = null
                onRead?.invoke()
            }
            return stored
        }

        override suspend fun resolve(
            subscription: SubscriptionId,
            ref: AggregateRef,
            partition: Int,
            parking: Long?,
        ): ParkedAggregate? {
            onBeforeResolve?.let { action ->
                onBeforeResolve = null
                action()
            }
            return delegate.resolve(subscription, ref, partition, parking)
        }

        override suspend fun amend(
            subscription: SubscriptionId,
            ref: AggregateRef,
            amendment: ParkedAmendment,
        ): ParkedAggregate? {
            val result = delegate.amend(subscription, ref, amendment)
            if (result != null && amendment is ParkedAmendment.ClaimRequest) {
                onAfterClaimRequest?.let { action ->
                    onAfterClaimRequest = null
                    action()
                }
            }
            return result
        }
    }

    private fun group(name: String) = CheckpointGroup.of(LeaseGroup.of(shop, name))

    private fun stream(version: Int): EventStreamRecord = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.cart.Act",
        commitTime = 1_000L + version,
        events = listOf(EventRecord("$cartType.Added", 1, "{}")),
        scope = Scope.NONE,
    )

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        runtimes.forEach { it.stop() }
        runtimes.clear()
    }

    private suspend fun startedRuntime(
        name: String,
        ledger: FailureLedger,
        log: InMemoryEventLog,
        sub: Subscription = subscription,
        options: SubscriptionOptions = testOptions(),
    ): SubscriptionRuntime = SubscriptionRuntime(
        group(name),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(sub),
        options,
        Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC),
    ).also {
        runtimes += it
        it.start(setOf(0))
    }

    private suspend fun reparkAt(ledger: InMemoryFailureLedger, from: Long, to: Long) {
        ledger.repark(
            ParkedAggregate(id, ref, partition = 0, fromVersion = 1, reason = "parked anew", failedAt = to),
            from = 0,
            parking = from,
        ).assert().isTrue()
    }

    @Test
    fun `a retry that names its parking refuses one another writer made before worker read as stale (#8996)`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            log.append(stream(1))
            val ledger = RacingLedger()
            ledger.delegate.park(ParkedAggregate(id, ref, 0, 1, "first failure", 1_000L))
            val runtime = startedRuntime("retry-race-before-worker", ledger, log)
            val ops = ParkedOps.of(listOf(runtime))

            // Repark right after locate's read (read #2 is acts/placeOf; worker read sees 2_000L).
            ledger.resetReads()
            ledger.onRead = { reparkAt(ledger.delegate, from = 1_000L, to = 2_000L) }
            ledger.armReadAt = 2

            val answered = ops.retry(id, ref, failedAt = 1_000L)
            val standingFailedAt = ledger.delegate.parked(id, ref)?.failedAt
            "outcome=$answered, standingFailedAt=$standingFailedAt, handled=${handled.get()}".assert()
                .isEqualTo("outcome=STALE, standingFailedAt=2000, handled=0")
        }

    @Test
    fun `a retry that names its parking refuses one another writer made while queued in the lane as stale (#8996)`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        log.append(stream(1))
        val ledger = RacingLedger()
        ledger.delegate.park(ParkedAggregate(id, ref, 0, 1, "first failure", 1_000L))
        val runtime = startedRuntime("retry-race-in-lane", ledger, log)
        val ops = ParkedOps.of(listOf(runtime))

        // Read 1: locate, Read 2: acts->placeOf, Read 3: runtime.retry->placeOf, Read 4: worker.retry.
        // Repark at read #4 (after worker read 1_000L, before ParkedRetryRun.runRetry reads in the lane).
        ledger.resetReads()
        ledger.onRead = { reparkAt(ledger.delegate, from = 1_000L, to = 2_000L) }
        ledger.armReadAt = 4

        val answered = ops.retry(id, ref, failedAt = 1_000L)
        val standingFailedAt = ledger.delegate.parked(id, ref)?.failedAt
        "outcome=$answered, standingFailedAt=$standingFailedAt, handled=${handled.get()}".assert()
            .isEqualTo("outcome=STALE, standingFailedAt=2000, handled=0")
    }

    @Test
    fun `RetryParked ledger command refuses a parking replaced before the run with LEDGER_STALE naming the new time`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        log.append(stream(1))
        val ledger = RacingLedger()
        ledger.delegate.park(ParkedAggregate(id, ref, 0, 1, "first failure", 1_000L))
        val runtime = startedRuntime("retry-command-stale", ledger, log)
        val commands = LedgerCommands(ParkedOps.of(listOf(runtime)))

        // Read 1: LedgerCommands current, Read 2: ParkedOps.locate, Read 3: acts->placeOf.
        ledger.resetReads()
        ledger.onRead = { reparkAt(ledger.delegate, from = 1_000L, to = 2_000L) }
        ledger.armReadAt = 3

        val wire = CommandWire(
            type = Ledger.RETRY_PARKED,
            id = "cmd-1",
            requestId = "req-1",
            ref = AggregateType(shop, "cart").ref("t", "o-1"),
            body = WowJson.mapper.valueToTree(RetryParked.of("s", ref, failedAt = 1_000L)),
            causation = Causation("corr-1", "ops"),
            replyTo = ReplyTo(Ledger.OPS_CONTEXT, "ops.saga", ref, 1),
        )
        val error = commands.execute(wire)
        error.assert().isNotNull()
        error!!.code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
        error.message.assert().contains("2000").contains("1000")
        handled.get().assert().isEqualTo(0)
        ledger.delegate.parked(id, ref)!!.failedAt.assert().isEqualTo(2_000L)
    }

    @Test
    fun `an at-once skip naming F1 resolves conditionally in one write so a repark before resolve stands (#8949)`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        log.append(stream(1))
        val ledger = RacingLedger()
        ledger.delegate.park(ParkedAggregate(id, ref, 0, 1, "first failure", 1_100L))
        val runtime = startedRuntime("skip-single-write", ledger, log)
        val ops = ParkedOps.of(listOf(runtime))

        ledger.onBeforeResolve = { reparkAt(ledger.delegate, from = 1_100L, to = 1_200L) }

        ops.skip(id, ref, failedAt = 1_100L).assert().isEqualTo(ParkedOps.Outcome.STALE)
        ledger.delegate.parked(id, ref)!!.failedAt.assert().isEqualTo(1_200L)
    }

    @Test
    fun `a requested skip claimed on F1 does not remove F2 reparked after the claim (#8949, #8988)`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            log.append(stream(1))
            val ledger = RacingLedger()
            ledger.delegate.park(ParkedAggregate(id, ref, 0, 1, "first failure", 1_100L))
            ledger.delegate.amend(id, ref, ParkedAmendment.Request(LedgerRequest.SKIP, 1_100L))

            val reparked = CompletableDeferred<Unit>()
            ledger.onAfterClaimRequest = {
                reparkAt(ledger.delegate, from = 1_100L, to = 1_200L)
                reparked.complete(Unit)
            }
            val options = testOptions().copyWith(
                parked = ParkedRetryOptions(
                    spec = ParkedRetrySpec(maxRetries = 0, initialBackoff = 1.hours),
                    scanInterval = 10.milliseconds,
                ),
            )
            startedRuntime("requested-skip-fence", ledger, log, options = options)

            withTimeout(10.seconds) { reparked.await() }
            // Give the claimed skip's lane item time to run; it must leave F2 intact.
            eventually(5.seconds) {
                val standing = ledger.delegate.parked(id, ref)
                standing != null && standing.failedAt == 1_200L && standing.nextAttemptAt == ParkedAggregate.NEVER
            }
            ledger.delegate.parked(id, ref)!!.let { standing ->
                standing.failedAt.assert().isEqualTo(1_200L)
                standing.request.assert().isNull()
            }
        }

    @Test
    fun `same-millisecond former-member adoption fences a running retry and clears a standing request (#8988)`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        log.append(stream(1))
        log.append(stream(2))
        val sharedId = SubscriptionId(shop, "shared")
        val memberId = SubscriptionId(shop, "member-a")
        val ledger = InMemoryFailureLedger()
        // Standing shared entry at v2 with a SKIP request at failedAt = 5_000L.
        ledger.park(ParkedAggregate(sharedId, ref, 0, fromVersion = 2, reason = "shared v2", failedAt = 5_000L))
        ledger.amend(sharedId, ref, ParkedAmendment.Request(LedgerRequest.SKIP, 5_000L))

        val inRetry = CompletableDeferred<Unit>()
        val finishRetry = CompletableDeferred<Unit>()
        val holdOnce = AtomicReference<CompletableDeferred<Unit>?>(inRetry)
        val sharedSub = Subscription.saga(
            name = "shared",
            filter = SubscriptionFilter(shop, setOf("cart")),
            memberNames = listOf("member-a"),
        ) { entry ->
            if (entry.version == 2) {
                holdOnce.getAndSet(null)?.let { gate ->
                    gate.complete(Unit)
                    finishRetry.await()
                }
            }
            handled.incrementAndGet()
            HandledEntry.NOTHING
        }
        val options = testOptions().copyWith(
            parked = ParkedRetryOptions(
                spec = ParkedRetrySpec(maxRetries = 0, initialBackoff = 1.hours),
                scanInterval = 1.hours,
            ),
        )
        val runtime = startedRuntime("equal-ms-merge", ledger, log, sub = sharedSub, options = options)

        // Start a retry of the standing v2 entry at failedAt = 5_000L and pause inside its handler.
        val retrying = async { runtime.retry("shared", ref, failedAt = 5_000L) }
        withTimeout(10.seconds) { inRetry.await() }

        // While the retry is running, a rolling-upgrade node parks member-a at v1 in the EXACT same millisecond
        // (failedAt = 5_000L) and adoption merges it into the shared subscription.
        ledger.park(ParkedAggregate(memberId, ref, 0, fromVersion = 1, reason = "member v1", failedAt = 5_000L))
        FormerMemberEntries({ group("equal-ms-merge") }, ledger).adopt(sharedSub, listOf(0))

        // Let the v2 retry finish: its resolve names 5_000L and MUST NOT erase the merged v1 entry.
        finishRetry.complete(Unit)
        retrying.await().assert().isEqualTo(RetryOutcome.PARKED)

        val standing = ledger.parked(sharedId, ref)!!
        standing.fromVersion.assert().isEqualTo(1)
        standing.reason.assert().isEqualTo("member v1")
        standing.request.assert().isNull()
        (standing.failedAt != 5_000L).assert().isTrue()

        // A REST skip naming the old 5_000L is also refused as STALE.
        ParkedOps.of(listOf(runtime)).skip(sharedId, ref, failedAt = 5_000L)
            .assert().isEqualTo(ParkedOps.Outcome.STALE)
        ledger.parked(sharedId, ref).assert().isEqualTo(standing)
    }
}
