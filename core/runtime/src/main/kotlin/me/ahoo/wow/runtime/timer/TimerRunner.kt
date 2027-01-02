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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.cluster.PartitionWork
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.node.TimerTriggerResult
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
 * request id the firing's ([Timer.requestId]), and its outcome becomes a conditional change of the claimed row ([TimerChange]), written
 * with the others of the round in one batch ([flush]). A claim left by a node that died lapses at its deadline, and
 * the next owner of the partition claims and sends the timer again, deduplicated by its request id:
 *
 * - committed, already committed (a duplicate: sent before, whose outcome was not recorded), unchanged or rejected:
 *   its slot fired; a rule due once is then FIRED, a recurring one PENDING at its next slot, back in the wheel. A rejection is the target's state guard doing its work, not a
 *   failure: it is neither retried nor handed to `@OnRejected`;
 * - sent to another context's command topic: FIRED with the outcome `SENT` once the broker acknowledged it;
 * - a technical failure (a contended or unknown outcome, a failing store, no transport, a target whose clock is too
 *   far behind, [me.ahoo.wow.runtime.wait.ResultCodes.SCHEDULE_NOT_DUE]): the timer stays PENDING, due again after
 *   [TimerOptions.retry]'s backoff, until its attempts are spent; the timer then moves `FIRING -> PARKING` with a
 *   claim deadline (`now + claimTtl`), records its target in the failure ledger under [TimerOptions.PARKED_SUBSCRIPTION],
 *   and settles `PARKING -> PARKED` for an operator to [retry] or [skip]. A crash or ledger failure while in PARKING
 *   leaves the timer claimed in PARKING until its deadline lapses, when the partition owner reclaims it and completes
 *   ledger publication and the PARKED transition without re-sending its command (a tick of an undeclared non-sharded
 *   job is an exception: [UnknownJobTicks] retries it on backoff without parking and keeps its [Timer.expireFrom],
 *   #10420);
 * - its request is held from another source commit ([SourceCommitConflictException]): parked at its first attempt, with a
 *   reason naming both commits, since no retry changes what the target holds;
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
 * park fails, leaving the timer in `PARKING` to be reclaimed each time [TimerOptions.claimTtl] lapses without making
 * another attempt or send, or when a node that reads the rule is refused by a busy target, whose refusals wait without
 * spending an attempt. Nor is it a bound on the time taken: a claim that lapses after a node stops mid-attempt adds to
 * that. A node
 * that reads the rule, owning the partition by then (a rolling upgrade), fires it within those attempts with no
 * operator; after the park an operator's [retry] runs them again. Either way the slot as loaded is then sent,
 * coalesced into a later slot as its rule's misfire says, or expired: unreadable-rule retries and parks preserve the
 * slot's [Timer.expireFrom] apart from [Timer.dueAt] (#8201), so [TimerOptions.expiresAfter] still judges the slot
 * from when it was due before those retries (and likewise for unknown-job retries, #10420), while a later slot it is
 * coalesced into is judged from its own time and an ordinary send-failure retry or operator retry of a failed send is
 * judged from the [Timer.dueAt] its retry set. A timer cancelled or rescheduled since it was loaded fails the claim
 * and is neither retried, parked nor entered in the ledger.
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
    internal val firer: TimerFirer,
    private val loop: TimerLoop,
    /** The reasons a failed send parks its target with, and the timer records as its outcome: the node's. */
    internal val classification: FailureClassification = RuntimeFailures.DEFAULT,
    private val timeSource: TimeSource = loop.timeSource,
) : PartitionWork {
    internal val options: TimerOptions get() = loop.options
    internal val clock: Clock get() = loop.clock
    internal val scope: CoroutineScope get() = loop.scope
    private val parts = ConcurrentHashMap<Int, TimerPart>()

    /** How the loop's reads of the timers due in this runner's partitions go. */
    internal val reads = LoopReport.open(scope.coroutineContext, "reads of $context")

    /** How the writes of its timers go, made as timers come due or an operator acts: claims, outcomes, renewals. */
    internal val writes = LoopReport.open(scope.coroutineContext, "writes of $context", onDemand = true)

    /** How the parking of its timers goes: the ledger entry of the target, then the timer. */
    internal val parks = LoopReport.open(scope.coroutineContext, "parks of $context", onDemand = true)

    /** The claims manual `@OnSchedule` job runs take on their job instances' tick timers. */
    internal val manualJobs = ManualJobClaims(this)

    /** What this runner works out from a timer's rule before the claim, and logs when it cannot read the rule. */
    internal val ruleReading = TimerRuleReading(loop)

    /** Retries and health tracking for ticks of non-sharded jobs this node does not declare (#10420). */
    internal val unknownJobs = UnknownJobTicks(this)

    /** Synchronous operator actions (`fireNow`, parked `retry` and `skip`) sharing this runner's partition tracking. */
    private val operatorActions = TimerOperatorActions(this)

    /** What the ledger parks this context's targets under: its [TimerOptions.PARKED_SUBSCRIPTION]. */
    val parkedSubscription: SubscriptionId = SubscriptionId(context, TimerOptions.PARKED_SUBSCRIPTION)
    private val settling = ConcurrentLinkedQueue<Settling>()

    /** The partitions whose timers this runner sends now. */
    val partitions: Set<Int> get() = parts.keys.toSortedSet()

    /** Whether this runner currently owns at least one partition. */
    internal fun hasPartitions(): Boolean = parts.isNotEmpty()

    /** Starts sending the timers of [partition], which the node has just acquired; nothing when it does already. */
    override suspend fun startPartition(partition: Int) {
        parts.computeIfAbsent(partition) { TimerPart(it, loop, timeSource) }
        loop.register(this)
    }

    /**
     * Stops sending the timers of [partition]: the node hands it off. A command being sent is cancelled; if it reached
     * its target, the new owner sends it again and the target finds it committed. What was sent is written first.
     */
    override suspend fun stopPartition(partition: Int) {
        try {
            parts.remove(partition)?.job?.cancelAndJoin()
            flush()
        } finally {
            forgetFailuresIfIdle()
        }
    }

    /** Clears the reports once this runner owns no partition: what fails of its timers is their next owner's to tell. */
    internal fun forgetFailuresIfIdle() {
        if (parts.isEmpty()) {
            listOf(reads, writes, parks).forEach(LoopReport::clear)
        }
    }

    /**
     * Stops every partition and unregisters from the loop. A flush that ends with a cancellation of its own fails only
     * that partition: the remaining ones still stop, the runner unregisters, and the first such cancellation is then
     * thrown, the later ones suppressed in it, for the caller to report as this stop's failure. The caller's own
     * cancellation ends the stop at once, the runner unregistered all the same (#10056).
     */
    override suspend fun stop() {
        var first: CancellationException? = null
        try {
            for (partition in ArrayList(parts.keys)) {
                try {
                    stopPartition(partition)
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    first = first?.apply { addSuppressed(cancelled) } ?: cancelled
                }
            }
        } finally {
            loop.unregister(this)
        }
        first?.let { throw it }
    }

    /**
     * Immediately claims, fires, and settles the pending timer of [owner] under [key] synchronously, returning the
     * full execution outcome. Uses the same conditional [TimerStore.settle] claim and local partition tracking as the
     * firing loop so [TimerLoop] never fires the same slot concurrently or again.
     */
    internal suspend fun fireNow(owner: AggregateRef, key: String, now: Instant? = null): TimerTriggerResult =
        operatorActions.fireNow(owner, key, now)

    /** The partition [partition] this runner sends, or null when it does not own it. */
    internal fun partOf(partition: Int): TimerPart? = parts[partition]

    internal fun reserveLocal(part: TimerPart, timer: Timer): Boolean = part.reserve(timer)

    internal fun releaseLocal(part: TimerPart?, timerId: String, offered: Timer? = null) {
        if (part != null) {
            val pending = offered?.takeIf { it.status == TimerStatus.PENDING && it.partition == part.partition }
            val until = loop.clock.millis() + options.lookahead.inWholeMilliseconds
            if (part.release(timerId, pending, until)) {
                loop.wakeUp()
            }
            if (offered != null && pending == null) {
                offer(offered)
            }
            return
        }
        offered?.let(::offer)
    }

    internal fun restoredPending(loaded: Timer): Timer = if (loaded.status == TimerStatus.PENDING) {
        loaded
    } else {
        loaded.copyWith(
            status = TimerStatus.PENDING,
            dueAt = loaded.slotDueAt,
        )
    }

    /**
     * Makes the PARKING and PARKED timers of [target] due again now, their attempts reset, and resolves its ledger
     * entry: an operator's retry, fenced to [parkingId] when given (#8996). Any node may call it; the owner of the
     * timers' partition attempts them: a timer whose rule it cannot read is retried and parked again, one it reads is
     * sent, or coalesced as its rule's misfire says.
     *
     * @return how many timers were retried; null when the target's entry is not [parkingId] (resolved since, resolved
     *   and parked again, or handed over without settling any timer).
     */
    internal suspend fun retry(target: AggregateRef, parkingId: String?): Int? =
        operatorActions.retryFor(target, parkingId)

    /**
     * Cancels the PARKING and PARKED timers of [target] with the outcome `SKIPPED` and resolves its ledger entry: an
     * operator's skip. One that names [parkingId] reads the PARKING and PARKED timers before checking the ledger entry,
     * settles only those loaded rows (whose `dueAt` records their parking claim or parking time, #8949), and resolves
     * the ledger entry conditionally on [parkingId], so a concurrent retry and re-park never has its new parking
     * cancelled or resolved (#7422, #8949).
     *
     * @return how many timers were skipped; null when the entry is not [parkingId] or was handed over without settling
     *   any timer.
     */
    suspend fun skip(target: AggregateRef, parkingId: String? = null): Int? = operatorActions.skip(target, parkingId)

    /**
     * Takes [due], the timers the loop just read for [queried] partitions up to [until], into the wheel of each
     * queried partition, keeping truncation per partition as [TimerStore.due] applies [TimerOptions.batch].
     */
    internal fun load(
        due: List<Timer>,
        queried: Set<Int> = parts.keys,
        until: Long = loop.clock.millis() + options.lookahead.inWholeMilliseconds,
    ) {
        val byPartition = due.groupBy { it.partition }
        queried.mapNotNull { parts[it] }.forEach { part ->
            val partDue = byPartition[part.partition].orEmpty()
            part.load(partDue, until, truncated = partDue.size >= options.batch)
        }
    }

    /** Whether every partition this runner owns has completed at least one due-timer read. */
    internal fun allLoaded(): Boolean = parts.values.all { it.loaded }

    /** The timers due by [now] in the partitions this runner sends, whose sending is not settled ([overdue]). */
    internal fun due(now: Long): List<Timer> = parts.values.flatMap { it.due(now) }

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
        if (batch.isEmpty()) return
        var failed = false
        val settled = try {
            writes.attempt("write the outcomes of ${batch.size} timers") { store.settle(batch.map { it.change }) }
                .also { failed = it == null }
        } finally {
            batch.forEach { item ->
                val id = item.change.loaded.id
                if (failed && item.change.next.status == TimerStatus.PENDING) {
                    item.part.missed(id)
                } else {
                    item.part.done(id)
                }
            }
        }
        // A recurring timer's next slot goes straight back into the wheel, and a retry past the lookahead stays in view.
        if (settled != null) {
            batch.forEachIndexed { index, item ->
                if (settled[index]) offer(item.change.next)
            }
        }
    }

    /**
     * Takes [timer], just written PENDING on this node, into the wheel of its partition when due within the loop's
     * lookahead, or keeps it in retrying view when it is a delayed retry past the lookahead.
     */
    internal fun offer(timer: Timer) {
        if (timer.status != TimerStatus.PENDING) return
        val part = parts[timer.partition] ?: return
        val until = loop.clock.millis() + options.lookahead.inWholeMilliseconds
        if (part.offer(timer, until)) {
            loop.wakeUp()
        }
    }

    /** Clears unknown-job and retry tracking when [owner]'s timer (or all its timers when [key] is null) is cancelled. */
    internal fun cancelled(owner: AggregateRef, key: String?) {
        unknownJobs.cancelled(parts.values, owner, key)
        parts.values.forEach { it.cancelled(owner, key) }
    }

    /** The unknown jobs this runner's owned partitions met on their latest tries, sorted and distinct. */
    internal fun unknownJobNames(): Set<String> = unknownJobs.names(parts.values)

    /** How many timers of [partition] are loaded and not sent yet. */
    internal fun loaded(partition: Int): Int = parts[partition]?.let { synchronized(it) { it.wheel.size } } ?: 0

    /**
     * Claims [timer], due, sends it once claimed, and queues its outcome for the next [flush]. Whatever ends the attempt
     * unsettled leaves the timer to the next load, not stuck as being sent; a fatal error ([Fatals.fatalIn]) is the
     * node's ([TimerLoop.fatals]), which nothing retries here: the timer stays marked as being sent, so no load of this
     * node sends it again, and the next owner of the partition sends it once its claim lapses.
     */
    @Suppress("TooGenericExceptionCaught") // Rethrown once the timer is no longer marked as being sent.
    private suspend fun fire(part: TimerPart, timer: Timer) {
        try {
            attempt(part, timer)
        } catch (escaped: Throwable) {
            (Fatals.fatalIn(escaped) as? VirtualMachineError)?.let { fatal ->
                loop.fatals.record(Component.TIMER, context, fatal, part.partition)
                throw fatal
            }
            part.done(timer.id)
            throw escaped
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever fails is a technical failure of this attempt.
    private suspend fun attempt(part: TimerPart, timer: Timer) {
        val now = loop.clock.millis()
        if (timer.status == TimerStatus.PARKING) {
            // A lapsed PARKING claim (crash or ledger failure before PARKED): reclaim and finish parking without
            // re-sending the command.
            part.busy.remove(timer.id)
            operatorActions.resumeParking(part, timer, now)
            return
        }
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
            Fatals.fatalIn(failure)?.let { throw it }
            failedUnreadable(part, timer, UnreadableScheduleRuleException.of(timer.key, timer.rule, failure), now)
            return
        }
        val current = slots.current
        if (slots.expired) {
            logger.warn { "The timer ${timer.id} was due ${slots.overdue} ago; it expired." }
            part.busy.remove(timer.id)
            if (slots.next == null) part.unknown.clear(timer.owner)
            val next = slots.next?.copyWith(outcome = TimerOutcomes.EXPIRED)
                ?: current.copyWith(status = TimerStatus.CANCELLED, outcome = TimerOutcomes.EXPIRED, expireFrom = null)
            settle(part, timer, next)
            return
        }
        val claimed = claim(part, timer, current, now) ?: return
        val outcome = try {
            firer.fire(claimed)
        } catch (unknown: UnknownJobTickException) {
            currentCoroutineContext().ensureActive()
            unknownJobs.retry(part, current, claimed, unknown, loop.clock.millis())
            return
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            // Only this runner's own cancellation stops the attempt: a cancellation the sending threw itself, or an
            // Error such as a missing class or a stack overflow, is a failed attempt, retried and then parked.
            currentCoroutineContext().ensureActive()
            // Its backoff runs from the failure, not from the send's start: a slow failure is not sent again at once.
            failed(part, claimed, failure, loop.clock.millis())
            return
        }
        part.busy.remove(claimed.id)
        part.unknown.clear(claimed.owner)
        settle(part, claimed, fired(claimed, outcome, loop.clock.millis(), slots.next))
    }

    /**
     * Claims [current], [loaded] caught up, with one conditional write from the row as loaded: PENDING to FIRING, due
     * again at the claim's deadline. Null when the claim is lost (a timer cancelled or rescheduled since it was loaded,
     * or a store that failed), and the timer is left to the next load.
     */
    private suspend fun claim(
        part: TimerPart,
        loaded: Timer,
        current: Timer,
        now: Long,
        preserveExpiry: Boolean = false,
    ): Timer? {
        val claimed = current.copyWith(
            status = TimerStatus.FIRING,
            dueAt = now + options.claimTtl.inWholeMilliseconds,
            expireFrom = if (preserveExpiry) current.expireFrom ?: current.dueAt else current.expireFrom,
        )
        val won = writes.attempt("claim the timer ${loaded.id}") {
            store.settle(listOf(TimerChange(loaded, claimed))).single()
        }
        if (won != true) {
            if (won == null) part.missed(loaded.id) else part.claimLost(loaded)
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
        part: TimerPart,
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
    internal fun fired(timer: Timer, outcome: String, now: Long, probe: Timer?): Timer =
        ruleReading.nextOf(timer, now, probe)?.copyWith(outcome = outcome) ?: timer.copyWith(
            status = TimerStatus.FIRED,
            attempts = timer.attempts + 1,
            outcome = outcome,
            dueAt = timer.slotDueAt,
            expireFrom = null,
        )

    internal fun settle(part: TimerPart, loaded: Timer, next: Timer) {
        settling += Settling(part, TimerChange(loaded, next))
        loop.wakeUp()
    }

    /**
     * One more failed attempt of [timer], as claimed, failed at [now]: PENDING again, due the backoff after [now], or
     * parked once its attempts are spent, or at once when its request is of another source commit. A failure that is [unreadable], the timer's own rule which this node cannot
     * step through, logs no throwable here ([failedUnreadable] logs it at DEBUG): its retry at WARN at most once a
     * minute for each part of a rule that fails on this runner (one for each context and log group), with how many were
     * retried so since the last line, and its parking at ERROR, naming the part.
     */
    private suspend fun failed(
        part: TimerPart,
        timer: Timer,
        failure: Throwable,
        now: Long,
        unreadable: UnreadableScheduleRuleException? = null,
    ) {
        val reason = classification.reasonOf(failure)
        val busy = failure is CommandBusyException
        val keptExpiry = if (unreadable == null) null else timer.expireFrom
        if (busy && (part.busy.merge(timer.id, 1, Int::plus) ?: 1) <= options.maxBusyRetries) {
            // Backpressure, not a failure: sent again after the first backoff, no attempt counted.
            val backoff = options.retry.initialBackoff
            logger.debug { "The target of the timer ${timer.id} is busy; sending it again in $backoff." }
            val next = timer.copyWith(
                status = TimerStatus.PENDING,
                outcome = reason,
                dueAt = now + backoff.inWholeMilliseconds,
                expireFrom = keptExpiry,
            )
            settle(part, timer, next)
            return
        }
        // A target still busy after every retry spends an attempt, and the count of refusals starts again.
        part.busy.remove(timer.id)
        val attempts = timer.attempts + 1
        if (failure !is SourceCommitConflictException && attempts < options.retry.maxAttempts) {
            val backoff = options.retry.backoff(attempts)
            if (unreadable == null) {
                logger.warn(classification.forLog(failure)) {
                    "Sending the timer ${timer.id} failed (attempt $attempts) with $reason; retrying in $backoff."
                }
            } else {
                ruleReading.retrying(timer, unreadable, attempts, backoff)
            }
            val next = timer.copyWith(
                status = TimerStatus.PENDING,
                attempts = attempts,
                outcome = reason,
                dueAt = now + backoff.inWholeMilliseconds,
                expireFrom = keptExpiry,
            )
            settle(part, timer, next)
            return
        }
        if (unreadable == null) {
            logger.error(classification.forLog(failure)) {
                "Sending the timer ${timer.id} failed $attempts times, the last with $reason; parking it under " +
                    "${TimerOptions.PARKED_SUBSCRIPTION}."
            }
        } else {
            ruleReading.parking(timer, unreadable, attempts)
        }
        // The claimed timer's own request id, which its send derived: a copy would derive it again.
        operatorActions.park(
            part,
            timer,
            attempts,
            reason,
            now,
            requestId = timer.requestId,
            expireFrom = keptExpiry,
        )
    }

    /** A change waiting for the next [flush], of a timer of [part]. */
    private class Settling(val part: TimerPart, val change: TimerChange)

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
