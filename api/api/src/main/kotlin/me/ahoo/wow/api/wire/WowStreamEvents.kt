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

package me.ahoo.wow.api.wire

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The server-sent event names, `end` event data members, and end reasons of Wow's event streams (command streams and
 * resumable list query streams): the single source of truth shared by the edge, the HTTP client, and OpenAPI, and
 * locked against `@ahoo-wang/wow-client` via `wire-names.json`.
 */
@InternalWowApi
object WowStreamEvents {
    /** The event of each record of a streamed query list. */
    const val ROW: String = "row"

    /** The event that ends an event stream (command or resumable query list). */
    const val END: String = "end"

    /** The event that ends a streamed query list that failed: the problem. */
    const val ERROR: String = "error"

    /** The `end` event data member naming why the stream ended. */
    const val REASON: String = "reason"

    /** The `end` event data member saying whether resuming with `Last-Event-ID` continues where it ended. */
    const val RESUMABLE: String = "resumable"

    /** The stream read every record or reached its final command stage: not resumable. */
    const val COMPLETE: String = "complete"

    /** The stream ran for its hold time: resume it with `Last-Event-ID`. */
    const val HOLD_EXPIRED: String = "hold-expired"

    /** The stream's store had no query permit for its next chunk in time: resume it later. */
    const val PERMIT_RECLAIMED: String = "permit-reclaimed"

    /** The node is stopping: resume the stream on another node. */
    const val NODE_STOPPING: String = "node-stopping"

    /** Why a resumable stream ended: every reason except [COMPLETE] is resumable. */
    val END_REASONS: List<String> = listOf(COMPLETE, HOLD_EXPIRED, PERMIT_RECLAIMED, NODE_STOPPING)
}
