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

import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryValueSchema
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * The walk of a masked read that answers only what its schema declares: it removes, in place, each property of a
 * closed object ([QueryValueSchema.declaredNames]) that its schema does not declare, such as one a newer node's state
 * holds and this node's schema does not know, which could be sensitive in that newer version. An open object, a
 * typed map's or a free one, keeps every property, its values walked where they can hold a closed object; a value of
 * unknown shape is left alone. A value of a union is walked by its alternatives together: an object keeps every name
 * one of them declares, and every property when one of them is open.
 *
 * Whether it prunes or not ([prunes]), it removes each property its schema marks write-only
 * ([QueryValueSchema.removedNames]) by its name, in a closed object or an open one, never an entry of a map beside it
 * (#7711): never answered nor published, whatever a stored payload holds. A writer's mask removes those alone.
 *
 * Compiled once per schema ([of]): it descends only into what the schema says can hold a closed object, so a value
 * with nothing undeclared is answered as the same nodes, nothing copied for it.
 */
internal class DeclaredOnly private constructor(private val root: Shape, private val prunes: Boolean) {
    /**
     * [node] with every property its schema marks write-only removed, and, when it [prunes], every one its schema does
     * not declare: in place, the same node.
     */
    fun prune(node: JsonNode): JsonNode {
        root.prune(node, prunes)
        return node
    }

    /** What a value's schema says of the closed objects it may hold: as an object ([members]), as an array ([items]). */
    private class Shape(
        val members: Members?,
        val items: Shape?,
        /** Whether the schema admits an object here, and an array: an alternative that walks nothing counts too. */
        val admitsObject: Boolean = members != null,
        val admitsArray: Boolean = items != null,
    ) {
        /** Whether a value of this shape may hold a closed object, so a walk descends into it. */
        val walks: Boolean = members?.walks == true || items != null

        /** Whether a value of this shape may hold a write-only property, so a walk that only removes descends. */
        val removes: Boolean = members?.removes == true || items?.removes == true

        fun prune(node: JsonNode, prunes: Boolean) {
            when (node) {
                is ObjectNode -> when {
                    members != null -> members.prune(node, prunes)
                    !admitsObject && !node.isEmpty -> undeclared(items)
                }
                is ArrayNode -> when {
                    items != null -> node.forEach { items.prune(it, prunes) }
                    !admitsArray && !node.isEmpty -> undeclared(members)
                }
                else -> Unit
            }
        }

        /**
         * A stored container, not empty, of a kind no alternative of the schema admits, where the schema removes a name
         * at or below [other]: the read fails, as a masked path's does ([SchemaMasker]), since a write-only value may
         * be in it (#7711).
         */
        private fun undeclared(other: Any?) {
            val removes = (other as? Shape)?.removes ?: (other as? Members)?.removes
            if (removes == true) throw QueryExecutionException("Masked response has an undeclared container shape.")
        }

        /** This shape and [other]'s together, the shape of a value of either: a union's. */
        fun merge(other: Shape): Shape = Shape(
            members = merge(members, other.members, Members::merge),
            items = merge(items, other.items, Shape::merge),
            admitsObject = admitsObject || other.admitsObject,
            admitsArray = admitsArray || other.admitsArray,
        )
    }

    /**
     * What an object holds: [declared], every name it may hold when it is closed (null when it is open); the shapes
     * of its named [properties] that walk; and of its other properties' values ([values]), named or not in [named].
     */
    private class Members(
        val declared: Set<String>?,
        val properties: Map<String, Shape>,
        val named: Set<String>,
        val values: Shape?,
        val removed: Set<String>,
    ) {
        val walks: Boolean = declared != null || properties.isNotEmpty() || values != null || removed.isNotEmpty()

        val removes: Boolean =
            removed.isNotEmpty() || properties.values.any { it.removes } || values?.removes == true

        fun prune(node: ObjectNode, prunes: Boolean) {
            removed.forEach(node::remove)
            if (prunes) {
                declared?.let { names ->
                    if (node.propertyNames().any { it !in names }) node.retain(names)
                }
            }
            if (properties.size <= node.size()) {
                properties.forEach { (name, shape) -> node.get(name)?.let { shape.prune(it, prunes) } }
            } else {
                node.forEachEntry { name, child -> properties[name]?.prune(child, prunes) }
            }
            values?.let { shape ->
                node.forEachEntry { name, child -> if (name !in named) shape.prune(child, prunes) }
            }
        }

        fun merge(other: Members): Members = Members(
            declared = if (declared != null && other.declared != null) declared + other.declared else null,
            properties = (properties.keys + other.properties.keys).associateWith { name ->
                checkNotNull(merge(properties[name], other.properties[name], Shape::merge))
            },
            named = named + other.named,
            values = merge(values, other.values, Shape::merge),
            removed = removed + other.removed,
        )
    }

    companion object {
        /**
         * The walk of values of [schema] that [prunes] or only removes their write-only properties, or `null` when no
         * value of it can hold what it removes.
         */
        fun of(schema: QueryValueSchema, prunes: Boolean = true): DeclaredOnly? = shapeOf(schema)
            ?.takeIf { if (prunes) it.walks else it.removes }
            ?.let { DeclaredOnly(it, prunes) }

        /** A value that may be an object of any property, unknown or free: one that leaves an object open. */
        private val OPEN = Shape(Members(null, emptyMap(), emptySet(), null, emptySet()), null, true, true)

        /** Whether [schema] admits a value of [kind], an alternative of a union or a value of no known kind. */
        private fun QueryValueSchema.admits(kind: QueryValueKind): Boolean = when (this.kind) {
            kind, QueryValueKind.UNKNOWN -> true
            QueryValueKind.UNION -> alternatives.any { it.admits(kind) }
            else -> false
        }

        private fun shapeOf(schema: QueryValueSchema): Shape? = when (schema.kind) {
            QueryValueKind.OBJECT -> Shape(
                members = Members(
                    declared = schema.declaredNames,
                    properties = schema.properties.mapNotNull { (name, value) ->
                        shapeOf(value)?.takeIf { it.walks }?.let { name to it }
                    }.toMap(),
                    named = schema.properties.keys,
                    values = schema.additionalProperties?.let(::shapeOf)?.takeIf { it.walks },
                    removed = schema.removedNames,
                ),
                items = null,
            )
            QueryValueKind.ARRAY -> schema.items?.let(::shapeOf)?.takeIf { it.walks }?.let { Shape(null, it) }
            QueryValueKind.UNION -> schema.alternatives.mapNotNull(::shapeOf).reduceOrNull(Shape::merge)?.let {
                Shape(it.members, it.items, schema.admits(QueryValueKind.OBJECT), schema.admits(QueryValueKind.ARRAY))
            }
            QueryValueKind.UNKNOWN -> OPEN
            QueryValueKind.SCALAR, QueryValueKind.NULL -> null
        }

        private fun <T> merge(left: T?, right: T?, both: (T, T) -> T): T? =
            if (left == null || right == null) left ?: right else both(left, right)
    }
}
