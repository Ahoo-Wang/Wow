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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.subscription.EntryAdmission
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Bounds one bounded context's snapshot backfill writes on a node across every aggregate type and target store:
 * - [maxConcurrentWrites]: at most that many store writes (`save`, `saveAll`, `rebuilds.rewrite`) in flight at once
 *   (`0` bounds none);
 * - [writeRate]: average snapshots a second actually written across all backfills (`0` bounds none), with bursts up
 *   to `slots * writeBatch` ([inFlightLimit]);
 * - [writeShare]: wall-time share spent writing per active write slot (`1.0` adds no rest).
 *
 * Pacing waits (`writeRate`, `writeShare`, and the in-flight admission window) run in [EntryAdmission] before a
 * subscription handler attempt starts, so they never count against the handler timeout or in-place retry budget and
 * give up immediately when a partition stops. Debt is charged only when a store write runs (`write(count)`), so full
 * waves of up to [inFlightLimit] entries are admitted together (preserving [SnapshotWrites] batching), no-op entries
 * that skip writing cost zero rate budget, and consecutive back-to-back writes accumulate share rest, even when a
 * write outlasts the rest owed before it.
 */
@InternalWowApi
class BackfillThrottle internal constructor(
    val maxConcurrentWrites: Int,
    val writeRate: Int,
    val writeShare: Double,
    val writeBatch: Int = SnapshotOptions.DEFAULT_WRITE_BATCH,
    private val time: TimeSource = TimeSource.Monotonic,
    private val sleep: suspend (Duration, Deferred<Unit>) -> Boolean = ::awaitDurationOrStop,
) {
    /** Concurrency cap applied to the semaphore and dedicated backfills' in-flight counts; null when unbounded. */
    val slotLimit: Int? = when {
        maxConcurrentWrites > 0 -> maxConcurrentWrites
        writeShare < 1.0 -> 1
        else -> null
    }

    /** Most backfill entries admitted into handler attempts at once across the context (`slots * writeBatch`). */
    val inFlightLimit: Int =
        ((slotLimit?.coerceAtMost(MAX_ADMISSION_SLOTS) ?: DEFAULT_ADMISSION_SLOTS).toLong() * writeBatch.coerceAtLeast(1))
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    private val semaphore: Semaphore? = slotLimit?.let { Semaphore(it) }
    private val gateLock = Any()

    // All mutable fields below are guarded by [gateLock].
    private var inFlight: Int = 0
    private var pacing: Boolean = false
    private val queue = ArrayDeque<CompletableDeferred<Unit>>()
    private var slotFreed: CompletableDeferred<Unit>? = null

    /**
     * When the writes so far, spread over all slots, are down to [writeShare] of the time passed. Kept once it expires:
     * a write that began before it still builds on it.
     */
    private var shareDeadline: TimeMark? = null

    /** Rate debt deadline advanced only when snapshots are actually written in [write]. */
    private var nextRateAt: TimeMark? = null

    /** Pre-attempt [EntryAdmission] that throttles entries whose type matches [active] and passes all others through. */
    fun admission(active: (AggregateType) -> Boolean): EntryAdmission = object : EntryAdmission {
        override fun tryEnter(type: AggregateType): AutoCloseable? =
            if (!active(type)) NOOP_LEASE else tryAdmit()

        override suspend fun enter(type: AggregateType, stop: Deferred<Unit>): AutoCloseable? =
            if (!active(type)) NOOP_LEASE else admit(stop)
    }

    /**
     * Executes one backfill store write of [count] snapshots under the concurrency semaphore, rechecking
     * [membershipHeld] once the permit is held, and records elapsed wall time ([writeShare]) and snapshot count
     * ([writeRate]) in `finally`.
     */
    suspend fun <T> write(
        count: Int = 1,
        membershipHeld: () -> Boolean = { true },
        block: suspend () -> T,
    ): T {
        val permits = semaphore
        if (permits == null) {
            return runMeasured(count, membershipHeld, block)
        }
        return permits.withPermit { runMeasured(count, membershipHeld, block) }
    }

    private suspend fun <T> runMeasured(
        count: Int,
        membershipHeld: () -> Boolean,
        block: suspend () -> T,
    ): T {
        if (!membershipHeld()) {
            throw StorageUnavailableException(
                "Model membership is not held after awaiting backfill write permit; deferring write.",
            )
        }
        val measureShare = writeShare < 1.0
        val began = if (measureShare) time.markNow() else null
        return try {
            block()
        } finally {
            recordRateDebt(count)
            if (began != null) {
                recordShareRest(began, began.elapsedNow())
            }
        }
    }

    private fun tryAdmit(): AutoCloseable? = synchronized(gateLock) {
        if (pacing || queue.isNotEmpty() || inFlight >= inFlightLimit) return null
        if (shareWaitLocked().isPositive()) return null
        if (rateWaitLocked().isPositive()) return null
        inFlight++
        Lease()
    }

    private suspend fun admit(stop: Deferred<Unit>): AutoCloseable? {
        if (!acquirePacingTurn(stop)) return null
        var admitted = false
        try {
            while (!stop.isCompleted) {
                when (val step = nextStepLocked()) {
                    Step.Admitted -> {
                        admitted = true
                        return Lease()
                    }
                    is Step.WaitSlot -> {
                        val ready = select<Boolean> {
                            stop.onAwait { false }
                            step.signal.onAwait { true }
                        }
                        if (!ready) return null
                    }
                    is Step.WaitTime -> {
                        if (!sleep(step.duration, stop)) return null
                    }
                }
            }
            return null
        } finally {
            if (!admitted) {
                synchronized(gateLock) { handOverLocked() }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun acquirePacingTurn(stop: Deferred<Unit>): Boolean {
        val turn = synchronized(gateLock) {
            if (!pacing && queue.isEmpty()) {
                pacing = true
                return true
            }
            CompletableDeferred<Unit>().also { queue.addLast(it) }
        }
        val acquired = try {
            select<Boolean> {
                stop.onAwait { false }
                turn.onAwait { true }
            }
        } catch (cancelled: CancellationException) {
            leaveQueue(turn)
            throw cancelled
        }
        if (!acquired) {
            leaveQueue(turn)
        }
        return acquired
    }

    private fun leaveQueue(turn: CompletableDeferred<Unit>) {
        synchronized(gateLock) {
            if (!queue.remove(turn)) {
                // Already popped and completed by a hand-over; pass the turn along.
                handOverLocked()
            }
        }
    }

    private fun nextStepLocked(): Step = synchronized(gateLock) {
        if (inFlight >= inFlightLimit) {
            val signal = CompletableDeferred<Unit>().also { slotFreed = it }
            return@synchronized Step.WaitSlot(signal)
        }
        val shareWait = shareWaitLocked()
        if (shareWait.isPositive()) {
            return@synchronized Step.WaitTime(shareWait)
        }
        val rateWait = rateWaitLocked()
        if (rateWait.isPositive()) {
            return@synchronized Step.WaitTime(rateWait)
        }
        inFlight++
        handOverLocked()
        Step.Admitted
    }

    private fun handOverLocked() {
        val next = queue.removeFirstOrNull()
        if (next != null) {
            next.complete(Unit)
        } else {
            pacing = false
        }
    }

    private fun releaseAdmission() {
        val wake = synchronized(gateLock) {
            inFlight--
            val signal = slotFreed
            slotFreed = null
            signal
        }
        wake?.complete(Unit)
    }

    private fun recordRateDebt(count: Int) {
        if (writeRate <= 0 || count <= 0) return
        val cost = (1.seconds * count) / writeRate
        if (!cost.isPositive()) return
        synchronized(gateLock) {
            val now = time.markNow()
            val existing = nextRateAt?.takeIf { (-it.elapsedNow()).isPositive() }
            val base = existing ?: now
            nextRateAt = if (cost.isFinite()) base + cost else now + MAX_SHARE_REST
        }
    }

    private fun rateWaitLocked(): Duration {
        if (writeRate <= 0) return Duration.ZERO
        val target = nextRateAt ?: return Duration.ZERO
        val remaining = -target.elapsedNow()
        return if (remaining.isPositive()) {
            remaining
        } else {
            nextRateAt = null
            Duration.ZERO
        }
    }

    /** Moves [shareDeadline] on by the time that a write which [began] and [took] so long needs at [writeShare]. */
    private fun recordShareRest(began: TimeMark, took: Duration) {
        if (writeShare >= 1.0 || !took.isPositive()) return
        val slots = slotLimit ?: return
        val raw = (took / writeShare) / slots
        val increment = if (raw.isFinite()) raw.coerceAtMost(MAX_SHARE_REST) else MAX_SHARE_REST
        synchronized(gateLock) {
            // Less time has passed since the later mark. A deadline the write began after is idle time: no credit.
            val base = shareDeadline?.takeIf { it.elapsedNow() < began.elapsedNow() } ?: began
            val next = base + increment
            shareDeadline = if (-next.elapsedNow() > MAX_SHARE_REST) time.markNow() + MAX_SHARE_REST else next
        }
    }

    private fun shareWaitLocked(): Duration {
        if (writeShare >= 1.0) return Duration.ZERO
        val deadline = shareDeadline ?: return Duration.ZERO
        val remaining = -deadline.elapsedNow()
        return if (remaining.isPositive() && remaining.isFinite()) remaining else Duration.ZERO
    }

    private inner class Lease : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                releaseAdmission()
            }
        }
    }

    private sealed interface Step {
        data object Admitted : Step
        class WaitSlot(val signal: CompletableDeferred<Unit>) : Step
        class WaitTime(val duration: Duration) : Step
    }

    @InternalWowApi
    companion object {
        /** Upper bound on active write slots counted toward the in-flight admission window. */
        private const val MAX_ADMISSION_SLOTS: Int = 64

        /** Default admission slot multiplier when rate-limited without an explicit concurrency cap. */
        private const val DEFAULT_ADMISSION_SLOTS: Int = 2

        /** Fail-closed ceiling on the queued share rest so non-finite arithmetic never drops the rest. */
        internal val MAX_SHARE_REST: Duration = 1.hours

        private val NOOP_LEASE: AutoCloseable = AutoCloseable {}

        fun of(
            options: SnapshotOptions,
            time: TimeSource = TimeSource.Monotonic,
            sleep: suspend (Duration, Deferred<Unit>) -> Boolean = ::awaitDurationOrStop,
        ): BackfillThrottle? = if (
            options.backfillMaxConcurrentWrites == 0 &&
            options.backfillWriteRate == 0 &&
            options.backfillWriteShare >= 1.0
        ) {
            null
        } else {
            BackfillThrottle(
                options.backfillMaxConcurrentWrites,
                options.backfillWriteRate,
                options.backfillWriteShare,
                options.writeBatch,
                time,
                sleep,
            )
        }

        private suspend fun awaitDurationOrStop(duration: Duration, stop: Deferred<Unit>): Boolean {
            if (!duration.isPositive()) return !stop.isCompleted
            if (stop.isCompleted) return false
            return withTimeoutOrNull(duration) {
                stop.await()
                false
            } ?: true
        }
    }
}

