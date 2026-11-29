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

package me.ahoo.wow.query.state

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.json.query.toRecord
import tools.jackson.databind.JsonNode

/**
 * Whether a caller sees one aggregate's state as the snapshot queries of its type show it: the state,
 * as the snapshot-shaped record a query reads, admitted by [QueryGateway.admitRecord] of the type's snapshot query
 * gateway, so the caller scope and the access policies hide from a state read by id, a version and a trace the rows
 * they hide from a query. A type without a snapshot query gateway has no policies to apply, and every state
 * of it is visible.
 *
 * What a state read returns is [admitted]: the state masked as the snapshot queries mask it (the 9.x
 * `PointReadAdmission`), for every caller alike, as a query masks every row whoever asks, but for the `DISPLAY` values
 * of a caller that reveals them ([QueryCaller.revealsDisplay]). [masked], a state of an aggregate's history, is masked
 * as the latest state is for the same caller.
 *
 * The record is read by id with every deletion state: a state read answers a deleted aggregate as any other.
 */
@InternalWowApi
object StateVisibility {
    /** Whether [caller] may see [state], whose tree may be masked in place ([admitted]). */
    suspend fun visible(gateway: QueryGateway?, caller: QueryCaller, state: Snapshot<JsonNode>): Boolean =
        gateway == null || admitted(gateway, caller, state) != null

    /**
     * The tree of [state] as [caller] may see it: masked as the snapshot queries of its type mask it, or
     * null when they hide it; its `DISPLAY` values raw for a caller that reveals them. With a [gateway], its admitted record's state, masked by the schema its queries are
     * masked by; without one, the tree masked by [masks], the masks the Manifest declares. The tree may be masked in
     * place.
     */
    suspend fun admitted(
        gateway: QueryGateway?,
        caller: QueryCaller,
        state: Snapshot<JsonNode>,
        masks: PayloadMasks = PayloadMasks.NONE,
    ): JsonNode? {
        val ref = state.ref
        gateway ?: return masks.state(ref.type, state.state, caller.revealsDisplay)
        val record = state.toRecord()
        return gateway.admitRecord(selection(ref.id), record, caller)?.get(SnapshotFields.STATE)
    }

    /**
     * The tree of [state] masked as the snapshot queries of its type mask it for [caller], no policy evaluated: with a
     * [gateway], by the schema its queries are masked by ([QueryGateway.maskRecord]), else by [masks]; its `DISPLAY`
     * values raw for a caller that reveals them, as [admitted] answers them.
     */
    suspend fun masked(
        gateway: QueryGateway?,
        caller: QueryCaller,
        state: Snapshot<JsonNode>,
        masks: PayloadMasks = PayloadMasks.NONE,
    ): JsonNode {
        gateway ?: return masks.state(state.ref.type, state.state, caller.revealsDisplay)
        return gateway.maskRecord(state.toRecord(), caller).get(SnapshotFields.STATE)
    }

    /** A point read by [id], of every deletion state. */
    private fun selection(id: String) = AndFilter(listOf(IdFilter(id), DeletionFilter(DeletionState.ALL)))
}
