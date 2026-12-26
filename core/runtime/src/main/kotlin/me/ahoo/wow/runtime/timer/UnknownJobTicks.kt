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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.kernel.schedule.UnknownScheduleJobException
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * Thrown by [ContextTimerFirer] when a job instance's tick failed because the node that decided it does not declare
 * [job] (#10420). [decidedHere] is true when this node itself decided the tick (and should report [job] in its health)
 * and false when another node answered the forwarded tick.
 */
internal class UnknownJobTickException(
    val ref: AggregateRef,
    val job: String,
    val decidedHere: Boolean,
    message: String,
) : IllegalStateException(message)

/**
 * The unknown-job failure [command] met when this settlement says the node that decided a job tick does not declare
 * the job (FAILED with [FrameworkCodes.SCHEDULE_JOB_INVALID], #10420). Never matches REJECTED or UNKNOWN.
 */
internal fun Settlement.unknownJobOf(command: Command<*>): UnknownJobTickException? =
    committed.error
        ?.takeIf {
            committed.status == CommandResult.Status.FAILED &&
                it.code == FrameworkCodes.SCHEDULE_JOB_INVALID
        }
        ?.let { error ->
            val local = cause as? UnknownScheduleJobException
            val job = local?.job ?: ScheduleJobModel.jobOf(command.ref.id)
            UnknownJobTickException(command.ref, job, decidedHere = local != null, message = error.message)
        }

/**
 * Retries ticks whose job this node does not declare ([UnknownJobTickException], #10420): keeps the slot PENDING after
 * backoff, preserves [Timer.expireFrom] so `misfire`, `skipped`, and `expiresAfter` hold once a node with the job takes
 * over, never increments [Timer.attempts] and never parks the timer, and records the unknown job on the owning
 * partition for [me.ahoo.wow.runtime.health.NodeHealth].
 *
 * Recording the unknown job before settling the timer PENDING and clearing it when the conditional settle returns false
 * linearizes with [cancelled] so a concurrent `DisableJob` never leaves a stale job name in health.
 */
internal class UnknownJobTicks(private val runner: TimerRunner) {
    @Volatile
    internal var warnings: RepeatedWarnings = RepeatedWarnings()

    suspend fun retry(
        part: TimerPart,
        current: Timer,
        claimed: Timer,
        unknown: UnknownJobTickException,
        now: Long,
    ) {
        part.busy.remove(claimed.id)
        if (unknown.decidedHere) {
            part.unknown.jobs[claimed.owner] = unknown.job
        }
        val tries = part.unknown.attempts.merge(claimed.owner, 1) { a, b ->
            minOf(a + b, MAX_BACKOFF_ATTEMPTS)
        } ?: 1
        val backoff = runner.options.retry.backoff(tries)
        warnings.due(unknown.job)?.let { held ->
            val since = if (held > 0) " ($held more retried so since the last line)" else ""
            val where = if (unknown.decidedHere) "on this node" else "on the node that decided its tick"
            logger.warn {
                "Job ${runner.context}.${unknown.job} is not declared $where; keeping its tick timer pending and " +
                    "retrying in $backoff$since."
            }
        }
        val next = claimed.copyWith(
            status = TimerStatus.PENDING,
            outcome = "${FrameworkCodes.SCHEDULE_JOB_INVALID}: unknown job ${unknown.job}",
            dueAt = now + backoff.inWholeMilliseconds,
            expireFrom = current.expireFrom ?: current.dueAt,
        )
        var keepMissed = false
        val written = try {
            runner.writes.attempt("retry the unknown-job timer ${claimed.id}") {
                runner.store.settle(listOf(TimerChange(claimed, next))).single()
            }.also { keepMissed = it == null }
        } finally {
            if (keepMissed) part.missed(claimed.id) else part.done(claimed.id)
        }
        when (written) {
            false -> part.unknown.clear(claimed.owner)
            true -> runner.offer(next)
            null -> Unit
        }
    }

    /** Clears [owner] when its tick timer (or every timer of the aggregate) is cancelled. */
    fun cancelled(parts: Collection<TimerPart>, owner: AggregateRef, key: String?) {
        if (key != null && key != ScheduleJobs.TICK_KEY) {
            return
        }
        parts.forEach { it.unknown.clear(owner) }
    }

    /** The unknown jobs the runner's owned [parts] met on their latest tries, sorted and distinct. */
    fun names(parts: Collection<TimerPart>): Set<String> =
        parts.flatMapTo(sortedSetOf()) { it.unknown.jobs.values }

    /** Per-partition unknown-job tracking, dropped automatically when the partition is stopped. */
    internal class PartState {
        val jobs = ConcurrentHashMap<AggregateRef, String>()
        val attempts = ConcurrentHashMap<AggregateRef, Int>()

        fun clear(owner: AggregateRef) {
            jobs.remove(owner)
            attempts.remove(owner)
        }
    }

    private companion object {
        /** Saturation cap for the in-memory backoff counter so indefinite retries never overflow and reach maxBackoff. */
        const val MAX_BACKOFF_ATTEMPTS = 32
        val logger = KotlinLogging.logger(TimerRunner::class.java.name)
    }
}