/**
 * Wraps a target [SnapshotStore] so backfill writes (`save`, `saveAll`, and mismatch `rebuilds.rewrite`) share
 * [throttle] across all backfilling aggregate types and target stores of a context on this node. When [capInFlight]
 * is true (dedicated backfill subscriptions), the store's in-flight counts are capped at [BackfillThrottle.slotLimit];
 * when false (a store's own subscription carrying both live and initial-backfill types), steady-state types run
 * unwrapped with the store's full concurrency.
 */
internal class ThrottledBackfillStore(
    private val delegate: SnapshotStore,
    private val throttle: BackfillThrottle,
    private val capInFlight: Boolean = true,
    private val active: (AggregateType) -> Boolean = { true },
    private val membershipHeld: () -> Boolean = { true },
) : SnapshotStore by delegate {
    override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by delegate.rebuilds {
        override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
            if (active(snapshot.ref.type)) {
                throttle.write(1, membershipHeld) { delegate.rebuilds.rewrite(snapshot, before) }
            } else {
                delegate.rebuilds.rewrite(snapshot, before)
            }
    }

    override val writesInFlight: Int
        get() = if (capInFlight) {
            throttle.slotLimit?.let { minOf(delegate.writesInFlight, it).coerceAtLeast(1) } ?: delegate.writesInFlight
        } else {
            delegate.writesInFlight
        }

    override val catchUpWritesInFlight: Int
        get() = if (capInFlight) {
            throttle.slotLimit
                ?.let { minOf(maxOf(delegate.writesInFlight, delegate.catchUpWritesInFlight), it).coerceAtLeast(1) }
                ?: delegate.catchUpWritesInFlight
        } else {
            delegate.catchUpWritesInFlight
        }

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome =
        if (active(snapshot.ref.type)) {
            throttle.write(1, membershipHeld) { delegate.save(snapshot) }
        } else {
            delegate.save(snapshot)
        }

    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> = when {
        snapshots.isEmpty() -> emptyList()
        snapshots.any { active(it.ref.type) } -> throttle.write(snapshots.size, membershipHeld) {
            delegate.saveAll(snapshots)
        }
        else -> delegate.saveAll(snapshots)
    }
}
