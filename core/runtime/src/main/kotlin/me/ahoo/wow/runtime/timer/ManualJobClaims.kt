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

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * The claims manual `@OnSchedule` job runs take on their job instances' tick timers, through [runner]'s store and
 * partitions ([TimerRunner.manualJobs]): taken where the claim is written ([claim]), renewed for as long as the run
 * lasts ([withClaim]), and given back, the slot advanced or put back as loaded ([release]). A lapsed claim of a slot not
 * due, left by a node that died inside a run, is put back by the owner's loop ([TimerRunner]).
 */
internal class ManualJobClaims(private val runner: TimerRunner) {
    private val store get() = runner.store
    private val options get() = runner.options

    /**
     * Atomically claims a pending [key] timer of [owner] for the duration of a manual `@OnSchedule` job run, which keeps
     * it renewed ([withClaim]), so [TimerLoop] on any node cannot fire a regular tick for the same job instance
     * while the run is in it. The clock is read here, where the claim is written: a run of several job instances (the
     * shards of a job) gives each its claim's full time.
     *
     * Only a PENDING timer is claimed. A claim that lapsed is never taken over ([ManualTimerClaim.Lapsed]): its holder,
     * the regular loop or a fire-timer, may still be sending the slot's tick, which would then run beside the manual
     * run, or after it under the slot's own id (#9014). The owner of the partition sends the slot again under that id,
     * or puts a slot not due back.
     */
    suspend fun claim(owner: AggregateRef, key: String): ManualTimerClaim {
        val loaded = store.find(owner, key) ?: return ManualTimerClaim.None
        val realNow = runner.clock.millis()
        if (loaded.status == TimerStatus.FIRING) {
            return if (loaded.dueAt > realNow) ManualTimerClaim.InProgress else ManualTimerClaim.Lapsed
        }
        if (loaded.status != TimerStatus.PENDING) {
            return ManualTimerClaim.None
        }
        val part = runner.partOf(loaded.partition)
        if (part != null && !runner.reserveLocal(part, loaded)) {
            return ManualTimerClaim.InProgress
        }
        val claim = loaded.copyWith(
            status = TimerStatus.FIRING,
            dueAt = realNow + options.claimTtl.inWholeMilliseconds,
        )
        var won = false
        var threw = true
        try {
            won = store.settle(listOf(TimerChange(loaded, claim))).single()
            threw = false
        } finally {
            if (!won) {
                runner.releaseLocal(part, loaded.id, if (threw) loaded else null)
            }
        }
        if (!won) {
            return ManualTimerClaim.InProgress
        }
        return ManualTimerClaim.Held(loaded, claim, part)
    }

    /**
     * Runs [block], a manual `@OnSchedule` job run, under the [claim] it took: every third of [TimerOptions.claimTtl]
     * the claim's deadline is moved a claim's time ahead of the clock, by a conditional write from the row as the store
     * last confirmed it ([renew]). Without it a run longer than its claim reads as one whose node died: [TimerStore.due]
     * lists the claim as lapsed, the owner of the partition sends the slot's tick, and nothing deduplicates that tick
     * against a run that calls the handlers, which commits none. A claim found held by another ends [block] with
     * [ManualClaimLostException]; a schedule replaced or cancelled under the run ends the renewals and lets [block] run
     * on. A write that fails, or whose answer is lost, ends nothing: it is tried again at the next renewal.
     */
    suspend fun <T> withClaim(claim: ManualTimerClaim.Held, block: suspend () -> T): T =
        coroutineScope {
            // Ends with the run (cancelled below), at a schedule changed under it, or at a claim found lost.
            val renewing = launch {
                do {
                    delay(options.claimTtl / RENEWALS_PER_CLAIM)
                } while (renew(claim))
            }
            try {
                block()
            } finally {
                // Never cut a renewal at its write: the release starts from the row it wrote.
                withContext(NonCancellable) { renewing.cancelAndJoin() }
            }
        }

