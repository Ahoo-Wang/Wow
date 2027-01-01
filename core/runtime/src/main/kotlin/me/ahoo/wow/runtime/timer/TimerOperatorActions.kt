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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TimerTriggerResult
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.runtime.subscription.retryForever
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.ledger.ParkAttempt
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.ledger.tokenInPartitionAsRead
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import java.time.Instant

/**
 * Operator-facing synchronous timer actions for [TimerRunner]: on-demand [fireNow], plus parked timer [retryFor] and
 * [skip] over the failure ledger.
 */
internal class TimerOperatorActions(private val runner: TimerRunner) {
    /**
     * Immediately claims, fires, and settles the pending timer of [owner] under [key] synchronously, returning the
     * full execution outcome. Uses the same conditional [me.ahoo.wow.spi.timer.TimerStore.settle] claim and local
     * partition tracking as the firing loop so [TimerLoop] never fires the same slot concurrently or again.
     *
     * What it can tell of a command whose target holds the request from another source commit depends on where that is:
     *
     * - in this context, it answers FAILED naming both commits, and the timer goes back as it was: parking it takes the
     *   partition's owner, whose own first attempt of the slot parks it once it is due, unless the rule has coalesced
     *   that slot into a later one by then, whose request is another;
     * - in another context, the command is published to that context's command topic, and nothing here waits for its
     *   target: it answers EXECUTED, the command SENT and the slot fired, once the broker acknowledged it. The conflict
     *   is found by that context's command intake, which parks it there.
     */
    @Suppress("TooGenericExceptionCaught") // Non-fatal failures release the claim and report FAILED to the caller.
    suspend fun fireNow(owner: AggregateRef, key: String, now: Instant? = null): TimerTriggerResult {
        val realNow = runner.clock.millis()
        val effectiveInstant = now ?: Instant.ofEpochMilli(realNow)
        val loaded = runner.store.find(owner, key) ?: return TimerTriggerResult(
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
                reason = "The rule of schedule '$key' on $owner cannot be read: " +
                    runner.classification.reasonOf(failure),
            )
        }
        val part = runner.partOf(loaded.partition)
        if (part != null && !runner.reserveLocal(part, loaded)) {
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
        Fatals.fatalIn(failure)?.let { throw it }
        Result.failure(failure)
    }

    @Suppress("LongMethod", "TooGenericExceptionCaught")
    private suspend fun executeClaimedFire(
        owner: AggregateRef,
        key: String,
        loaded: Timer,
        probe: Timer?,
        part: TimerPart?,
        now: Instant?,
        realNow: Long,
        effectiveInstant: Instant,
    ): TimerTriggerResult {
        var claimed: Timer? = null
        var sent: TimerFireResult? = null
        var offered: Timer? = null
        val restored = runner.restoredPending(loaded)
        try {
            val claim = claimOf(loaded, realNow)
            if (!runner.store.settle(listOf(TimerChange(loaded, claim))).single()) {
                val current = runner.store.find(owner, key)
                offered = current?.takeIf { it.status == TimerStatus.PENDING }
                return raceLostResult(owner, key, effectiveInstant, current, realNow)
            }
            claimed = claim
            val firedResult = fireDetailed(claim, now?.toEpochMilli(), realNow).also { sent = it }
            if (firedResult.failed != null) {
                val reason = reasonOf(firedResult)
                val failed = putBack(claim, restored, reason)
                claimed = null
                offered = failed
                return TimerTriggerResult(
                    status = TriggerStatus.FAILED,
                    owner = owner,
                    key = key,
                    now = effectiveInstant,
                    timerId = loaded.id,
                    timerStatus = failed?.status ?: restored.status,
                    commands = listOf(firedResult.command),
                    reason = failed?.outcome ?: reason,
                )
            }
            val next = runner.fired(claim, checkNotNull(firedResult.outcome).value, runner.clock.millis(), probe)
            if (!runner.store.settle(listOf(TimerChange(claim, next))).single()) {
                claimed = null
                val current = runner.store.find(owner, key)
                offered = current?.takeIf { it.status == TimerStatus.PENDING }
                return raceLostResult(
                    owner,
                    key,
                    effectiveInstant,
                    current,
                    runner.clock.millis(),
                    listOf(firedResult.command),
                )
            }
            claimed = null
            offered = next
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
            offered = putBackAfter(cancelled, claimed, restored)
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            offered = putBackAfter(failure, claimed, restored)
            return TimerTriggerResult(
                status = TriggerStatus.FAILED,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = loaded.id,
                timerStatus = restored.status,
                commands = sent?.let { listOf(it.command) }.orEmpty(),
                reason = runner.classification.reasonOf(failure),
            )
        } finally {
            runner.releaseLocal(part, loaded.id, offered)
        }
    }

