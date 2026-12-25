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

package me.ahoo.wow.ops.server.topology

import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.route.RouteCall

/** Stable failure codes exposed by [TopologyRead.failure] without leaking raw exception details or URLs. */
object TopologyReadFailure {
    /** The peer could not be reached, timed out, or answered with a transient error. */
    const val UNREACHABLE: String = "unreachable"

    /** The peer refused the Manifest request with a non-retryable client error. */
    const val REFUSED: String = "refused"

    /** The peer answered with a malformed or unreadable Manifest payload. */
    const val INVALID: String = "invalid"

    /** The peer answered with a Manifest that does not declare the listed context. */
    const val NOT_SERVED: String = "not-served"

    /** Recording the mapped topology on the ops context failed. */
    const val NOT_RECORDED: String = "not-recorded"
}

/**
 * In-memory freshness of one bounded context's Manifest read on this ops node.
 *
 * [lastReadAt] is the epoch millisecond when this node last read the context's Manifest and recorded it cleanly, or
 * `null` before the first good read since this node started. [failure] names the latest failure code from
 * [TopologyReadFailure], or `null` when the latest attempt succeeded.
 */
data class TopologyRead(
    val context: String,
    val lastReadAt: Long?,
    val failure: String?,
)

/** Per-context Manifest read freshness on this ops node, ordered by context name. */
data class TopologyReads(val contexts: List<TopologyRead>)

/**
 * Exposes this ops node's in-memory Manifest read freshness on `GET /ops/topology-reads`.
 *
 * Nothing is stored: after a restart [TopologyRead.lastReadAt] is unknown (`null`) until the first good read, and two
 * ops replicas may report different times.
 */
class TopologyReadsRoute(private val reads: () -> TopologyReads) {
    /** Returns when each configured context was last read well on this ops node, and any active failure code. */
    @Suppress("UnusedParameter")
    @ServiceRoute(method = RouteMethod.GET, path = "topology-reads")
    suspend fun topologyReads(call: RouteCall): TopologyReads = reads()
}
