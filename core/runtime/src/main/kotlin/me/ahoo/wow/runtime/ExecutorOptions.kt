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

package me.ahoo.wow.runtime

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import kotlin.time.Duration

/**
 * How a node's executors take commands.
 *
 * - [laneCapacity]: the commands one aggregate may have waiting in the executor.
 * - [maxBatch]: the most of one aggregate's queued commands the executor commits with one append;
 * 1 runs each alone.
 * - [maxInFlight]: the commands the node may have in flight in its executors, all contexts together
 *   ([InFlightLimit]); beyond it a command is refused as busy. Each partition append queue holds at most as many.
 * - [decideTimeout]: how long each attempt of a command's decision (its decide function and after hooks, unless they are
 *   pure) may run before it is ended, when what it waits on answers a cancellation or an interrupt, and the command
 *   answered `wow.command.decide-timeout` with nothing appended
 *   ([Executor.DEFAULT_DECIDE_TIMEOUT], 2 minutes, by default; [Duration.INFINITE] for none); [decideTimeouts], an
 *   aggregate type's own (#8484). The node's watch ends a decision no sooner than its bound and no later than a tenth
 *   of the shortest bound after ([me.ahoo.wow.kernel.AttemptWatch.periodOf]).
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class ExecutorOptions @InternalWowApi constructor(
    val laneCapacity: Int = Executor.DEFAULT_LANE_CAPACITY,
    val maxBatch: Int = Executor.DEFAULT_MAX_BATCH,
    val maxInFlight: Int = InFlightLimit.DEFAULT_MAX,
    val decideTimeout: Duration = Executor.DEFAULT_DECIDE_TIMEOUT,
    val decideTimeouts: Map<AggregateType, Duration> = emptyMap(),
) {
    init {
        require(laneCapacity >= 1) { "A lane takes at least one command." }
        require(maxBatch >= 1) { "A batch takes at least one command." }
        require(maxInFlight >= 1) { "A node takes at least one command in flight." }
        (decideTimeouts.values + decideTimeout).forEach(::checkDecideTimeout)
    }

    /** How long a decision of [type] may run: its own bound, else [decideTimeout]. */
    @InternalWowApi
    fun decideTimeoutOf(type: AggregateType): Duration = decideTimeouts[type] ?: decideTimeout

    /** The shortest bound of all, which the node's watch sweeps a tenth of; [Duration.INFINITE] when none is set. */
    @InternalWowApi
    val shortestDecideTimeout: Duration get() = (decideTimeouts.values + decideTimeout).min()

    /** This ExecutorOptions with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        laneCapacity: Int = this.laneCapacity,
        maxBatch: Int = this.maxBatch,
        maxInFlight: Int = this.maxInFlight,
        decideTimeout: Duration = this.decideTimeout,
        decideTimeouts: Map<AggregateType, Duration> = this.decideTimeouts,
    ): ExecutorOptions = ExecutorOptions(laneCapacity, maxBatch, maxInFlight, decideTimeout, decideTimeouts)

    override fun equals(other: Any?): Boolean =
        this === other || other is ExecutorOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ExecutorOptions(laneCapacity=$laneCapacity, maxBatch=$maxBatch, maxInFlight=$maxInFlight, " +
            "decideTimeout=$decideTimeout, decideTimeouts=$decideTimeouts)"

    private fun valueFields(): List<Any?> = listOf(laneCapacity, maxBatch, maxInFlight, decideTimeout, decideTimeouts)
}

/**
 * [decideTimeout], checked as a decision's bound: positive, or [Duration.INFINITE] for none. Each place that takes one
 * checks it so, under its own configuration key.
 */
@InternalWowApi
fun checkDecideTimeout(decideTimeout: Duration): Duration = decideTimeout.also {
    require(it.isPositive()) { "A decision is bounded by a positive time, or none; not $it." }
}
