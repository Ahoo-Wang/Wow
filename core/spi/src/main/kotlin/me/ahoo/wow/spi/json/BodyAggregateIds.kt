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

package me.ahoo.wow.spi.json

import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.databind.JsonNode

/**
 * The id of the aggregate a command acts on, by the property a contract names (`idProperty`, the command class's
 * `@AggregateId`): read from a JSON body ([of]), as a reader that has no class of the command reads it, or from a
 * command object ([ofCommand]), stored or computed, as a node that sends the command reads it.
 */
@InternalWowApi
object BodyAggregateIds {
    /**
     * The id [body] holds in [property]: null when it leaves it out or holds null there; an
     * [IllegalArgumentException] when it holds anything but a string.
     */
    fun of(body: JsonNode, property: String): String? {
        val value = body.get(property) ?: return null
        if (value.isNull) {
            return null
        }
        require(value.isString) { "The body's $property, the id of its aggregate, is no string: $value." }
        return value.asString()
    }

    /**
     * The id [command] holds in [property], stored, write-only or computed: as the body a node writes holds it
     * ([CommandBodyJson], which carries a write-only value), and, where that holds none, as Wow's JSON writes the
     * command ([WowJson]), which holds a computed one. Null when it holds none; an [IllegalArgumentException] when it
     * holds anything but a string. A computed id is no part of the body a node writes, which holds what the command's
     * class reads: the command's ref carries it, and a node that sends the command reads it here. A write-only id is,
     * and every node reads it from the body: the same command names the same aggregate on its own node and through a
     * peer.
     */
    fun ofCommand(command: Any, property: String): String? =
        of(CommandBodyJson.tree(command), property) ?: of(WowJson.mapper.valueToTree(command), property)
}
