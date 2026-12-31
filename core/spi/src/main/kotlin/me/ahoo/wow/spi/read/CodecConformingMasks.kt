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

package me.ahoo.wow.spi.read

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.databind.json.JsonMapper

/**
 * Optional internal capability of a [StateMasks] implementation that can prove statically from a Manifest schema and
 * Jackson's [JsonMapper] serializer graph that a writer's mask changes nothing of any JSON serialized in-process from a
 * specific JVM class: no active `@Sensitive` mask, no `@WriteOnly` removal, and every property name and JSON kind the
 * mapper can emit for that class is admitted by the schema (#7827).
 *
 * Kept internal to Wow (`@InternalWowApi`) so the public `@WowSpi` [StateMasks] ABI stays unchanged while
 * `SinkSubscription` can bypass redundant `readTree` + `DeclaredOnly` walks on proven live codec output without
 * trusting replayed, imported, cross-version or unverified JSON.
 */
@InternalWowApi
interface CodecConformingMasks {
    /**
     * Whether [StateMasks.stateMaskOf] for [type] and [revealsDisplay] is guaranteed to return `null` (unchanged) for
     * every JSON payload serialized by [mapper] from an instance of [stateType].
     */
    fun stateConforms(
        type: AggregateType,
        revealsDisplay: Boolean,
        stateType: Class<*>,
        mapper: JsonMapper,
    ): Boolean

    /**
     * Whether [StateMasks.eventMaskOf] for [type], [event] and [revealsDisplay] is guaranteed to return `null`
     * (unchanged) for every JSON payload serialized by [mapper] from an instance of [eventType].
     */
    fun eventConforms(
        type: AggregateType,
        event: String,
        revealsDisplay: Boolean,
        eventType: Class<*>,
        mapper: JsonMapper,
    ): Boolean
}
