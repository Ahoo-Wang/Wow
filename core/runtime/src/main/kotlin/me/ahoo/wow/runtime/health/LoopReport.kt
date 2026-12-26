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

package me.ahoo.wow.runtime.health

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.redacted
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What the rounds of one background loop of a node come to: the one way a loop goes on past a failed round. Each round
 * is an [attempt], or says how it went itself ([failed], [succeeded]). While the rounds fail, the report is [failing]
 * and the node's [NodeFatals] keep it, for the `loops` component of the node's health ([LoopsHealth]) to name the loop
 * once that lasts; a loop that works costs nothing there. The first failure of a run of them is a warning, the later
 * ones are logged at debug level, and the round that works again says so at info level, so a store that is down for an
 * hour is two lines, not one for each round. A failure is logged with the classes and the stack traces of its causes,
 * without their messages ([redacted]), which may hold a business's data.
 *
 * [launchLoop] and [launchWorker] open one for each loop, in the context of its rounds ([reportRound]), and [clear] it
 * once the loop ends. Work that shares a loop, or runs beside one, opens its own ([open]) and clears it as it stops:
 * what nobody runs any more is not failing. An [onDemand] loop tries something only when there is work for it, so its
 * last failure may stay the last thing it tried for good; the health forgets it after a while.
 *
 * A cancellation is no failure of a round: it is thrown, and ends the loop as it always did (`NodeLoops.kt`), as an
 * [Error] does.
 */
@InternalWowApi
class LoopReport private constructor(
    private val part: NodeFatals.NodeLoop?,
    loop: String,
    /** Whether the loop's rounds try something only when there is work for them. */
    internal val onDemand: Boolean,
) : AbstractCoroutineContextElement(LoopReport) {
    /** The loop as the health names it: `<component>/<name>/<loop>`; the loop alone outside a node. */
    val name: String = if (part == null) loop else "${part.component.value}/${part.name}/$loop"

    /** The run of failed rounds the loop is in; null while its last round worked, and before its first one failed. */
    @Volatile
    var failing: Failing? = null
        private set

    /** Runs [block], a round to [action]: what it returned, or null when it failed, which is reported ([failed]). */
    suspend fun <T : Any> attempt(action: String, block: suspend () -> T): T? = attempt(action, { true }, block)

    /** [attempt], a round that did not fail counted as one that worked only when [worked] says so of what it returned. */
    internal suspend fun <T : Any> attempt(action: String, worked: (T) -> Boolean, block: suspend () -> T): T? {
        val made = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Reported; the loop's next round tries again.
            failure: Exception,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            failed(action, failure)
            return null
        }
        if (worked(made)) {
            succeeded()
        }
        return made
    }

    /** A round to [action] failed with [failure]: a warning when the one before it worked, else at debug level. */
    fun failed(action: String, failure: Throwable) {
        val parts = (failure as? RoundFailure)?.let { ": ${it.message}" }.orEmpty()
        if (noted(failure).rounds == 1L) {
            logger.warn(failure.redacted()) {
                "The loop $where failed to $action$parts; it tries again. Its later failures are logged at debug " +
                    "level until it works again."
            }
        } else {
            logger.debug(failure.redacted()) { "The loop $where failed to $action again$parts." }
        }
    }

    /** Counts a round that failed with [failure], for a caller that logs it itself. */
    internal fun noted(failure: Throwable): Failing = synchronized(this) {
        val now = nanos()
        val error = ((failure as? RoundFailure)?.cause ?: failure).javaClass.name
        val run = failing
        val noted = Failing(run?.since ?: now, now, (run?.rounds ?: 0) + 1, error)
        failing = noted
        part?.fatals?.loopFailing(this)
        noted
    }

    /** A round worked: the loop is not failing any more. */
    fun succeeded() {
        if (failing == null) {
            return
        }
        ended()?.let { run ->
            logger.info {
                "The loop $where works again after ${(nanos() - run.since).nanoseconds} and ${run.rounds} failed rounds."
            }
        }
    }

    /** Forgets the failures, as the loop stops or its work goes to another node: nothing here fails any more. */
    fun clear() {
        ended()
    }

    /** Ends the run of failures: the run that ended, null when there was none. */
    private fun ended(): Failing? = synchronized(this) {
        failing.also {
            failing = null
            part?.fatals?.loopWorks(this)
        }
    }

    private val where: String get() = if (part == null) name else "$name on node ${part.fatals.node}"

    private fun nanos(): Long = part?.fatals?.nanos?.invoke() ?: System.nanoTime()

    override fun toString(): String = "LoopReport($name, $failing)"

    /**
     * A run of [rounds] failed rounds with none that worked between them: the first failed at [since], the last one at
     * [last] (both of [NodeFatals.nanos]), with an [error] of that class (its full name).
     */
    @InternalWowApi
    data class Failing(val since: Long, val last: Long, val rounds: Long, val error: String)

    @InternalWowApi
    companion object Key : CoroutineContext.Key<LoopReport> {
        private val logger = KotlinLogging.logger(LoopReport::class.java.name)

        /**
         * The report of [loop], run in a coroutine of [context], whose part of the node names it and keeps it while it
         * fails ([NodeFatals.contextOf]); one of a context without a part, outside a node, only logs.
         */
        fun open(context: CoroutineContext, loop: String, onDemand: Boolean = false): LoopReport =
            LoopReport(context[NodeFatals.NodeLoop], loop, onDemand)
    }
}

/**
 * Runs [block] as a round to [action] of the loop this coroutine runs ([LoopReport.attempt]): what it returned, or null
 * when it failed, which the loop's report tells. Called outside a loop, a failure is only logged.
 */
@InternalWowApi
suspend fun <T : Any> reportRound(action: String, block: suspend () -> T): T? =
    currentReport(action).attempt(action, block)

/**
 * [reportRound] for a round that may end without having tried what failed before: one that has not [worked], by what it
 * returned, leaves the loop's failures as they are, neither one more nor over.
 */
internal suspend fun <T : Any> reportRound(action: String, worked: (T) -> Boolean, block: suspend () -> T): T? =
    currentReport(action).attempt(action, worked, block)

/** The report of the loop this coroutine runs; outside a loop, one of [work] that only logs. */
internal suspend fun currentReport(work: String): LoopReport =
    currentCoroutineContext()[LoopReport] ?: LoopReport.open(EmptyCoroutineContext, work)
