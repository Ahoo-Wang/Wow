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

package me.ahoo.wow.cocache

import me.ahoo.cocache.api.Codec
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper

/**
 * A state view [viewType] as its JSON: Wow's JSON, read as a reader of another context's state reads it.
 *
 * ## Cross-minor evolution contract (WR-16)
 * - Additive properties the owner adds later are ignored (`FAIL_ON_UNKNOWN_PROPERTIES` is disabled) and are never
 *   stripped from the shared cache because the shared cache stores raw masked JSON ([RawStateCodec]).
 * - Framework open enumerations ([me.ahoo.wow.spi.json.WowEnums]) map unknown wire names to `UNKNOWN`, and domain
 *   enumerations annotated with `@JsonEnumDefaultValue` fall back to their default constant
 *   ([EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE]).
 * - Domain enumerations without `@JsonEnumDefaultValue` and polymorphic `@JsonSubTypes` hierarchies cannot decode
 *   unknown constants or subtypes on an older minor: adding a new constant or subtype requires upgrading readers
 *   before the owner writes it (or declaring a default fallback).
 *
 * ## Shared cache format contract (WR-17)
 * - The shared cache `wow.<context>.<aggregate>` is permanently bound to Format 1: percent-escaped `<tenantId>/<id>`
 *   keys ([StateViewCaches.textOf]) and raw masked UTF-8 `WowJson` state JSON values under CoCache 8.x's versioned
 *   protocol. Any future incompatible value encoding (compression, binary framing, envelope) or incompatible CoCache
 *   major must switch to a new cache namespace (for example `wow.v2.<context>.<aggregate>`) rather than sharing
 *   `wow.<context>.<aggregate>`.
 */
internal class StateViewCodec<V : Any>(private val viewType: Class<V>) : Codec<V> {
    override fun encode(value: V): ByteArray = MAPPER.writeValueAsBytes(value)

    override fun decode(bytes: ByteArray): V = MAPPER.readValue(bytes, viewType)

    /** The view of [state], a state's JSON as the owner publishes it. */
    fun viewOf(state: JsonNode): V = MAPPER.treeToValue(state, viewType)

    /** The JSON tree of [value], as written into the shared cache. */
    fun treeOf(value: V): JsonNode = MAPPER.valueToTree(value)

    override fun toString(): String = "StateViewCodec(${viewType.name})"

    private companion object {
        val MAPPER: JsonMapper = WowJson.readerBuilder()
            .enable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
            .build()
    }
}

/**
 * The wire codec of the shared `wow.<context>.<aggregate>` cache: raw masked UTF-8 `WowJson` state JSON.
 *
 * Keeping the JSON tree intact in the shared cache (and projecting locally to `<State>View` in [StateViewCodec] on
 * read) guarantees that an older minor neither truncates additive fields written by a newer owner nor causes CoCache
 * to treat a view-incompatible newer constant or subtype as a corrupt entry that repeatedly hammers the owner.
 */
internal object RawStateCodec : Codec<JsonNode> {
    override fun encode(value: JsonNode): ByteArray = WowJson.mapper.writeValueAsBytes(value)

    override fun decode(bytes: ByteArray): JsonNode {
        val node = WowJson.mapper.readTree(bytes)
        require(node != null && !node.isMissingNode && !node.isNull) {
            "The cached state view payload is empty or null."
        }
        return node
    }

    override fun toString(): String = "RawStateCodec"
}
