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

import kotlin.time.Duration.Companion.nanoseconds

/**
 * The `loops` component of a node's health ([NodeHealth]): the background loops whose rounds keep failing, which a
 * store that answers its probe does not show ([LoopReport], kept by the node's [NodeFatals]). A loop is listed,
 * `DEGRADED`, once its rounds have failed for [HealthOptions.storeDownAfter] with none that worked between them; one
 * that only has rounds when it is given work ([LoopReport.onDemand]) no longer once its last failure is older than
 * [HealthOptions.storeWindow], for no round may ever tell that it works again. Loops of one name are one entry, the one
 * that has failed the longest. `UP` with no entry otherwise; never `DOWN`, and never part of readiness or liveness: the
 * node serves meanwhile, and a restart mends no store.
 */
internal object LoopsHealth {
    fun of(fatals: NodeFatals, options: HealthOptions): ComponentHealth {
        val now = fatals.nanos()
        val lasting = fatals.failingLoops.mapNotNull { report ->
            report.failing?.takeIf { lasts(it, now, report.onDemand, options) }?.let { report.name to it }
        }
        val worst = lasting.groupBy({ it.first }, { it.second }).toSortedMap().map { (name, runs) ->
            entry(name, runs.minBy { it.since }, now)
        }
        return ComponentHealth.of(NodeHealth.LOOPS, worst)
    }

    private fun lasts(run: LoopReport.Failing, now: Long, onDemand: Boolean, options: HealthOptions): Boolean =
        (run.last - run.since).nanoseconds >= options.storeDownAfter &&
            (!onDemand || (now - run.last).nanoseconds <= options.storeWindow)

    /** What a probe shows of a [run] of failures: the class alone of its error, whose message may carry data. */
    private fun entry(name: String, run: LoopReport.Failing, now: Long) = ComponentHealth(
        name,
        HealthStatus.DEGRADED,
        linkedMapOf(
            "failingMillis" to (now - run.since).nanoseconds.inWholeMilliseconds,
            "failures" to run.rounds,
            "lastError" to run.error,
        ),
    )
}
