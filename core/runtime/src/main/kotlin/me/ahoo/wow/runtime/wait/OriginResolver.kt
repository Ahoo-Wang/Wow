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

package me.ahoo.wow.runtime.wait

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.wait.Origin

/**
 * Resolves the internal address (`host:port`) of a wait's [Origin] (`service`, `node`) on the reader's side, so wait
 * signals reach that node directly over the internal port without carrying internal addresses on stored log rows or
 * published records (#7856).
 *
 * Implementations resolve nodes of this service from its lease memberships and nodes of another service through peer
 * discovery (direct instance metadata where available, else a seed's internal membership directory). Returning `null`
 * means the origin is unknown or gone, and the caller drops the signal cleanly without stalling.
 */
@InternalWowApi
fun interface OriginResolver {
    /**
     * The internal address (`host:port`) of [origin], or null when the node is unknown or gone.
     *
     * Must return only a valid host and port ([me.ahoo.wow.runtime.cluster.NodeAddress.isAddress]) or null.
     */
    suspend fun resolve(origin: Origin): String?

    /**
     * Notes that [origin] could not be reached at [address], so a cached entry may be invalidated and refreshed on the
     * next lookup (for instance, a node restarted on a new address or gone).
     */
    fun unreachable(origin: Origin, address: String) = Unit

    @InternalWowApi
    companion object {
        /** Resolves nothing: a single-node setup or a sender with no discovery. */
        val NONE: OriginResolver = OriginResolver { null }
    }
}
