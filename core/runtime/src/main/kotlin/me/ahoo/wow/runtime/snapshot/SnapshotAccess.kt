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

package me.ahoo.wow.runtime.snapshot

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.EventStreamRecord

/**
 * The declared access attributes of a snapshot of this model whose state is the one after [stream], computed without
 * the fields [leftOut] of its events: those [derived] gives of a whole state, and never those of a partial one, from
 * which a node that knows the fields may derive others. A partial state's snapshot keeps the attributes [stream] holds
 * when they are this model's, and has none otherwise: a query policy that asks for one then admits nobody to it, until
 * a node that computes the whole state writes the snapshot again.
 */
@InternalWowApi
inline fun AggregateModel<*>.snapshotAccess(
    stream: EventStreamRecord,
    leftOut: Set<String>,
    derived: () -> Map<String, Any?>,
): Map<String, Any?> {
    if (leftOut.isEmpty() || accessAttributes.isEmpty()) {
        return derived()
    }
    val held = stream.access?.takeIf { AccessValues.hasDeclaredNames(it, accessNames) } ?: return emptyMap()
    return AccessValues.declared(held)
}
