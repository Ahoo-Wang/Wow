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
import me.ahoo.wow.query.state.IncompleteHistoryException
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.runtime.state.StateHistoryIncompleteException
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.state.StateReplayLimitException
import tools.jackson.databind.JsonNode

/**
 * The node's state reads, which [reads] gives when asked, as the [CommittedStates] the read facade reads a minimum
 * version from ([ReadFacade.reached]) and the aggregate at its log's head from ([ReadFacade.current]). The public and
 * internal ports' state reads read through it, and so does the node's in-process `QueryApi`, which reads the latest
 * state and a minimum version (it has no read of the history), so each entry answers them alike. A catch-up longer
 * than the state reads replay is [tooLong] of the bound ([InvalidStateReadException], `replay-too-long`): by default,
 * the request's `minVersion` asking too much. A latest-state read past the bound is [latestTooLong] when given (no
 * parameter by default, so an in-process read fails with the same `InvalidStateReadException` as the HTTP route,
 * #7647), or left for the caller's replay handler when null.
 */
@InternalWowApi
class CommittedStateReads(
    private val tooLong: (limit: Int) -> InvalidStateReadException = { replayTooLong(it, WowPaths.MIN_VERSION) },
    private val latestTooLong: ((limit: Int) -> InvalidStateReadException)? = { replayTooLong(it) },
    private val reads: () -> StateReads,
) : CommittedStates {
    override suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>? =
        latestTooLong?.let { bounded(it) { reads().latest(ref) } }
            ?: try {
                reads().latest(ref)
            } catch (broken: StateHistoryIncompleteException) {
                throw historyIncomplete(broken)
            }

    override suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? =
        bounded(tooLong) { reads().latest(ref, minVersion) }

    override suspend fun caughtUp(ref: AggregateRef): CommittedStates.CatchUp =
        when (val result = bounded(tooLong) { reads().caughtUp(ref) }) {
            StateReads.CatchUp.NoSnapshot -> CommittedStates.CatchUp.NoSnapshot
            StateReads.CatchUp.Missing -> CommittedStates.CatchUp.Missing
            is StateReads.CatchUp.Head -> CommittedStates.CatchUp.Head(result.state)
        }

    /**
     * [read]'s result; a replay past the state reads' bound is [onTooLong] of that bound, and an incomplete history is
     * [historyIncomplete].
     */
    private inline fun <T> bounded(
        onTooLong: (limit: Int) -> InvalidStateReadException,
        read: () -> T,
    ): T = try {
        read()
    } catch (replay: StateReplayLimitException) {
        throw onTooLong(replay.limit)
    } catch (broken: StateHistoryIncompleteException) {
        throw historyIncomplete(broken)
    }

    internal companion object {
        /** The one refusal of a state read whose replay is longer than [limit], naming [parameter] (empty for none). */
        fun replayTooLong(limit: Int, parameter: String = ""): InvalidStateReadException =
            InvalidStateReadException(
                "The state asked for is more than $limit commits from the aggregate's snapshot, or from its " +
                    "first version: a state read replays at most $limit.",
                QueryErrorCodes.REPLAY_TOO_LONG,
                parameter,
            )

        /** The one failure of a state read whose log lost a version or holds one twice. */
        fun historyIncomplete(failure: StateHistoryIncompleteException): IncompleteHistoryException =
            IncompleteHistoryException(checkNotNull(failure.message), failure)
    }
}