    private fun claimOf(loaded: Timer, realNow: Long): Timer = loaded.copyWith(
        status = TimerStatus.FIRING,
        dueAt = realNow + runner.options.claimTtl.inWholeMilliseconds,
    )

    /**
     * Puts [claimed] back as [restored] after a fire that failed for [reason], which it records: the send's outcome may
     * be unknown, so a manual run of the slot waits for the slot's own tick (#9014). Never cut by the fire's
     * cancellation (its caller gone), which may come after its send reached the target.
     */
    private suspend fun putBack(claimed: Timer, restored: Timer, reason: String): Timer? {
        val next = restored.copyWith(outcome = reason)
        val written = withContext(NonCancellable) {
            runner.store.settle(listOf(TimerChange(claimed, next))).single()
        }
        return next.takeIf { written }
    }

    /** [putBack] after [failure], which the fire ends with whatever this one fails with but a fatal error. */
    private suspend fun putBackAfter(failure: Exception, claimed: Timer?, restored: Timer): Timer? =
        if (claimed == null) {
            restored
        } else {
            runCatching { putBack(claimed, restored, runner.classification.reasonOf(failure)) }
                .onFailure { failed -> Fatals.fatalIn(failed)?.let { throw it } }
                .getOrElse { restored }
        }

    /** Why a fire failed: its command's error, else its failure as the node classifies it. */
    private fun reasonOf(fired: TimerFireResult): String =
        fired.command.error?.message ?: runner.classification.reasonOf(checkNotNull(fired.failed))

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
        commands: List<TriggeredCommand> = emptyList(),
    ): TimerTriggerResult {
        if (current == null) {
            return TimerTriggerResult(
                status = TriggerStatus.NOT_FOUND,
                owner = owner,
                key = key,
                now = effectiveInstant,
                commands = commands,
                reason = "No schedule '$key' exists for $owner.",
            )
        }
        return notPendingResult(owner, key, effectiveInstant, current, realNow)?.copy(commands = commands)
            ?: TimerTriggerResult(
                status = TriggerStatus.IN_PROGRESS,
                owner = owner,
                key = key,
                now = effectiveInstant,
                timerId = current.id,
                timerStatus = current.status,
                commands = commands,
                reason = if (commands.isEmpty()) {
                    "The schedule '$key' of $owner changed concurrently before it could be claimed."
                } else {
                    "The schedule '$key' of $owner changed concurrently before its fired state could be settled."
                },
            )
    }

    private suspend fun fireDetailed(timer: Timer, effectiveNow: Long?, realNow: Long): TimerFireResult {
        val detailed = runner.firer as? DetailedTimerFirer
        if (detailed != null) {
            return detailed.fireDetailed(timer, effectiveNow, realNow)
        }
        val outcome = runner.firer.fire(timer)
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

    suspend fun retryFor(target: AggregateRef, parkingId: String?): Int? {
        val now = runner.clock.millis()
        return actOnParked(target, parkingId, now) {
            it.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null, dueAt = now)
        }
    }

    suspend fun skip(target: AggregateRef, parkingId: String? = null): Int? =
        actOnParked(target, parkingId, runner.clock.millis()) {
            it.copyWith(status = TimerStatus.CANCELLED, outcome = TimerOutcomes.SKIPPED, expireFrom = null)
        }

    /**
     * What the ledger parks [timer] under: its target, or, when that names no aggregate yet, a ref of its firing's own
     * [requestId], `(none)/<requestId>`, the one the command topic runs such a command by
     * ([me.ahoo.wow.runtime.command.CommandMessages.laneOf]). The timers of one tenant that leave an aggregate's id to
     * admission, for two owners perhaps, share no aggregate: each parks with its own reason, and an operator's retry or
     * skip of one leaves the others, and every aggregate that has an id ([UNNAMED]).
     */
    private fun parkedTargetOf(timer: Timer, requestId: String = timer.requestId): AggregateRef =
        timer.target.takeIf { it.isAssigned }
            ?: timer.target.type.ref(timer.target.tenantId, "$UNNAMED$requestId")

    /** The target the store keeps the timers parked under [target] by ([parkedTargetOf]). */
    private fun storeTargetOf(target: AggregateRef): AggregateRef =
        if (target.id.startsWith(UNNAMED)) target.type.unassigned(target.tenantId) else target

    /** The PARKED timers the ledger parks under [target] ([parkedTargetOf]), by one read of the store. */
    private suspend fun parkedTimersOf(target: AggregateRef): List<Timer> {
        val parked = runner.store.parked(storeTargetOf(target))
        return if (target.id.startsWith(UNNAMED)) parked.filter { parkedTargetOf(it) == target } else parked
    }

    /**
     * Settles the PARKED timers of [target] with [transition] and [release]s its ledger entry. Reads the PARKED timers
     * before the ledger entry so a timer parked anew after a named [parkingId] is checked is never loaded into the
     * cancel/retry batch, and relies on [me.ahoo.wow.spi.timer.TimerStore.settle]'s conditional match (with parking
     * setting `dueAt = now` on PARKED rows) to reject rows replaced after the read (#8949, #8996).
     */
    private suspend fun actOnParked(
        target: AggregateRef,
        parkingId: String?,
        now: Long,
        transition: (Timer) -> Timer,
    ): Int? {
        val parked = parkedTimersOf(target)
        val entry = runner.ledger.parked(runner.parkedSubscription, target)
        if (parkingId != null && entry?.parkingId != parkingId) {
            return null
        }
        val settled = runner.store.settle(parked.map { TimerChange(it, transition(it)) }).count { it }
        val released = entry != null && release(entry, now)
        return if (released || settled > 0 || parkingId == null) settled else null
    }

    /**
     * Ends the parking [entry] of a target once an operator's retry or skip settled the PARKED timers it read: takes it
     * off the ledger, or, while a timer of the target is still PARKED, one parked meanwhile, on any node, that the
     * operator's call never read, hands it over to that one. False when the ledger holds that parking no more.
     *
     * A parking writes its timer PARKED and then gives the entry its next revision ([keepEntry]); this reads the entry,
     * then the PARKED timers, and takes the entry off only at the revision read. Whichever of the two comes last finds
     * the other's write, so a PARKED timer keeps its entry, with no lock across the nodes. Nothing is left to do after
     * the write: its answer lost, the ledger or the caller gone, no timer is without its entry (#10898).
     */
    private suspend fun release(entry: ParkedAggregate, now: Long): Boolean {
        val entries = ParkedAggregates(runner.ledger)
        val target = entry.ref
        var standing = entry
        while (standing.parkingId == entry.parkingId) {
            val left = parkedTimersOf(target).firstOrNull()
            val outcome = if (left == null) {
                entries.resolve(standing.tokenInPartitionAsRead)
            } else {
                // Under the ref it stands by, which an entry of the plain `(none)` does not share with its timer's own.
                val anew = entryOf(left, target, left.outcome.orEmpty(), now)
                entries.repark(standing.tokenInPartition, anew)
            }
            when (outcome) {
                is Parking.Changed -> return true
                Parking.Absent -> return false
                is Parking.Refused -> standing = outcome.held
            }
        }
        return false
    }

    /**
     * Parks [timer], claimed, its [attempts] spent: its target is recorded in the failure ledger, then the timer is
     * written PARKED. The ledger entry comes first, so a parked timer always has the entry an operator retries or skips
     * it by. A parking cut short before that write leaves at most an entry whose timers are not parked, which a retry or
     * a skip resolves finding none; the timer, still claimed, is attempted again once the claim lapses, and parked then.
     * After it, unless the store answered that it did not take (one whose answer was lost may have), [keepEntry] sees to
     * it that the entry stands, though the partition is handed off meanwhile.
     *
     * [requestId] is the firing's, which the claimed timer derived when it was sent: [timer] may be a copy of that one,
     * and a copy would derive it again.
     */
    suspend fun park(
        part: TimerPart,
        timer: Timer,
        attempts: Int,
        reason: String,
        now: Long,
        requestId: String,
    ) {
        val entries = ParkedAggregates(runner.ledger)
        val target = parkedTargetOf(timer, requestId)
        val attempt = ParkAttempt()
        val record: suspend () -> Parking = {
            attempt.run { id ->
                entries.park(entryOf(timer, target, reason, attempt.nextFailedAt(runner.clock.millis()), id))
            }
        }
        if (runner.parks.attempt("record the parked target of the timer ${timer.id}") { record() } == null) {
            // Never parked without its entry: its last attempt is made again after the backoff, and parks then.
            val backoff = runner.options.retry.backoff(attempts)
            logger.error { "The timer ${timer.id} is not parked without its ledger entry; attempting it again in $backoff." }
            runner.settle(
                part,
                timer,
                timer.copyWith(
                    status = TimerStatus.PENDING,
                    outcome = reason,
                    dueAt = now + backoff.inWholeMilliseconds,
                ),
            )
            return
        }
        val parked = TimerChange(
            timer,
            timer.copyWith(status = TimerStatus.PARKED, attempts = attempts, outcome = reason, dueAt = now),
        )
        withContext(NonCancellable) {
            val written = runner.parks.attempt("park the timer ${timer.id}") {
                runner.store.settle(listOf(parked)).single()
            }
            if (written != false) keepEntry(target, parked.takeIf { written == null }, record)
        }
        part.done(timer.id)
    }

    /**
     * Gives [target]'s parking its next revision, a timer of the target just written PARKED: an operator's retry or
     * skip that read the PARKED timers before takes the entry off only at the revision it read ([release]). One that
     * took it off already left the timer without: the entry is recorded again through [record] with a fresh
     * `parkingId` and strictly later `failedAt` (#10958), while a timer of the target is PARKED, or may be, the write
     * [unanswered]. A ledger that fails is tried until it answers, on the loop's
     * scope, whoever owns the partition by then (#10898); only a node that stops before it does leaves it undone. An
     * operator may have settled the target by a later try: that one, finding the entry gone, writes [unanswered] again
     * before it asks the store whether a timer is left, so none is PARKED behind the answer.
     */
    private suspend fun keepEntry(
        target: AggregateRef,
        unanswered: TimerChange?,
        record: suspend () -> Parking,
    ) {
        val action = "keep the ledger entry of the parked timers of $target"
        suspend fun keep(timerLeft: suspend () -> Boolean) {
            // For the revision alone: a timer lies at no sequence of a partition.
            while (!runner.ledger.hold(runner.parkedSubscription, target, through = 0L) && timerLeft()) {
                record()
            }
        }
        runner.parks.attempt(action) { keep { unanswered != null || parkedTimersOf(target).isNotEmpty() } }
            ?: runner.scope.launch {
                // Runs on whatever the runner is given, so its report is its own, until the ledger answers.
                val report = LoopReport.open(coroutineContext, "parks of ${runner.context}")
                try {
                    retryForever(runner.options.retry, { action }, { report.noted(it) }) {
                        keep {
                            unanswered?.let { runner.store.settle(listOf(it)) }
                            parkedTimersOf(target).isNotEmpty()
                        }
                    }
                } finally {
                    report.clear()
                }
            }
    }

    /** The ledger entry of [timer] under [target], parked with [reason] at [now]. */
    private fun entryOf(
        timer: Timer,
        target: AggregateRef,
        reason: String,
        now: Long,
        parkingId: String? = null,
    ) = if (parkingId == null) {
        ParkedAggregate.of(runner.parkedSubscription, target, timer.partition, 1, "${timer.id}: $reason", now)
    } else {
        ParkedAggregate.of(
            runner.parkedSubscription,
            target,
            timer.partition,
            1,
            "${timer.id}: $reason",
            now,
            parkingId = parkingId,
        )
    }

    private companion object {
        val logger = KotlinLogging.logger(TimerRunner::class.java.name)

        /**
         * What the id [parkedTargetOf] gives a timer that names no aggregate starts with. No aggregate id admission
         * takes holds a `/` ([me.ahoo.wow.kernel.AggregateIds.UNCARRIED]), so none starts so: an aggregate whose own
         * id is `(none):` and any text, a request id included, stays itself.
         */
        const val UNNAMED = "${AggregateRef.UNASSIGNED}/"
    }
}
