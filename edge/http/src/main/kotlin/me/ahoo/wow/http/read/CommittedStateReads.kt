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

package me.ahoo.wow.http.read

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.http.WowPaths
import me.ahoo.wow.query.engine.CommittedStates
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.state.StateReplayLimitException
import tools.jackson.databind.JsonNode

/**
 * The node's state reads, which [reads] gives when asked, as the [CommittedStates] the read facade reads a minimum
 * version from ([ReadFacade.reached]) and the aggregate at its log's head from ([ReadFacade.current]). The public and
 * internal ports' state reads read through it, and so does the node's in-process `QueryApi`, which reads the latest
 * state and a minimum version (it has no read of the history), so each entry answers them alike. A catch-up longer
 * than the state reads replay is [tooLong] of the bound ([InvalidStateReadException], `replay-too-long`): by default,
 * the request's `minVersion` asking too much ([minVersionTooLong]). The latest state is read as [StateReads.latest]
 * reads it.
 */
@InternalWowApi
class CommittedStateReads(
    private val tooLong: (limit: Int) -> InvalidStateReadException = ::minVersionTooLong,
    private val reads: () -> StateReads,
) : CommittedStates {
    override suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>? = reads().latest(ref)

    override suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? =
        bounded { reads().latest(ref, minVersion) }

    override suspend fun caughtUp(ref: AggregateRef): Snapshot<JsonNode>? = bounded { reads().caughtUp(ref) }

    /** [read]'s state; a replay past the state reads' bound is [tooLong] of that bound. */
    private inline fun bounded(read: () -> Snapshot<JsonNode>?): Snapshot<JsonNode>? = try {
        read()
    } catch (replay: StateReplayLimitException) {
        throw tooLong(replay.limit)
    }

    private companion object {
        /**
         * A catch-up to the version a read asks for that is longer than [limit]: the request's `minVersion` asking too
         * much.
         */
        fun minVersionTooLong(limit: Int) = InvalidStateReadException(
            "Catching the state up to the version asked for replays more than $limit commits of its log: a state " +
                "read replays at most $limit.",
            QueryErrorCodes.REPLAY_TOO_LONG,
            WowPaths.MIN_VERSION,
        )
    }
}
