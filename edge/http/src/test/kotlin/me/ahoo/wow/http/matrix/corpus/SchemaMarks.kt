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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Misplaces the marks of a completed Manifest, as a build that marked the wrong property would write it: what the
 * corpus must tell from the right one, or its silence says nothing.
 */
internal object SchemaMarks {
    /** The keyword of a write-only property. */
    const val WRITE_ONLY = "writeOnly"

    private const val SENSITIVE = "x-wow-sensitive"
    private const val MASK = "x-wow-mask"
    private const val DECOY = "decoy"

    /** How many places of the schema of [case]'s root class carry the mark of [leaf]. */
    fun countOf(case: AcceptedCase, leaf: Leaf): Int = Edit(case).placesOf(leaf).size

    /** The Manifest of [case] with the marks of [leaves] on the root's `decoy` and nowhere else. */
    fun move(case: AcceptedCase, leaves: List<Leaf>): Manifest = Edit(case).apply {
        val marks = leaves.map { strip(it) }
        decoys().forEach { decoy -> marks.forEach { decoy.setAll(it) } }
    }.manifest()

    /** The Manifest of [case] without any mark of [leaves]. */
    fun erase(case: AcceptedCase, leaves: List<Leaf>): Manifest =
        Edit(case).apply { leaves.forEach { strip(it) } }.manifest()

    private fun keywordsOf(leaf: Leaf): List<String> =
        if (leaf.protection == Protection.WRITE_ONLY) listOf(WRITE_ONLY) else listOf(SENSITIVE, MASK)

    /** A copy of the schemas of [case]'s Manifest, edited in place. */
    private class Edit(private val case: AcceptedCase) {
        private val defs: ObjectNode = WowJson.mapper.valueToTree(case.manifest.defs)

        fun manifest(): Manifest {
            @Suppress("UNCHECKED_CAST")
            val edited = WowJson.mapper.convertValue(defs, Map::class.java) as Map<String, Any?>
            return case.manifest.copyWith(defs = edited)
        }

        /** The schemas of the root's `decoy` (one for a command, two when state and event have separate defs). */
        fun decoys(): List<ObjectNode> = propertiesNamed(DECOY).also {
            check(it.isNotEmpty()) { "${case.case}: no schema declares $DECOY" }
        }

        /** Takes the marks of [leaf] off every place that carries them, and gives them. */
        fun strip(leaf: Leaf): ObjectNode {
            val places = placesOf(leaf)
            check(places.isNotEmpty()) { "${case.case}: no schema carries the mark of $leaf" }
            val keywords = keywordsOf(leaf)
            val marks = WowJson.mapper.createObjectNode()
            keywords.forEach { keyword -> marks.set(keyword, checkNotNull(places.first().get(keyword))) }
            places.forEach { it.remove(keywords) }
            return marks
        }

        /** The property of [leaf] and what describes its values, a value type's own definition too, where marked. */
        fun placesOf(leaf: Leaf): List<ObjectNode> {
            val keyword = keywordsOf(leaf).first()
            return distinct(propertiesNamed(leaf.wireName).flatMap { reached(it, throughProperties = false) })
                .filter { it.has(keyword) }
        }

        /** The schemas of the properties named [name] across every root payload of [case]. */
        private fun propertiesNamed(name: String): List<ObjectNode> = distinct(
            case.schemas.flatMap { schemaRef ->
                val root = WowJson.mapper.createObjectNode().put(REF, schemaRef)
                reached(root, throughProperties = true).mapNotNull { it.get(PROPERTIES)?.get(name) as? ObjectNode }
            },
        )

        /** [schema] and the schemas it leads to; those of its properties only [throughProperties]. */
        private fun reached(schema: ObjectNode, throughProperties: Boolean): Set<ObjectNode> {
            val found = Collections.newSetFromMap(IdentityHashMap<ObjectNode, Boolean>())
            val next = ArrayDeque(listOf(schema))
            while (next.isNotEmpty()) {
                val current = next.removeFirst()
                if (found.add(current)) next += below(current, throughProperties)
            }
            return found
        }

        private fun below(schema: ObjectNode, throughProperties: Boolean): List<ObjectNode> {
            val referred = schema.get(REF)?.let { defs.get(Manifest.schemaKey(it.stringValue())) }
            val combined = COMBINED.flatMap { valuesOf(schema.get(it)) }
            val properties = if (throughProperties) valuesOf(schema.get(PROPERTIES)) else emptyList()
            return (listOf(referred) + ELEMENTS.map { schema.get(it) } + combined + properties)
                .filterIsInstance<ObjectNode>()
        }

        private fun valuesOf(node: JsonNode?): List<JsonNode> = node?.values()?.toList().orEmpty()

        /** [schemas] each once: two that say the same are two places. */
        private fun distinct(schemas: List<ObjectNode>): List<ObjectNode> {
            val seen = Collections.newSetFromMap(IdentityHashMap<ObjectNode, Boolean>())
            return schemas.filter(seen::add)
        }

        private companion object {
            const val REF = "\$ref"
            const val PROPERTIES = "properties"
            val COMBINED = listOf("allOf", "anyOf", "oneOf")
            val ELEMENTS = listOf("items", "additionalProperties")
        }
    }
}
