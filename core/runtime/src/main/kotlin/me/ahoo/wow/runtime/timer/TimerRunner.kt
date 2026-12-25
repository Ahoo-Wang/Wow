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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.cluster.PartitionWork
import me.ahoo.wow.runtime.health.NodeFatals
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
 *   A ledger that fails to record it leaves the timer PENDING, its last attempt made again after the backoff (a tick of
 *   an undeclared non-sharded job is an exception: [UnknownJobTicks] retries it on backoff without parking and keeps
 *   its [Timer.expireFrom], #10420);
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
    private val parts = ConcurrentHashMap<Int, Part>()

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

    /**
     * Stops every partition and unregisters from the loop. A flush that ends with a cancellation of its own fails
     * only that partition so the remaining partitions still stop; the caller's own cancellation ends the stop
     * (#10056).
     */
    override suspend fun stop() {
        for (partition in parts.keys.toList()) {
            try {
                stopPartition(partition)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                logger.warn(cancelled) {
                    "Stopping timer partition $partition of $context ended with a cancellation of its own; stopping on."
                }
            }
        }
        loop.unregister(this)
    }

    /**
     * Immediately claims, fires, and settles the pending timer of [owner] under [key] synchronously, returning the
     * full execution outcome. Uses the same conditional [TimerStore.settle] claim and local partition tracking as the
     * firing loop so [TimerLoop] never fires the same slot concurrently or again.
     */
    internal suspend fun fireNow(owner: AggregateRef, key: String, now: Instant? = null): TimerTriggerResult =
        operatorActions.fireNow(owner, key, now)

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

    /**
     * Makes the PARKED timers of [target] due again now, their attempts reset, and resolves its ledger entry: an
     * operator's retry. Any node may call it; the owner of the timers' partition attempts them: a timer whose rule it
     * cannot read is retried and parked again, one it reads is sent, or coalesced as its rule's misfire says.
     *
     * @return how many timers were retried.
     */
    suspend fun retry(target: AggregateRef): Int = operatorActions.retryFor(target, null)!!

    /**
     * Like [retry], fenced to the parking at [failedAt] when given (#8996): returns null when the target's entry is
     * not that parking (resolved since, or resolved and parked again).
     */
    internal suspend fun retry(target: AggregateRef, failedAt: Long?): Int? = operatorActions.retryFor(target, failedAt)

    /**
     * Cancels the PARKED timers of [target] with the outcome `SKIPPED` and resolves its ledger entry: an operator's
     * skip. One that names the parking at [failedAt] reads the PARKED timers before checking the ledger entry, settles
     * only those loaded rows (whose `dueAt` records their parking time, #8949), and resolves the ledger entry
     * conditionally on [failedAt], so a concurrent retry and re-park never has its new parking cancelled or resolved
     * (#7422, #8949).
     *
     * @return how many timers were skipped; null when the entry is not the parking at [failedAt].
     */
    suspend fun skip(target: AggregateRef, failedAt: Long? = null): Int? = operatorActions.skip(target, failedAt)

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
        if (batch.isEmpty()) return
        try {
            quietly("write the outcomes of ${batch.size} timers") { store.settle(batch.map { it.change }) }
        } finally {
            batch.forEach { it.part.sending.remove(it.change.loaded.id) }
        }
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
        if (timer.status != TimerStatus.PENDING) return
        val part = parts[timer.partition] ?: return
        if (timer.dueAt > loop.clock.millis() + options.lookahead.inWholeMilliseconds) return
        synchronized(part) {
            if (timer.id in part.sending) return
            part.wheel.removeIf { it.id == timer.id }
            part.wheel.add(timer)
        }
        loop.wakeUp()
    }

    /** Clears unknown-job tracking when [owner]'s tick timer (or all its timers when [key] is null) is cancelled. */
    internal fun cancelled(owner: AggregateRef, key: String?) = unknownJobs.cancelled(parts.values, owner, key)

    /** The unknown jobs this runner's owned partitions met on their latest tries, sorted and distinct. */
    internal fun unknownJobNames(): Set<String> = unknownJobs.names(parts.values)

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
        part.unknown.clear(claimed.owner)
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
            expireFrom = if (preserveExpiry) current.expireFrom ?: current.dueAt else current.expireFrom,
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
    internal fun fired(timer: Timer, outcome: String, now: Long, probe: Timer?): Timer =
        ruleReading.nextOf(timer, now, probe)?.copyWith(outcome = outcome) ?: timer.copyWith(
            status = TimerStatus.FIRED,
            attempts = timer.attempts + 1,
            outcome = outcome,
            dueAt = timer.slotDueAt,
            expireFrom = null,
        )

    internal fun settle(part: Part, loaded: Timer, next: Timer) {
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
        if (attempts < options.retry.maxAttempts) {
            val backoff = options.retry.backoff(attempts)
            if (unreadable == null) {
                logger.warn(failure) {
                    "Sending the timer ${timer.id} failed (attempt $attempts); retrying in $backoff."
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
            logger.error(failure) {
                "Sending the timer ${timer.id} failed $attempts times; parking it under ${TimerOptions.PARKED_SUBSCRIPTION}."
            }
        } else {
            ruleReading.parking(timer, unreadable, attempts)
        }
        operatorActions.park(part, timer.copyWith(expireFrom = keptExpiry), attempts, reason, now)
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
        val unknown = UnknownJobTicks.PartState()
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
