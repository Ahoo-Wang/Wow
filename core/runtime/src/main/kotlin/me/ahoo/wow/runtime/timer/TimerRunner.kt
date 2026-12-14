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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.cluster.PartitionWork
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TimerTriggerResult
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import java.time.Clock
import java.time.Instant
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Fires the timers of one log group of one bounded [context] in the partitions this node
 * owns: the node's [TimerLoop] reads them from [store] and sends them, the runner holds what it loaded and what is
 * being sent per partition ([startPartition], [stopPartition], driven by the partition leases,
 * [me.ahoo.wow.runtime.cluster.PartitionOwnership]), so a timer is sent by the owner of its owner's partition. A new
 * owner reads the store again: nothing is handed over.
 *
 * **Sending one**: from the row as loaded, with no read of it again. One due longer ago than
 * [TimerOptions.expiresAfter] is cancelled as `EXPIRED`. Otherwise the runner first claims it with one conditional
 * write from the loaded row (PENDING to FIRING, due again at the claim's deadline, [TimerOptions.claimTtl]): a
 * timer cancelled or rescheduled after it was loaded fails the claim and is not sent. Claimed, [firer] sends it, its
 * request id `timer#slot`, and its outcome becomes a conditional change of the claimed row ([TimerChange]), written
 * with the others of the round in one batch ([flush]). A claim left by a node that died lapses at its deadline, and
 * the next owner of the partition claims and sends the timer again, deduplicated by its request id:
 *
 * - committed, already committed (a duplicate: sent before, whose outcome was not recorded), unchanged or rejected:
 *   its slot fired; a rule due once is then FIRED, a recurring one PENDING at its next slot, back in the wheel. A rejection is the target's state guard doing its work, not a
 *   failure: it is neither retried nor handed to `@OnRejected`;
 * - sent to another context's command topic: FIRED with the outcome `SENT` once the broker acknowledged it;
 * - a technical failure (a contended or unknown outcome, a failing store, no transport, a target whose clock is too
 *   far behind, [me.ahoo.wow.runtime.wait.ResultCodes.SCHEDULE_NOT_DUE]): the timer stays PENDING, due again after
 *   [TimerOptions.retry]'s backoff, until its attempts are spent; its target is then recorded in the failure ledger
 *   under [TimerOptions.PARKED_SUBSCRIPTION] and the timer PARKED, in that order, for an operator to [retry] or [skip].
 *   A ledger that fails to record it leaves the timer PENDING, its last attempt made again after the backoff;
 * - refused as busy ([me.ahoo.wow.runtime.wait.ResultCodes.BUSY]): backpressure, not a failure:
 *   the timer stays PENDING, due again after [TimerOptions.retry]'s first backoff, its attempts as
 *   they were, up to [TimerOptions.maxBusyRetries] times in a row on this node; one refusal more counts as a failed
 *   attempt, so a target that stays busy parks the timer in the end, as a subscription's backpressure does.
 *
 * A claim, a send's retry or an operator's retry moves only the timer's [Timer.dueAt]: every send of the slot carries the slot's own due
 * time ([Timer.slotDueAt]), so its target never decides it before then. A recurring timer whose slot is
 * past due by more than one time of its rule when it is claimed is caught up first ([ScheduleSlots.caughtUp]): a
 * coalescing rule sends only the latest slot due, the others counted as skipped; an expired slot of a recurring rule
 * moves on to its next slot instead of cancelling the timer.
 *
 * **A rule this node cannot step through**: everything the runner computes from a timer's rule for a send (the slot
 * caught up, whether it expired, the slot after it) is computed before the claim, so nothing is sent while the rule
 * cannot be read. A stored rule that fails there (an expression or a time zone this node does not read,
 * [UnreadableScheduleRuleException]) is a failed attempt like any technical failure: the timer, claimed first, stays
 * PENDING at its slot as loaded, due again after [TimerOptions.retry]'s backoff, and is parked only once its attempts
 * are spent, with a reason naming its schedule's key and the part that fails. With the defaults that is 511 s of
 * backoff from the first attempt to the park (1 + 2 + ... + 256 s; the tenth attempt parks with no wait), less when the
 * timer already failed attempts: failed sends count toward the same attempts. It is more when the ledger write at the
 * park fails, each failure waiting the last attempt's backoff (5 min with the defaults) before that attempt is made
 * again, or when a node that reads the rule is refused by a busy target, whose refusals wait without spending an
 * attempt. Nor is it a bound on the time taken: a claim that lapses after a node stops mid-attempt adds to that. A node
 * that reads the rule, owning the partition by then (a rolling upgrade), fires it within those attempts with no
 * operator; after the park an operator's [retry] runs them again. Either way the slot as loaded is then sent,
 * coalesced into a later slot as its rule's misfire says, or expired: unreadable-rule retries and parks preserve the
 * slot's [Timer.expireFrom] apart from [Timer.dueAt] (#8201), so [TimerOptions.expiresAfter] still judges the slot
 * from when it was due before those retries, while a later slot it is coalesced into is judged from its own time and
 * a send-failure retry or operator retry of a failed send is judged from the [Timer.dueAt] its retry set. A timer
 * cancelled or rescheduled since it was loaded fails the claim and is neither retried, parked nor entered in the ledger.
 *
 * At least once, applied once: a crash after sending and before writing sends the timer again, and its target finds
 * the request id committed already.
 *
 * **A lapsed claim of a slot not due yet**, which only a manual run or fire takes ([ManualJobClaims.claim], [fireNow]) and
 * a node that died inside it leaves, is put back PENDING at its slot's time, with no send and no attempt counted: the
 * loop claims only slots that are due, so its target would refuse it as not due, and its attempts would be spent on a
 * slot that was never late.
 */