    /**
     * Moves the deadline of [claim] a claim's time ahead of the clock, from the row as the store last confirmed it;
     * false when the schedule was replaced or cancelled under the run and there is no claim to keep.
     *
     * @throws ManualClaimLostException when the store holds the timer otherwise: claimed by another after a lapse, moved
     * on to another slot, fired, parking, parked, or put back with its slot come due.
     */
    private suspend fun renew(claim: ManualTimerClaim.Held): Boolean {
        repeat(2) {
            val from = claim.claimed
            val renewed = from.copyWith(
                status = TimerStatus.FIRING,
                dueAt = runner.clock.millis() + options.claimTtl.inWholeMilliseconds,
            )
            val written = withContext(NonCancellable) {
                runner.writes.attempt("renew the claim of the timer ${from.id}") {
                    store.settle(listOf(TimerChange(from, renewed))).single()
                }
            }
            when (written) {
                true -> {
                    claim.confirmed(renewed)
                    return true
                }

                // Unknown: it may have landed. Tried again at the next renewal, from the row confirmed or this one.
                null -> {
                    claim.unconfirmed(renewed)
                    return true
                }

                false -> when (heldNow(claim)) {
                    ManualClaimState.HELD -> Unit // Ours, or put back and held by none: renewed from it at once.
                    ManualClaimState.UNKNOWN -> return true
                    ManualClaimState.GONE -> return false
                    ManualClaimState.LOST -> throw ManualClaimLostException(from.id)
                }
            }
        }
        return true
    }

    /**
     * What the store holds of [claim]'s timer after a conditional write from [ManualTimerClaim.Held.claimed] did not
     * take: [ManualClaimState.HELD] (a row this run wrote whose answer was lost, or the claimed slot put back PENDING
     * at its time, not due yet, which none holds: confirmed from now on, the next write from it),
     * [ManualClaimState.GONE] (no such timer any more: replaced, cancelled, deleted), [ManualClaimState.LOST] (the
     * same timer, held otherwise), or [ManualClaimState.UNKNOWN] (the read failed).
     */
    private suspend fun heldNow(claim: ManualTimerClaim.Held): ManualClaimState {
        val owner = claim.loaded.owner
        val key = claim.loaded.key
        val current = withContext(NonCancellable) {
            runner.writes.attempt("read the claimed timer ${claim.loaded.id}") { Optional(store.find(owner, key)) }
        } ?: return ManualClaimState.UNKNOWN
        val timer = current.value
        return when {
            timer == null || timer.id != claim.loaded.id || timer.status == TimerStatus.CANCELLED -> ManualClaimState.GONE
            claim.isOurs(timer) || claim.isPutBack(timer, runner.clock.millis()) -> {
                claim.confirmed(timer)
                ManualClaimState.HELD
            }

            else -> ManualClaimState.LOST
        }
    }

    /**
     * Releases a [claim] taken by [claim]: when [advance] is true (a full manual run covering a slot that
     * was already due), advances the recurring timer to its next slot so [TimerLoop] does not re-run the same slot;
     * otherwise restores the timer to PENDING as loaded. Written from the row as the store last confirmed it, or from a
     * renewal of this run whose answer was lost. A write that fails ends nothing: the claim lapses into the loop's
     * recovery, and the run keeps the outcome it computed (#9414).
     *
     * @return false when the store holds the timer otherwise: the claim was lost, and the slot may run again.
     */
    suspend fun release(claim: ManualTimerClaim.Held, advance: Boolean, realNow: Long): Boolean =
        // Never cut by the run's cancellation (its caller gone): a claim left to lapse lets the slot run again.
        withContext(NonCancellable) { released(claim, advance, realNow) }

