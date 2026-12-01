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

package me.ahoo.wow.query.mask

import me.ahoo.wow.manifest.WriteOnlySchemas
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Removes, in place, the properties a payload's schema marks `writeOnly` ([WriteOnlySchemas.removal]), at any depth:
 * what a writer's mask does before it masks, since nothing publishes a write-only value (#7711). It removes nothing
 * else: what Wow publishes is masked, not trimmed. A read leaves the same names out as the closed objects it trims.
 */
internal class WriteOnlyRemover(private val removal: WriteOnlySchemas.Removal) {
    /** [node] with its write-only properties removed, in place: the same node. */
    fun remove(node: JsonNode): JsonNode {
        remove(node, removal)
        return node
    }

    private fun remove(node: JsonNode, removal: WriteOnlySchemas.Removal) {
        when (node) {
            is ObjectNode -> {
                removal.names.forEach { node.remove(it) }
                removal.properties.forEach { (name, below) -> node.get(name)?.let { remove(it, below) } }
                removal.values?.let { values ->
                    node.forEachEntry { name, child -> if (name !in removal.properties) remove(child, values) }
                }
            }
            is ArrayNode -> removal.items?.let { items -> node.forEach { remove(it, items) } }
            else -> Unit
        }
    }
}
