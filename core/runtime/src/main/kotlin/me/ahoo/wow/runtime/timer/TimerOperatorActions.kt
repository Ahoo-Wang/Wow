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
import me.ahoo.wow.spi.ledger.ParkedAggregate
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
        if (part != null && !runner.reserveLocal(part, loaded.id)) {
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

    @Suppress("LongMethod", "LongParameterList", "TooGenericExceptionCaught")
    private suspend fun executeClaimedFire(
        owner: AggregateRef,
        key: String,
        loaded: Timer,
        probe: Timer?,
        part: TimerRunner.Part?,
        now: Instant?,
        realNow: Long,
        effectiveInstant: Instant,
    ): TimerTriggerResult {
        var claimed: Timer? = null
        var sent: TimerFireResult? = null
        val restored = runner.restoredPending(loaded)
        try {
            val claim = claimOf(loaded, realNow)
            if (!runner.store.settle(listOf(TimerChange(loaded, claim))).single()) {
                return raceLostResult(owner, key, effectiveInstant, runner.store.find(owner, key), realNow)
            }
            claimed = claim
            val firedResult = fireDetailed(claim, now?.toEpochMilli(), realNow).also { sent = it }
            if (firedResult.failed != null) {
                val failed = putBack(claim, restored, reasonOf(firedResult))
                claimed = null
                runner.offer(failed)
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
            val next = runner.fired(claim, checkNotNull(firedResult.outcome).value, runner.clock.millis(), probe)
            if (!runner.store.settle(listOf(TimerChange(claim, next))).single()) {
                claimed = null
                return raceLostResult(
                    owner,
                    key,
                    effectiveInstant,
                    runner.store.find(owner, key),
                    runner.clock.millis(),
                    listOf(firedResult.command),
                )
            }
            claimed = null
            runner.offer(next)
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
            claimed?.let { runCatching { putBack(it, restored, runner.classification.reasonOf(cancelled)) } }
            throw cancelled
        } catch (failure: Exception) {
            claimed?.let { runCatching { putBack(it, restored, runner.classification.reasonOf(failure)) } }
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
            part?.sending?.remove(loaded.id)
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
    private suspend fun putBack(claimed: Timer, restored: Timer, reason: String): Timer =
        restored.copyWith(outcome = reason).also {
            withContext(NonCancellable) { runner.store.settle(listOf(TimerChange(claimed, it))) }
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

    suspend fun retryFor(target: AggregateRef, failedAt: Long?): Int? {
        val now = runner.clock.millis()
        return actOnParked(target, failedAt, now) {
            it.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null, dueAt = now)
        }
    }

    suspend fun skip(target: AggregateRef, failedAt: Long? = null): Int? =
        actOnParked(target, failedAt, runner.clock.millis()) {
            it.copyWith(status = TimerStatus.CANCELLED, outcome = TimerOutcomes.SKIPPED, expireFrom = null)
        }

    /**
     * Settles the PARKED timers of [target] with [transition] and resolves its ledger entry. When [failedAt] is named,
     * reads the PARKED timers before checking the ledger so a timer parked anew after the check is never loaded into
     * the cancel/retry batch, relies on [me.ahoo.wow.spi.timer.TimerStore.settle]'s conditional match (with parking
     * setting `dueAt = now` on PARKED rows) to reject rows replaced after the read, and conditionally resolves
     * [failedAt] in the ledger (#8949, #8996).
     */
    private suspend fun actOnParked(
        target: AggregateRef,
        failedAt: Long?,
        now: Long,
        transition: (Timer) -> Timer,
    ): Int? {
        if (failedAt == null) {
            val changes = runner.store.parked(target).map { TimerChange(it, transition(it)) }
            val settled = runner.store.settle(changes).count { it }
            resolve(target, now, null)
            return settled
        }
        val parked = runner.store.parked(target)
        if (runner.ledger.parked(runner.parkedSubscription, target)?.failedAt != failedAt) {
            return null
        }
        val settled = runner.store.settle(parked.map { TimerChange(it, transition(it)) }).count { it }
        val removed = resolve(target, now, failedAt)
        return if (removed != null || settled > 0) settled else null
    }

    /**
     * Resolves [target]'s ledger entry once an operator's retry or skip settled the PARKED timers it read, then records
     * it again for a timer of [target] still PARKED: one parked meanwhile, on any node, that the operator's call never
     * read. A parking writes its timer PARKED and then records its entry again; this resolves the entry and then reads
     * the PARKED timers. Whichever of the two comes last finds the other's write, so a PARKED timer keeps its entry,
     * with no lock across the nodes. A resolve that threw may have been applied, so it reads them as well, and the
     * caller gone cuts none of it (#10898).
     */
    private suspend fun resolve(target: AggregateRef, now: Long, parking: Long?): ParkedAggregate? =
        withContext(NonCancellable) {
            val removed = runCatching { runner.ledger.resolveAnywhere(runner.parkedSubscription, target, parking) }
            if (removed.isFailure || removed.getOrNull() != null || parking == null) {
                runner.store.parked(target).firstOrNull()?.let {
                    runner.ledger.park(entryOf(it, it.outcome.orEmpty(), now))
                }
            }
            removed.getOrThrow()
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
    suspend fun park(part: TimerRunner.Part, timer: Timer, attempts: Int, reason: String, now: Long) {
        val entry = entryOf(timer, reason, now)
        if (runner.quietly("record the parked target of the timer ${timer.id}") { runner.ledger.park(entry) } == null) {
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
        if (runner.quietly("park the timer ${timer.id}") { runner.store.settle(listOf(parked)).single() } != false) {
            runner.quietly("record the parked target of the timer ${timer.id} again") { runner.ledger.park(entry) }
        }
        part.sending.remove(timer.id)
    }

    /** The ledger entry of [timer]'s target, parked with [reason] at [now]. */
    private fun entryOf(timer: Timer, reason: String, now: Long) =
        ParkedAggregate(runner.parkedSubscription, timer.target, timer.partition, 1, "${timer.id}: $reason", now)

    private companion object {
        val logger = KotlinLogging.logger(TimerRunner::class.java.name)
    }
}
