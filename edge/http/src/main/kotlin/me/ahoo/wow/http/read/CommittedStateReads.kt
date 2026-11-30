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
 * version from ([ReadFacade.reached]), and the aggregate at its log's head a read of its history is admitted on
 * ([ReadFacade.current]): the public port's state reads and the node's in-process `QueryApi` read through this one
 * bridge, so each entry answers them alike. A catch-up longer than the state reads replay is the request asking too
 * much on its [parameter], `minVersion` by default ([InvalidStateReadException], `replay-too-long`); the latest
 * state, which the in-process `QueryApi` also reads without a minimum version, is read as [StateReads.latest] reads it.
 */
@InternalWowApi
class CommittedStateReads(
    private val parameter: String = WowPaths.MIN_VERSION,
    private val reads: () -> StateReads,
) : CommittedStates {
    override suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>? = reads().latest(ref)

    override suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? =
        bounded { reads().latest(ref, minVersion) }

    override suspend fun caughtUp(ref: AggregateRef): Snapshot<JsonNode>? = bounded { reads().caughtUp(ref) }

    /** [read]'s state; a replay past the state reads' bound is the request's [parameter] asking too much. */
    private inline fun bounded(read: () -> Snapshot<JsonNode>?): Snapshot<JsonNode>? = try {
        read()
    } catch (tooLong: StateReplayLimitException) {
        throw InvalidStateReadException(
            "Catching the state up with its log replays more than ${tooLong.limit} commits of it: a state read " +
                "replays at most ${tooLong.limit}.",
            QueryErrorCodes.REPLAY_TOO_LONG,
            parameter,
        )
    }
}
