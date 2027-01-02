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
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TimerTriggerResult
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageBusyException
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

        TimerStatus.PARKING -> TimerTriggerResult(
            status = TriggerStatus.PARKED,
            owner = owner,
            key = key,
            now = effectiveInstant,
            timerId = loaded.id,
            timerStatus = loaded.status,
            reason = "The schedule '$key' of $owner is parking (${loaded.outcome.orEmpty()}); retry or skip it under /wow/ops/parked.",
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

    /** The PARKING and PARKED timers the ledger parks under [target] ([parkedTargetOf]), by one read of the store. */
    private suspend fun parkedTimersOf(target: AggregateRef): List<Timer> {
        val parked = runner.store.parked(storeTargetOf(target))
        return if (target.id.startsWith(UNNAMED)) parked.filter { parkedTargetOf(it) == target } else parked
    }

    /**
     * Settles the PARKING and PARKED timers of [target] with [transition] and [release]s its ledger entry. Reads the
     * parked timers before the ledger entry so a timer parked anew after a named [parkingId] is checked is never
     * loaded into the cancel/retry batch, and relies on [me.ahoo.wow.spi.timer.TimerStore.settle]'s conditional match
     * (with parking setting `dueAt = now + claimTtl` on PARKING and `dueAt = now` on PARKED rows) to reject rows
     * replaced after the read (#8949, #8996).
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
        val settled = settleParked(target, parked, parkingId, transition)
        val outcome = entry?.let { release(it, now) } ?: ReleaseOutcome.ABSENT
        return when {
            settled > 0 || outcome == ReleaseOutcome.RESOLVED -> settled
            parkingId == null -> 0
            else -> null
        }
    }

    /**
     * Settles [parked] with [transition]; if any loaded `PARKING` row lost its conditional write (for instance because
     * the parking worker finished `PARKING -> PARKED` or reclaimed `PARKING -> PARKING` between read and settle),
     * re-reads the parked timers, re-verifies [parkingId] on the ledger entry so a concurrent retry and re-park under
     * another `parkingId` is never settled (#7422, #8949), and settles only matching rows of the same
     * `(id, slot, attempts)`.
     */
    private suspend fun settleParked(
        target: AggregateRef,
        parked: List<Timer>,
        parkingId: String?,
        transition: (Timer) -> Timer,
    ): Int {
        if (parked.isEmpty()) return 0
        val first = runner.store.settle(parked.map { TimerChange(it, transition(it)) })
        var settled = first.count { it }
        val missedParking = parked.filterIndexed { i, timer -> !first[i] && timer.status == TimerStatus.PARKING }
        if (missedParking.isNotEmpty()) {
            val identities = missedParking.mapTo(HashSet()) { Triple(it.id, it.slot, it.attempts) }
            val moved = parkedTimersOf(target).filter { Triple(it.id, it.slot, it.attempts) in identities }
            if (moved.isNotEmpty()) {
                if (parkingId != null &&
                    runner.ledger.parked(runner.parkedSubscription, target)?.parkingId != parkingId
                ) {
                    return settled
                }
                settled += runner.store.settle(moved.map { TimerChange(it, transition(it)) }).count { it }
            }
        }
        return settled
    }

    /**
     * Ends the parking [entry] of a target once an operator's retry or skip settled the PARKING/PARKED timers it read:
     * takes it off the ledger ([ReleaseOutcome.RESOLVED]), or, while a timer of the target is still PARKING or PARKED
     * (one that started parking meanwhile, on any node, that the operator's call never read), hands the entry over to
     * that one ([ReleaseOutcome.REPARKED]). [ReleaseOutcome.ABSENT] when the ledger holds that parking no more.
     *
     * Because parking transitions `FIRING -> PARKING` before writing the ledger (inserting a fresh entry or bumping an
     * existing entry's revision via `hold`) and [parkedTimersOf] sees both `PARKING` and `PARKED`, whichever of the
     * two comes last observes the other's write: an operator release never resolves an entry out from under a timer
     * that has entered `PARKING` or `PARKED`.
     */
    private suspend fun release(entry: ParkedAggregate, now: Long): ReleaseOutcome {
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
                is Parking.Changed -> return if (left == null) ReleaseOutcome.RESOLVED else ReleaseOutcome.REPARKED
                Parking.Absent -> return ReleaseOutcome.ABSENT
                is Parking.Refused -> standing = outcome.held
            }
        }
        return ReleaseOutcome.ABSENT
    }

    /**
     * Parks [timer], claimed in FIRING, its [attempts] spent:
     * 1. Conditionally transitions `FIRING -> PARKING` with `dueAt = now + claimTtl`. If the write loses its race
     *    (cancelled, rescheduled, or reclaimed), nothing touches the ledger.
     * 2. Records the target in the failure ledger (or bumps the standing entry's revision after PARKING is durable).
     * 3. Conditionally transitions `PARKING -> PARKED`.
     *
     * A crash or ledger outage after step 1 leaves the timer in `PARKING` until its claim deadline lapses; the
     * partition owner then reclaims it via [resumeParking] and completes steps 2–3 without re-sending the command.
     *
     * [requestId] is the firing's, which the claimed timer derived when it was sent: a copy would derive it again.
     */
    suspend fun park(
        part: TimerPart,
        timer: Timer,
        attempts: Int,
        reason: String,
        now: Long,
        requestId: String,
        expireFrom: Long? = timer.expireFrom,
    ) {
        val parking = timer.copyWith(
            status = TimerStatus.PARKING,
            attempts = attempts,
            outcome = reason,
            dueAt = now + runner.options.claimTtl.inWholeMilliseconds,
            expireFrom = expireFrom,
        )
        val won = runner.writes.attempt("start parking the timer ${timer.id}") {
            runner.store.settle(listOf(TimerChange(timer, parking))).single()
        }
        if (won != true) {
            if (won == null) part.missed(timer.id) else part.done(timer.id)
            return
        }
        finishParking(part, parking, requestId)
    }

    /**
     * Reclaims a lapsed `PARKING` [timer] (`PARKING -> PARKING` with a fresh claim deadline) and finishes ledger
     * publication and its `PARKING -> PARKED` transition without re-sending the command.
     */
    suspend fun resumeParking(part: TimerPart, timer: Timer, now: Long) {
        val reclaimed = timer.copyWith(dueAt = now + runner.options.claimTtl.inWholeMilliseconds)
        val won = runner.writes.attempt("claim the parking timer ${timer.id}") {
            runner.store.settle(listOf(TimerChange(timer, reclaimed))).single()
        }
        if (won != true) {
            if (won == null) part.missed(timer.id) else part.claimLost(timer)
            return
        }
        finishParking(part, reclaimed, reclaimed.requestId)
    }

    /**
     * Finishes parking a timer already claimed in `PARKING`: records its target in the failure ledger (or bumps a
     * standing entry's revision), then settles `PARKING -> PARKED`. A ledger failure leaves the timer in `PARKING`
     * to be reclaimed once its claim deadline lapses. If `PARKING -> PARKED` returns false (cancelled, rescheduled,
     * reclaimed, or settled by an operator since `PARKING` was written) and this call inserted a fresh ledger entry,
     * [release] cleans it up when no `PARKING`/`PARKED` timer remains for the target.
     */
    private suspend fun finishParking(part: TimerPart, parking: Timer, requestId: String) {
        val entries = ParkedAggregates(runner.ledger)
        val target = parkedTargetOf(parking, requestId)
        val reason = parking.outcome.orEmpty()
        val attempt = ParkAttempt()
        val recorded = runner.parks.attempt("record the parked target of the timer ${parking.id}") {
            recordForParking(entries, parking, target, reason, attempt)
        }
        if (recorded == null) {
            logger.error {
                "The timer ${parking.id} remains PARKING without its ledger entry; " +
                    "retrying after its claim expires in ${runner.options.claimTtl}."
            }
            part.done(parking.id)
            return
        }
        val parked = TimerChange(
            parking,
            parking.copyWith(status = TimerStatus.PARKED, dueAt = runner.clock.millis()),
        )
        val written = withContext(NonCancellable) {
            runner.parks.attempt("park the timer ${parking.id}") {
                runner.store.settle(listOf(parked)).single()
            }
        }
        if (written == false) {
            (recorded as? Parking.Changed)?.after?.let { inserted ->
                withContext(NonCancellable) {
                    runner.parks.attempt("release the ledger entry of ${parking.id}") {
                        release(inserted, runner.clock.millis())
                    }
                }
            }
        }
        part.done(parking.id)
    }

    /**
     * Records [target] in the failure ledger after [parking] is durable in `PARKING`, either by inserting a fresh
     * entry or by bumping a standing entry's revision via [me.ahoo.wow.spi.ledger.FailureLedger.hold]. Because this
     * write linearizes after `PARKING` is visible to [parkedTimersOf], any concurrent [release] that read before
     * `PARKING` fails its revision-fenced resolve and retries to observe this timer.
     */
    private suspend fun recordForParking(
        entries: ParkedAggregates,
        parking: Timer,
        target: AggregateRef,
        reason: String,
        attempt: ParkAttempt,
    ): Parking {
        repeat(RECORD_ATTEMPTS) {
            val parked = attempt.run { id ->
                entries.park(entryOf(parking, target, reason, attempt.nextFailedAt(runner.clock.millis()), id))
            }
            if (parked is Parking.Changed) return parked
            if (runner.ledger.hold(runner.parkedSubscription, target, through = 0L)) return parked
        }
        throw StorageBusyException(
            "The parked entry of $target for ${runner.parkedSubscription} kept changing under a write; retry later.",
        )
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

    /** Outcome of [release] on a standing ledger entry after an operator action. */
    private enum class ReleaseOutcome { RESOLVED, REPARKED, ABSENT }

    private companion object {
        val logger = KotlinLogging.logger(TimerRunner::class.java.name)

        /** Maximum retries of the park-or-hold loop before surfacing [StorageBusyException]. */
        const val RECORD_ATTEMPTS = 64

        /**
         * What the id [parkedTargetOf] gives a timer that names no aggregate starts with. No aggregate id admission
         * takes holds a `/` ([me.ahoo.wow.kernel.AggregateIds.UNCARRIED]), so none starts so: an aggregate whose own
         * id is `(none):` and any text, a request id included, stays itself.
         */
        const val UNNAMED = "${AggregateRef.UNASSIGNED}/"
    }
}