@InternalWowApi
class TimerRunner(
    val context: String,
    internal val store: TimerStore,
    internal val ledger: FailureLedger,
    private val firer: TimerFirer,
    private val loop: TimerLoop,
    /** The reasons a failed send parks its target with, and the timer records as its outcome: the node's. */
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
    private val timeSource: TimeSource = loop.timeSource,
) : PartitionWork {
    internal val options: TimerOptions get() = loop.options
    internal val clock: Clock get() = loop.clock
    private val parts = ConcurrentHashMap<Int, Part>()

    /** The claims manual `@OnSchedule` job runs take on their job instances' tick timers. */
    internal val manualJobs = ManualJobClaims(this)

    /** What this runner works out from a timer's rule before the claim, and logs when it cannot read the rule. */
    internal val ruleReading = TimerRuleReading(loop)

    /** What the ledger parks this context's targets under: its [TimerOptions.PARKED_SUBSCRIPTION]. */
    val parkedSubscription: SubscriptionId = SubscriptionId(context, TimerOptions.PARKED_SUBSCRIPTION)
    private val settling = ConcurrentLinkedQueue<Settling>()

    /** The partitions whose timers this runner sends now. */
    val partitions: Set<Int> get() = parts.keys.toSortedSet()

    /** Starts sending the timers of [partition], which the node has just acquired; nothing when it does already. */
    override suspend fun startPartition(partition: Int) {
        parts.computeIfAbsent(partition) { Part(it) }
        loop.register(this)
    }

    /**
     * Stops sending the timers of [partition]: the node hands it off. A command being sent is cancelled; if it reached
     * its target, the new owner sends it again and the target finds it committed. What was sent is written first.
     */
    override suspend fun stopPartition(partition: Int) {
        parts.remove(partition)?.job?.cancelAndJoin()
        flush()
    }

    /** Stops every partition. */
    override suspend fun stop() {
        parts.keys.toList().forEach { stopPartition(it) }
        loop.unregister(this)
    }

    /**
     * Immediately claims, fires, and settles the pending timer of [owner] under [key] synchronously, returning the
     * full execution outcome. Uses the same conditional [TimerStore.settle] claim and local partition tracking as the
     * firing loop so [TimerLoop] never fires the same slot concurrently or again.
     */
    @Suppress("TooGenericExceptionCaught") // Non-fatal failures release the claim and report FAILED to the caller.
    internal suspend fun fireNow(owner: AggregateRef, key: String, now: Instant? = null): TimerTriggerResult {
        val realNow = loop.clock.millis()
        val effectiveInstant = now ?: Instant.ofEpochMilli(realNow)
        val loaded = store.find(owner, key) ?: return TimerTriggerResult(
            status = TriggerStatus.NOT_FOUND,
            owner = owner,
            key = key,
            now = effectiveInstant,
            reason = "No schedule '$key' exists for $owner.",
        )
        notPendingResult(owner, key, effectiveInstant, loaded, realNow)?.let { return it }
        val probe = probeNextSlot(loaded, realNow).getOrElse { failure ->
            return TimerTriggerResult(
                status = TriggerStatus.FAILED,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = loaded.id,
                timerStatus = loaded.status,
                reason = "The rule of schedule '$key' on $owner cannot be read: ${classification.reasonOf(failure)}",
            )
        }
        val part = parts[loaded.partition]
        if (part != null && !reserveLocal(part, loaded.id)) {
            return TimerTriggerResult(
                status = TriggerStatus.IN_PROGRESS,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = loaded.id,
                timerStatus = TimerStatus.FIRING,
                reason = "The schedule '$key' of $owner is currently firing.",
            )
        }
        return executeClaimedFire(owner, key, loaded, probe, part, now, realNow, effectiveInstant)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun probeNextSlot(loaded: Timer, realNow: Long): Result<Timer?> = try {
        Result.success(ScheduleSlots.afterFired(loaded, realNow))
    } catch (failure: Throwable) {
        if (Fatals.isFatal(failure)) {
            throw failure
        }
        Result.failure(failure)
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private suspend fun executeClaimedFire(
        owner: AggregateRef,
        key: String,
        loaded: Timer,
        probe: Timer?,
        part: Part?,
        now: Instant?,
        realNow: Long,
        effectiveInstant: Instant,
    ): TimerTriggerResult {
        var claimed: Timer? = null
        var sent: TimerFireResult? = null
        val restored = restoredPending(loaded)
        try {
            val claim = claimOf(loaded, realNow)
            if (!store.settle(listOf(TimerChange(loaded, claim))).single()) {
                return raceLostResult(owner, key, effectiveInstant, store.find(owner, key), realNow)
            }
            claimed = claim
            val firedResult = fireDetailed(claim, now?.toEpochMilli(), realNow).also { sent = it }
            if (firedResult.failed != null) {
                val failed = putBack(claim, restored, reasonOf(firedResult))
                claimed = null
                offer(failed)
                return TimerTriggerResult(
                    status = TriggerStatus.FAILED,
                    owner = owner,
                    key = key,
                    now = effectiveInstant,
                    timerId = loaded.id,
                    timerStatus = failed.status,
                    commands = listOf(firedResult.command),
                    reason = failed.outcome,
                )
            }
            val next = fired(claim, checkNotNull(firedResult.outcome).value, loop.clock.millis(), probe)
            store.settle(listOf(TimerChange(claim, next)))
            claimed = null
            offer(next)
            return TimerTriggerResult(
                status = TriggerStatus.EXECUTED,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = loaded.id,
                timerStatus = next.status,
                commands = listOf(firedResult.command),
            )
        } catch (cancelled: CancellationException) {
            claimed?.let { runCatching { putBack(it, restored, classification.reasonOf(cancelled)) } }
            throw cancelled
        } catch (failure: Exception) {
            claimed?.let { runCatching { putBack(it, restored, classification.reasonOf(failure)) } }
            return TimerTriggerResult(
                status = TriggerStatus.FAILED,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = loaded.id,
                timerStatus = restored.status,
                commands = sent?.let { listOf(it.command) }.orEmpty(),
                reason = classification.reasonOf(failure),
            )
        } finally {
            part?.sending?.remove(loaded.id)
        }
    }

    private fun claimOf(loaded: Timer, realNow: Long): Timer = loaded.copyWith(
        status = TimerStatus.FIRING,
        dueAt = realNow + options.claimTtl.inWholeMilliseconds,
    )

    /**
     * Puts [claimed] back as [restored] after a fire that failed for [reason], which it records: the send's outcome may
     * be unknown, so a manual run of the slot waits for the slot's own tick (#9014). Never cut by the fire's
     * cancellation (its caller gone), which may come after its send reached the target.
     */
    private suspend fun putBack(claimed: Timer, restored: Timer, reason: String): Timer =
        restored.copyWith(outcome = reason).also {
            withContext(NonCancellable) { store.settle(listOf(TimerChange(claimed, it))) }
        }

    /** Why a fire failed: its command's error, else its failure as the node classifies it. */
    private fun reasonOf(fired: TimerFireResult): String =
        fired.command.error?.message ?: classification.reasonOf(checkNotNull(fired.failed))

    /** The partition [partition] this runner sends, or null when it does not own it. */
    internal fun partOf(partition: Int): Part? = parts[partition]

    internal fun reserveLocal(part: Part, timerId: String): Boolean = synchronized(part) {
        if (!part.sending.add(timerId)) {
            return false
        }
        part.wheel.removeIf { it.id == timerId }
        true
    }

    internal fun restoredPending(loaded: Timer): Timer = if (loaded.status == TimerStatus.PENDING) {
        loaded
    } else {
        loaded.copyWith(
            status = TimerStatus.PENDING,
            dueAt = loaded.slotDueAt,
        )
    }

    private fun notPendingResult(
        owner: AggregateRef,
        key: String,
        effectiveInstant: Instant,
        loaded: Timer,
        realNow: Long,
    ): TimerTriggerResult? = when (loaded.status) {
        TimerStatus.CANCELLED -> TimerTriggerResult(
            status = TriggerStatus.NOT_FOUND,
            owner = owner,
            key = key,
            now = effectiveInstant,
            timerId = loaded.id,
            timerStatus = loaded.status,
            reason = "The schedule '$key' of $owner is already cancelled.",
        )

        TimerStatus.FIRED -> TimerTriggerResult(
            status = TriggerStatus.NOT_FOUND,
            owner = owner,
            key = key,
            now = effectiveInstant,
            timerId = loaded.id,
            timerStatus = loaded.status,
            reason = "The schedule '$key' of $owner has already fired.",
        )

        TimerStatus.PARKED -> TimerTriggerResult(
            status = TriggerStatus.PARKED,
            owner = owner,
            key = key,
            now = effectiveInstant,
            timerId = loaded.id,
            timerStatus = loaded.status,
            reason = "The schedule '$key' of $owner is parked (${loaded.outcome.orEmpty()}); retry or skip it under /wow/ops/parked.",
        )

        TimerStatus.FIRING -> if (loaded.dueAt > realNow) {
            TimerTriggerResult(
                status = TriggerStatus.IN_PROGRESS,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = loaded.id,
                timerStatus = loaded.status,
                reason = "The schedule '$key' of $owner is currently firing.",
            )
        } else {
            null
        }

        TimerStatus.PENDING -> null
    }

    private fun raceLostResult(
        owner: AggregateRef,
        key: String,
        effectiveInstant: Instant,
        current: Timer?,
        realNow: Long,
    ): TimerTriggerResult {
        if (current == null) {
            return TimerTriggerResult(
                status = TriggerStatus.NOT_FOUND,
                owner = owner,
                key = key,
                now = effectiveInstant,
                reason = "No schedule '$key' exists for $owner.",
            )
        }
        return notPendingResult(owner, key, effectiveInstant, current, realNow) ?: TimerTriggerResult(
            status = TriggerStatus.IN_PROGRESS,
            owner = owner,
            key = key,
            now = effectiveInstant,
            timerId = current.id,
            timerStatus = current.status,
            reason = "The schedule '$key' of $owner changed concurrently before it could be claimed.",
        )
    }

    private suspend fun fireDetailed(timer: Timer, effectiveNow: Long?, realNow: Long): TimerFireResult {
        val detailed = firer as? DetailedTimerFirer
        if (detailed != null) {
            return detailed.fireDetailed(timer, effectiveNow, realNow)
        }
        val outcome = firer.fire(timer)
        val observed = ObservedOutcome.entries.firstOrNull { it.value == outcome } ?: ObservedOutcome.COMMITTED
        val status = when (observed) {
            ObservedOutcome.REJECTED -> CommandOutcomeStatus.REJECTED
            ObservedOutcome.DUPLICATE -> CommandOutcomeStatus.DUPLICATE
            ObservedOutcome.UNCHANGED -> CommandOutcomeStatus.UNCHANGED
            ObservedOutcome.SENT -> CommandOutcomeStatus.SENT
            else -> CommandOutcomeStatus.COMMITTED
        }
        return TimerFireResult(
            outcome = observed,
            command = TriggeredCommand(timer.requestId, timer.commandType, timer.target, status),
        )
    }

    /**
     * Makes the PARKED timers of [target] due again now, their attempts reset, and resolves its ledger entry: an
     * operator's retry ([resolve]). Any node may call it; the owner of the timers' partition attempts them: a timer
     * whose rule it cannot read is retried and parked again, one it reads is sent, or coalesced as its rule's misfire
     * says.
     *
     * @return how many timers were retried.
     */
    suspend fun retry(target: AggregateRef): Int = retryFor(target, null)!!

    /**
     * Like [retry], fenced to the parking at [failedAt] when given (#8996): returns null when the target's entry is
     * not that parking (resolved since, or resolved and parked again).
     */
    internal suspend fun retry(target: AggregateRef, failedAt: Long?): Int? = retryFor(target, failedAt)

    private suspend fun retryFor(target: AggregateRef, failedAt: Long?): Int? {
        val now = loop.clock.millis()
        return actOnParked(target, failedAt, now) {
            it.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null, dueAt = now)
        }
    }

    /**
     * Cancels the PARKED timers of [target] with the outcome `SKIPPED` and resolves its ledger entry: an operator's
     * skip ([resolve]). One that names the parking at [failedAt] reads the PARKED timers before checking the ledger
     * entry, settles only those loaded rows (whose `dueAt` records their parking time, #8949), and resolves the ledger
     * entry conditionally on [failedAt], so a concurrent retry and re-park never has its new parking cancelled or
     * resolved (#7422, #8949).
     *
     * @return how many timers were skipped; null when the entry is not the parking at [failedAt].
     */
    suspend fun skip(target: AggregateRef, failedAt: Long? = null): Int? =
        actOnParked(target, failedAt, loop.clock.millis()) {
            it.copyWith(status = TimerStatus.CANCELLED, outcome = TimerOutcomes.SKIPPED, expireFrom = null)
        }

    /**
     * Settles the PARKED timers of [target] with [transition] and resolves its ledger entry. When [failedAt] is named,
     * reads the PARKED timers before checking the ledger so a timer parked anew after the check is never loaded into
     * the cancel/retry batch, relies on [TimerStore.settle]'s conditional match (with [park] setting `dueAt = now` on
     * PARKED rows) to reject rows replaced after the read, and conditionally resolves [failedAt] in the ledger
     * (#8949, #8996).
     */
    private suspend fun actOnParked(
        target: AggregateRef,
        failedAt: Long?,
        now: Long,
        transition: (Timer) -> Timer,
    ): Int? {
        if (failedAt == null) {
            val settled = store.settle(store.parked(target).map { TimerChange(it, transition(it)) }).count { it }
            resolve(target, now, null)
            return settled
        }
        val parked = store.parked(target)
        if (ledger.parked(parkedSubscription, target)?.failedAt != failedAt) {
            return null
        }
        val settled = store.settle(parked.map { TimerChange(it, transition(it)) }).count { it }
        val removed = resolve(target, now, failedAt)
        return if (removed != null || settled > 0) settled else null
    }

    /**
     * Resolves [target]'s ledger entry once an operator's retry or skip settled the PARKED timers it read, then records
     * it again for a timer of [target] still PARKED: one parked meanwhile, on any node, that the operator's call never
     * read. A parking writes its timer PARKED and then records its entry again ([park]); this resolves the entry and
     * then reads the PARKED timers. Whichever of the two comes last finds the other's write, so a PARKED timer keeps
     * its entry, with no lock across the nodes.
     */
    private suspend fun resolve(target: AggregateRef, now: Long, parking: Long? = null): ParkedAggregate? {
        val removed = ledger.resolveAnywhere(parkedSubscription, target, parking)
        if (removed != null || parking == null) {
            store.parked(target).firstOrNull()?.let { ledger.park(entryOf(it, it.outcome.orEmpty(), now)) }
        }
        return removed
    }

    /** The ledger entry of [timer]'s target, parked with [reason] at [now]. */
    private fun entryOf(timer: Timer, reason: String, now: Long) =
        ParkedAggregate(parkedSubscription, timer.target, timer.partition, 1, "${timer.id}: $reason", now)

    /** Takes [due], the timers the loop just read, into the wheel of each partition, but those being sent. */
    internal fun load(due: List<Timer>) {
        val byPartition = due.groupBy { it.partition }
        parts.values.forEach { part ->
            synchronized(part) {
                part.wheel.clear()
                byPartition[part.partition].orEmpty().filterNot { it.id in part.sending }.forEach(part.wheel::add)
            }
        }
    }

    /**
     * Sends what is due by [now] (the clock's epoch milliseconds) in each partition, as fast as the partitions'
     * parallelism and rate allow; returns how long until the next loaded timer is due or may be sent, infinite when none
     * is loaded or every permit is taken (a send that ends wakes the loop). The rate is measured on the monotonic clock,
     * so a clock set back or forth does not burst nor stall it.
     *
     * A timer leaves the wheel only to be sent at once: it takes a permit and its rate allowance together, so the rate
     * paces the sends as they start. None waits for a permit holding an allowance, to start in a burst once a slow send
     * ends.
     */
    internal fun dispatch(now: Long): Duration = parts.values.minOfOrNull { part ->
        synchronized(part) {
            while (true) {
                val timer = part.take(now) ?: break
                // Never one being sent already: [load] and [offer] keep those out of the wheel.
                part.sending += timer.id
                part.fired()
                part.scope.launch {
                    try {
                        fire(part, timer)
                    } finally {
                        part.permits.release()
                        loop.wakeUp()
                    }
                }
            }
            val first = part.wheel.firstOrNull() ?: return@synchronized Duration.INFINITE
            if (part.permits.availablePermits == 0) {
                return@synchronized Duration.INFINITE
            }
            maxOf((first.dueAt - now).milliseconds, part.untilNextFire())
        }
    } ?: Duration.INFINITE

    /**
     * Writes the changes the timers sent since the last flush came to, in one batch: each only while the store holds
     * its timer as it was loaded. A failed write leaves them PENDING: sent again, they are deduplicated by their
     * targets.
     */
    internal suspend fun flush() {
        val batch = generateSequence { settling.poll() }.toList()
        if (batch.isEmpty()) {
            return
        }
        quietly("write the outcomes of ${batch.size} timers") { store.settle(batch.map { it.change }) }
        batch.forEach { it.part.sending.remove(it.change.loaded.id) }
        // A recurring timer's next slot goes straight back into the wheel; its claim fails if the write did not land.
        batch.forEach { offer(it.change.next) }
    }

    /**
     * Takes [timer], just written PENDING on this node, into the wheel of its partition at once, when
     * this runner sends that partition's timers and the timer is due within the loop's lookahead: the `timers`
     * subscription's writes, and a recurring timer's next slot. Its send claims it from the row as written, so a timer
     * the store does not hold so is not sent.
     */
    internal fun offer(timer: Timer) {
        if (timer.status != TimerStatus.PENDING) {
            return
        }
        val part = parts[timer.partition] ?: return
        if (timer.dueAt > loop.clock.millis() + options.lookahead.inWholeMilliseconds) {
            return
        }
        synchronized(part) {
            if (timer.id in part.sending) {
                return
            }
            part.wheel.removeIf { it.id == timer.id }
            part.wheel.add(timer)
        }
        loop.wakeUp()
    }

    /** How many timers of [partition] are loaded and not sent yet. */
    internal fun loaded(partition: Int): Int = parts[partition]?.let { synchronized(it) { it.wheel.size } } ?: 0

    /**
     * Claims [timer], due, sends it once claimed, and queues its outcome for the next [flush]. Whatever ends the attempt
     * unsettled leaves the timer to the next load, not stuck as being sent; a fatal error ([NodeFatals.isFatal]) is the
     * node's ([TimerLoop.fatals]), which nothing retries here: the timer stays marked as being sent, so no load of this
     * node sends it again, and the next owner of the partition sends it once its claim lapses.
     */
    @Suppress("TooGenericExceptionCaught") // Rethrown once the timer is no longer marked as being sent.
    private suspend fun fire(part: Part, timer: Timer) {
        try {
            attempt(part, timer)
        } catch (fatal: VirtualMachineError) {
            if (NodeFatals.isFatal(fatal)) {
                loop.fatals.record(Component.TIMER, context, fatal, part.partition)
            } else {
                part.sending.remove(timer.id)
            }
            throw fatal
        } catch (escaped: Throwable) {
            part.sending.remove(timer.id)
            throw escaped
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever fails is a technical failure of this attempt.
    private suspend fun attempt(part: Part, timer: Timer) {
        val now = loop.clock.millis()
        if (timer.status == TimerStatus.FIRING && timer.slotDueAt > now) {
            // A lapsed claim of a slot not due yet, which only a manual run or fire takes (#8971): put back as it was,
            // in this round's batch, with no claim, no send and no attempt; its slot is sent when it comes due. From
            // the row as loaded, so a claim renewed meanwhile, or a timer cancelled, replaced or fired, keeps its row.
            part.busy.remove(timer.id)
            settle(part, timer, restoredPending(timer))
            return
        }
        // Everything the rule says of this send, read before the claim: a rule this node cannot step through fails the
        // attempt before anything is sent. No suspension in it, so no cancellation of this runner's to tell apart.
        val slots = try {
            ruleReading.slotsOf(timer, now)
        } catch (failure: Throwable) {
            if (Fatals.isFatal(failure)) {
                throw failure
            }
            failedUnreadable(part, timer, UnreadableScheduleRuleException.of(timer.key, timer.rule, failure), now)
            return
        }
        val current = slots.current
        if (slots.expired) {
            logger.warn { "The timer ${timer.id} was due ${slots.overdue} ago; it expired." }
            part.busy.remove(timer.id)
            val next = slots.next?.copyWith(outcome = TimerOutcomes.EXPIRED)
                ?: current.copyWith(status = TimerStatus.CANCELLED, outcome = TimerOutcomes.EXPIRED, expireFrom = null)
            settle(part, timer, next)
            return
        }
        val claimed = claim(part, timer, current, now) ?: return
        val outcome = try {
            firer.fire(claimed)
        } catch (failure: Throwable) {
            if (NodeFatals.isFatal(failure)) {
                throw failure
            }
            // Only this runner's own cancellation stops the attempt: a cancellation the sending threw itself, or an
            // Error such as a missing class or a stack overflow, is a failed attempt, retried and then parked.
            currentCoroutineContext().ensureActive()
            // Its backoff runs from the failure, not from the send's start: a slow failure is not sent again at once.
            failed(part, claimed, failure, loop.clock.millis())
            return
        }
        part.busy.remove(claimed.id)
        settle(part, claimed, fired(claimed, outcome, loop.clock.millis(), slots.next))
    }

    /**
     * Claims [current], [loaded] caught up, with one conditional write from the row as loaded: PENDING to FIRING, due
     * again at the claim's deadline. Null when the claim is lost (a timer cancelled or rescheduled since it was loaded,
     * or a store that failed), and the timer is left to the next load.
     */
    private suspend fun claim(
        part: Part,
        loaded: Timer,
        current: Timer,
        now: Long,
        preserveExpiry: Boolean = false,
    ): Timer? {
        val claimed = current.copyWith(
            status = TimerStatus.FIRING,
            dueAt = now + options.claimTtl.inWholeMilliseconds,
            expireFrom = if (preserveExpiry) current.expireFrom ?: current.dueAt else null,
        )
        val won = quietly("claim the timer ${loaded.id}") {
            store.settle(listOf(TimerChange(loaded, claimed))).single()
        }
        if (won != true) {
            part.sending.remove(loaded.id)
            part.busy.remove(loaded.id)
            return null
        }
        return claimed
    }

    /**
     * One failed attempt of [timer], loaded, whose rule this node cannot step through ([failure]): claimed first, so one
     * cancelled or rescheduled since it was loaded gets nothing, then counted as any failed attempt is ([failed]), at
     * its slot as loaded, which nothing sent: PENDING again after the backoff, or parked once its attempts are spent.
     * Logged at DEBUG with the failure each time; [failed]'s lines name the part of the rule and never the failure's
     * message, which quotes the rule.
     */
    private suspend fun failedUnreadable(
        part: Part,
        timer: Timer,
        failure: UnreadableScheduleRuleException,
        now: Long,
    ) {
        val claimed = claim(part, timer, timer, now, preserveExpiry = true) ?: return
        ruleReading.unreadable(timer, failure)
        failed(part, claimed, failure, now, unreadable = failure)
    }

    /**
     * [timer], claimed, after its slot was sent with [outcome] at [now]: a recurring rule moves on to its next slot,
     * PENDING ([TimerRuleReading.nextOf]); a rule due once, or one with no next time, is done, due when its slot was ([Timer.slotDueAt]),
     * however many attempts or claims it took.
     */
    private fun fired(timer: Timer, outcome: String, now: Long, probe: Timer?): Timer =
        ruleReading.nextOf(timer, now, probe)?.copyWith(outcome = outcome) ?: timer.copyWith(
            status = TimerStatus.FIRED,
            attempts = timer.attempts + 1,
            outcome = outcome,
            dueAt = timer.slotDueAt,
            expireFrom = null,
        )

    private fun settle(part: Part, loaded: Timer, next: Timer) {
        settling += Settling(part, TimerChange(loaded, next))
        loop.wakeUp()
    }

    /**
     * One more failed attempt of [timer], as claimed, failed at [now]: PENDING again, due the backoff after [now], or
     * parked once its attempts are spent. A failure that is [unreadable], the timer's own rule which this node cannot
     * step through, logs no throwable here ([failedUnreadable] logs it at DEBUG): its retry at WARN at most once a
     * minute for each part of a rule that fails on this runner (one for each context and log group), with how many were
     * retried so since the last line, and its parking at ERROR, naming the part.
     */
    private suspend fun failed(
        part: Part,
        timer: Timer,
        failure: Throwable,
        now: Long,
        unreadable: UnreadableScheduleRuleException? = null,
    ) {
        val reason = classification.reasonOf(failure)
        val busy = failure is CommandBusyException
        if (busy && (part.busy.merge(timer.id, 1, Int::plus) ?: 1) <= options.maxBusyRetries) {
            // Backpressure, not a failure: sent again after the first backoff, no attempt counted.
            val backoff = options.retry.initialBackoff
            logger.debug { "The target of the timer ${timer.id} is busy; sending it again in $backoff." }
            settle(
                part,
                timer,
                timer.copyWith(
                    status = TimerStatus.PENDING,
                    outcome = reason,
                    dueAt = now + backoff.inWholeMilliseconds
                ),
            )
            return
        }
        // A target still busy after every retry spends an attempt, and the count of refusals starts again.
        part.busy.remove(timer.id)
        val attempts = timer.attempts + 1
        if (attempts < options.retry.maxAttempts) {
            val backoff = options.retry.backoff(attempts)
            if (unreadable == null) {
                logger.warn(failure) {
                    "Sending the timer ${timer.id} failed (attempt $attempts); retrying in $backoff."
                }
            } else {
                ruleReading.retrying(timer, unreadable, attempts, backoff)
            }
            settle(
                part,
                timer,
                timer.copyWith(
                    status = TimerStatus.PENDING,
                    attempts = attempts,
                    outcome = reason,
                    dueAt = now + backoff.inWholeMilliseconds,
                ),
            )
            return
        }
        if (unreadable == null) {
            logger.error(failure) {
                "Sending the timer ${timer.id} failed $attempts times; parking it under ${TimerOptions.PARKED_SUBSCRIPTION}."
            }
        } else {
            ruleReading.parking(timer, unreadable, attempts)
        }
        park(part, timer, attempts, reason, now)
    }

    /**
     * Parks [timer], claimed, its [attempts] spent: its target is recorded in the failure ledger, then the timer is
     * written PARKED, then the target recorded again. The ledger entry comes first, so a parked timer always has the
     * entry an operator retries or skips it by. A parking cut short leaves at most an entry whose timers are not
     * parked, which a retry or a skip resolves finding none; the timer, still claimed, is attempted again once the
     * claim lapses, and parked then. The entry is recorded again once the timer may be PARKED, unless the store
     * answered that the write did not take: an operator's retry or skip of the target may have resolved it meanwhile,
     * having read its PARKED timers before this one was ([resolve]). A write whose answer was lost may have taken, so
     * it records too.
     */
    private suspend fun park(part: Part, timer: Timer, attempts: Int, reason: String, now: Long) {
        val entry = entryOf(timer, reason, now)
        if (quietly("record the parked target of the timer ${timer.id}") { ledger.park(entry) } == null) {
            // Never parked without its entry: its last attempt is made again after the backoff, and parks then.
            val backoff = options.retry.backoff(attempts)
            logger.error { "The timer ${timer.id} is not parked without its ledger entry; attempting it again in $backoff." }
            settle(
                part,
                timer,
                timer.copyWith(
                    status = TimerStatus.PENDING,
                    outcome = reason,
                    dueAt = now + backoff.inWholeMilliseconds
                ),
            )
            return
        }
        val parked = TimerChange(
            timer,
            timer.copyWith(status = TimerStatus.PARKED, attempts = attempts, outcome = reason, dueAt = now),
        )
        if (quietly("park the timer ${timer.id}") { store.settle(listOf(parked)).single() } != false) {
            quietly("record the parked target of the timer ${timer.id} again") { ledger.park(entry) }
        }
        part.sending.remove(timer.id)
    }

    @Suppress("TooGenericExceptionCaught") // A failed write is retried by the next poll.
    internal suspend fun <T> quietly(action: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.warn(failure) { "Failed to $action in $context." }
        null
    }

    /** One partition's timers: those loaded and not sent yet ([wheel]), and those being sent or written ([sending]). */
    internal inner class Part(val partition: Int) {
        val job = SupervisorJob(loop.scope.coroutineContext[Job])
        val scope = CoroutineScope(loop.scope.coroutineContext + job)
        val wheel = TreeSet(DUE_ORDER)
        val sending: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** How many times in a row each timer's target refused it as busy, by timer id. */
        val busy = ConcurrentHashMap<String, Int>()
        val permits = Semaphore(options.parallelism)

        /** The time between two sends at the partition's rate, none without one. */
        private val interval: Duration =
            options.maxFireRate?.let { (NANOS_PER_SECOND / it).roundToLong().coerceAtLeast(1).nanoseconds }
                ?: Duration.ZERO

        /** When the partition may send its next timer, by its rate. */
        private var next: TimeMark = timeSource.markNow()

        /**
         * The first timer of the wheel, out of it with a permit taken, when it is due by [now] and the rate lets it go
         * now; null otherwise. Called under the part's monitor.
         */
        fun take(now: Long): Timer? {
            val first = wheel.firstOrNull() ?: return null
            if (first.dueAt > now || next.hasNotPassedNow() || !permits.tryAcquire()) {
                return null
            }
            return wheel.pollFirst()
        }

        /** One timer sent: the next one may go [interval] after the later of now and the previous allowance. */
        fun fired() {
            val now = timeSource.markNow()
            next = (if (next.hasPassedNow()) now else next) + interval
        }

        fun untilNextFire(): Duration = (-next.elapsedNow()).coerceAtLeast(Duration.ZERO)
    }

    /** A change waiting for the next [flush], of a timer of [part]. */
    private class Settling(val part: Part, val change: TimerChange)

    private companion object {
        val logger = KotlinLogging.logger {}

        val DUE_ORDER: Comparator<Timer> = compareBy<Timer>({ it.dueAt }, { it.id })
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}

/**
 * Sends a due timer's command and returns its outcome ([TimerOutcomes]): committed, already
 * committed, unchanged, rejected, or sent to another context. A technical failure throws.
 */
@InternalWowApi
fun interface TimerFirer {
    suspend fun fire(timer: Timer): String
}

/**
 * Extended [TimerFirer] returning full [TimerFireResult] details and accepting an optional single-call decision time
 * override for manual operational timer triggers.
 */
internal interface DetailedTimerFirer : TimerFirer {
    suspend fun fireDetailed(timer: Timer, effectiveNow: Long? = null, realNow: Long): TimerFireResult
}

/** Result of firing a single timer synchronously through [DetailedTimerFirer]. */
internal class TimerFireResult(
    val outcome: ObservedOutcome? = null,
    val command: TriggeredCommand,
    val failed: Throwable? = null,
)