    private suspend fun released(claim: ManualTimerClaim.Held, advance: Boolean, realNow: Long): Boolean {
        var offered: Timer? = null
        try {
            val next = if (advance) {
                runCatching { ScheduleSlots.afterFired(claim.claimed, realNow) }.getOrNull()
                    ?.copyWith(outcome = TimerOutcomes.COMMITTED)
                    ?: runner.restoredPending(claim.loaded)
            } else {
                runner.restoredPending(claim.loaded)
            }
            repeat(2) {
                val written = runner.writes.attempt("release the claim of the timer ${claim.loaded.id}") {
                    store.settle(listOf(TimerChange(claim.claimed, next))).single()
                }
                when (written) {
                    true -> {
                        offered = next
                        return true
                    }

                    null -> {
                        offered = next
                        return true
                    }

                    false -> when (heldNow(claim)) {
                        ManualClaimState.HELD -> Unit // Released from that row at once.
                        ManualClaimState.LOST -> return false
                        ManualClaimState.GONE, ManualClaimState.UNKNOWN -> return true
                    }
                }
            }
            return true
        } finally {
            runner.releaseLocal(claim.part, claim.loaded.id, offered)
        }
    }

    private companion object {
        /** How many times a manual run's claim is renewed within one [TimerOptions.claimTtl]. */
        const val RENEWALS_PER_CLAIM = 3
    }
}

/** Claim state of a job instance's tick timer during a manual `@OnSchedule` run. */
internal sealed interface ManualTimerClaim {
    data object None : ManualTimerClaim
    data object InProgress : ManualTimerClaim

    /** Claimed by another whose claim lapsed, the slot perhaps still being sent: left to the partition's owner. */
    data object Lapsed : ManualTimerClaim

    /** The claim [ManualJobClaims.claim] won, renewed while the run lasts ([ManualJobClaims.withClaim]). */
    class Held(val loaded: Timer, claimed: Timer, val part: TimerPart?) : ManualTimerClaim {
        /** The claimed row as the store last confirmed it: each renewal moves its deadline. */
        @Volatile
        var claimed: Timer = claimed
            private set

        /** The deadlines of this run's renewals since [claimed] whose answers were lost: any may be the store's. */
        private val unconfirmed: MutableSet<Long> = ConcurrentHashMap.newKeySet()

        internal fun confirmed(timer: Timer) {
            claimed = timer
            unconfirmed.clear()
        }

        internal fun unconfirmed(timer: Timer) {
            unconfirmed += timer.dueAt
        }

        /** Whether [timer] is a row this run wrote: [claimed] but for a deadline of a renewal whose answer was lost. */
        internal fun isOurs(timer: Timer): Boolean = timer.id == claimed.id &&
            timer.status == TimerStatus.FIRING &&
            timer.slot == claimed.slot &&
            timer.slotDueAt == claimed.slotDueAt &&
            timer.attempts == claimed.attempts &&
            timer.dueAt in unconfirmed

        /**
         * Whether [timer] is the claimed slot put back PENDING at its time by the owner of the partition, which found the
         * claim lapsed while the slot was not due at [now] ([TimerRunner]): none holds it, and nothing of it was sent.
         */
        internal fun isPutBack(timer: Timer, now: Long): Boolean = timer.id == claimed.id &&
            timer.status == TimerStatus.PENDING &&
            timer.slot == claimed.slot &&
            timer.slotDueAt == claimed.slotDueAt &&
            timer.attempts == claimed.attempts &&
            timer.dueAt == timer.slotDueAt &&
            timer.slotDueAt > now
    }
}

/** What the store holds of a manual run's claimed timer after a write from the confirmed row did not take. */
private enum class ManualClaimState { HELD, GONE, LOST, UNKNOWN }

/** A read's answer, null included: the report's null ([TimerRunner.writes]) is a failed read. */
private class Optional<T>(val value: T?)

/**
 * A manual `@OnSchedule` job run's claim of its job instance's tick timer ([ManualJobClaims.withClaim]) that the
 * store holds otherwise: claimed by the owner of the partition after a lapse (a node paused, or clocks apart, for longer
 * than two thirds of [TimerOptions.claimTtl]), so the regular tick may run the same slot. The run stops where it stands.
 */
internal class ManualClaimLostException(val timerId: String) :
    IllegalStateException("The claim of the job instance's tick timer $timerId is lost.")
