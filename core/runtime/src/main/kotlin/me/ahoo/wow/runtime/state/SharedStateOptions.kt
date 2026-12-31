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

package me.ahoo.wow.runtime.state

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.FirstCommit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The state of an aggregate after its stream [version]: its [state] as the kernel's codec
 * serialized it, the [scope] of the stream, whether it is [deleted] and its [schedules],
 * as the kernel committed them.
 * A view is serialized once and decoded afresh by each reader, so no reader sees another's changes nor the live
 * instance. This is the runtime's form, the text a snapshot stores; what a sink publishes is the `:spi`
 * [me.ahoo.wow.spi.state.PublishedState], a JSON tree with its schema's fingerprint, which
 * [me.ahoo.wow.runtime.sink.SinkSubscription] maps this one to.
 */
@InternalWowApi
class SerializedState(
    val version: Int,
    val state: String,
    val scope: Scope = Scope.NONE,
    val deleted: Boolean = false,
    val schedules: Map<String, ScheduleRule> = emptyMap(),
    /** What the aggregate's first stream recorded, when the kernel knew it. */
    val first: FirstCommit? = null,
    /** The fields of its events [state] was computed without ([me.ahoo.wow.kernel.CachedState.leftOut]). */
    val leftOut: Set<String> = emptySet(),
) {
    init {
        require(version >= 1) { "A committed state has a version from 1." }
    }

    override fun toString(): String = "SerializedState(version=$version)"
}

/**
 * The bounds of a context's [SharedStates]: at most [capacity] views, holding at most [maxBytes] of serialized state
 * (a few aggregates with states of hundreds of kilobytes would otherwise take gigabytes within the
 * count), none older than [ttl]. The host configures them (`wow.shared-states.*`).
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
@InternalWowApi
@Poko
class SharedStateOptions @InternalWowApi constructor(
    val capacity: Int = DEFAULT_CAPACITY,
    val ttl: Duration = DEFAULT_TTL,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        require(capacity >= 1) { "The shared states hold at least one view." }
        require(ttl.isPositive()) { "A shared state is kept for a positive time." }
        require(maxBytes >= 1) { "The shared states hold at least one byte." }
    }

    @InternalWowApi
    companion object {
        const val DEFAULT_CAPACITY: Int = 65_536
        val DEFAULT_TTL: Duration = 1.minutes

        /** 64 MiB of serialized state per context, strictly bounding memory across up to [DEFAULT_CAPACITY] views. */
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024 * 1024
    }
}
