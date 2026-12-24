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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition

/** How the kernel finished a command; the runtime reads it, an application never does. */
@InternalWowApi
sealed interface CommandOutcome {
    /**
     * The command's events are committed as [stream] at [position]; [state] is the state after them. [results] are
     * what its decide function put for the caller ([me.ahoo.wow.api.decide.DecideScope.putResult]); they are not
     * kept, so a duplicate of the command is answered without them. [deleted] and [schedules] are the metadata the kernel
     * keeps beside the state after the stream ([CachedState]); its scope is the [stream]'s.
     *
     * A command rejected with events commits them too: [rejection] is then its rejection, which the caller is
     * answered with at the version [stream] reached, and [results] are empty.
     */
    @InternalWowApi
    data class Committed(
        val stream: EventStreamRecord,
        val position: LogPosition,
        val state: Any,
        val results: Map<String, Any> = emptyMap(),
        val deleted: Boolean = false,
        val schedules: Map<String, ScheduleRule> = emptyMap(),
        /** What the aggregate's first stream recorded, when the kernel knows it. */
        val first: FirstCommit? = null,
        /** The rejection whose events [stream] commits; null for a commit of the command's events. */
        val rejection: Rejection? = null,
        /** The fields of its events [state] was computed without ([CachedState.leftOut]). */
        val leftOut: Set<String> = emptySet(),
    ) : CommandOutcome {
        // The state named by its class and the results by their keys: their values are the domain's data.
        override fun toString(): String =
            "Committed(stream=$stream, position=$position, state=${state.javaClass.name}, results=${results.keys}, " +
                "deleted=$deleted, schedules=$schedules, first=$first, rejection=$rejection)"
    }

    /** The same command was already committed as [stream]: it was not decided again. */
    @InternalWowApi
    data class AlreadyCommitted(val stream: EventStreamRecord) : CommandOutcome

    /** The command was accepted and changed nothing; the aggregate stays at [version]. */
    @InternalWowApi
    data class Unchanged(val version: Int) : CommandOutcome

    /**
     * The command was refused and nothing was written: [version] is the aggregate's version the decision saw, null
     * for a creation, whose aggregate does not exist, or a refusal before any decision. [duplicate]: a retry of a
     * command whose rejection was committed with its events, answered with that rejection and the version they
     * reached; [ref] is then the aggregate that rejection was committed on, which is another than the retry's when its
     * transformer, or admission for a creation without an id, chose another. [droppedEvents]: the events a creation's rejection carried, which were dropped, since its aggregate
     * does not exist; 0 otherwise. The node warns about them, and the test DSL fails the command's specification.
     */
    @InternalWowApi
    data class Rejected(
        val rejection: Rejection,
        val version: Int? = null,
        val duplicate: Boolean = false,
        val droppedEvents: Int = 0,
        val ref: AggregateRef? = null,
    ) : CommandOutcome

    /** Concurrent writers kept winning the version slot for [attempts] attempts. */
    @InternalWowApi
    data class Contended(val attempts: Int) : CommandOutcome

    /**
     * Whether the command committed could not be established, or its request did commit and whether its caller may be
     * told so could not be decided ([cause] says what failed): never "it committed nothing".
     */
    @InternalWowApi
    data class Unknown(val cause: Throwable) : CommandOutcome
}
