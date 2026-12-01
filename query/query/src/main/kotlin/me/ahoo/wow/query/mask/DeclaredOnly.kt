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
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QuerySchemaConflictException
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
 * **A removal below a union is undecided** ([decides]): where the reader reads two or more alternatives that are not
 * null, a stored value does not say which it is, so no removal of a name below them is decided, and its schema is
 * refused when it is read ([requireDecided]), never answered first; a scheduled command of one is answered null. The
 * one union this walk takes with a removal below it is the events model's, whose variants are its aggregate's events
 * ([QueryValueSchema.variant]): each event's body is masked by its own event's schema
 * ([me.ahoo.wow.query.mask.PayloadMasks.event]), and this walk removes a name any variant removes, failing closed.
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
    private class Shape(val members: Members?, val items: Shape?) {
        /** Whether a value of this shape may hold a closed object, so a walk descends into it. */
        val walks: Boolean = members?.walks == true || items != null

        /** Whether a value of this shape may hold a write-only property, so a walk that only removes descends. */
        val removes: Boolean = members?.removes == true || items?.removes == true

        fun prune(node: JsonNode, prunes: Boolean) {
            when (node) {
                is ObjectNode -> when {
                    members != null -> members.prune(node, prunes)
                    !node.isEmpty -> undeclared(items)
                }
                is ArrayNode -> when {
                    items != null -> node.forEach { items.prune(it, prunes) }
                    !node.isEmpty -> undeclared(members)
                }
                else -> Unit
            }
        }

        /**
         * A stored container, not empty, of another kind than an object or an array position's, where the schema
         * removes a name at or below [other]: the read fails, as a masked path's does ([SchemaMasker]), since a
         * write-only value may be in it (#7711). No removal lies below a union, so a position is one kind.
         */
        private fun undeclared(other: Any?) {
            val removes = (other as? Shape)?.removes ?: (other as? Members)?.removes
            if (removes == true) throw QueryExecutionException("Masked response has an undeclared container shape.")
        }

        /** This shape and [other]'s together, the shape of a value of either: a union's. */
        fun merge(other: Shape): Shape = Shape(
            members = merge(members, other.members, Members::merge),
            items = merge(items, other.items, Shape::merge),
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
            // Only the events model's variants meet with a removal ([shapeOf] refuses any other union above one): a name
            // any of them removes is removed, failing closed.
            removed = removed + other.removed,
        )
    }

    companion object {
        /**
         * The walk of values of [schema] that [prunes] or only removes their write-only properties, or `null` when no
         * value of it can hold what it removes.
         */
        fun of(schema: QueryValueSchema, prunes: Boolean = true): DeclaredOnly? = shapeOf(schema, "")
            ?.takeIf { if (prunes) it.walks else it.removes }
            ?.let { DeclaredOnly(it, prunes) }

        /** Whether every removal of [schema] is decided: none lies below a union (see the class). */
        fun decides(schema: QueryValueSchema): Boolean = try {
            shapeOf(schema, "")
            true
        } catch (_: QuerySchemaConflictException) {
            false
        }

        /** Fails, naming the path and the name, where a removal of [schema] lies below a union (see the class). */
        fun requireDecided(schema: QueryValueSchema) {
            shapeOf(schema, "")
        }

        /** A value that may be an object of any property, unknown or free: one that leaves an object open. */
        private val OPEN = Shape(Members(null, emptyMap(), emptySet(), null, emptySet()), null)

        /** The shape of [schema], at [path] of its model (`state.card`), refusing a removal below a union there. */
        private fun shapeOf(schema: QueryValueSchema, path: String): Shape? = when (schema.kind) {
            QueryValueKind.OBJECT -> Shape(
                members = Members(
                    declared = schema.declaredNames,
                    properties = schema.properties.mapNotNull { (name, value) ->
                        shapeOf(value, if (path.isEmpty()) name else "$path.$name")?.takeIf { it.walks }
                            ?.let { name to it }
                    }.toMap(),
                    named = schema.properties.keys,
                    values = schema.additionalProperties?.let { shapeOf(it, "$path{}") }?.takeIf { it.walks },
                    removed = schema.removedNames,
                ),
                items = null,
            )
            QueryValueKind.ARRAY -> schema.items?.let { shapeOf(it, "$path[]") }?.takeIf { it.walks }
                ?.let { Shape(null, it) }
            QueryValueKind.UNION -> {
                requireNoRemovalBelow(schema, path)
                schema.alternatives.mapNotNull { shapeOf(it, path) }.reduceOrNull(Shape::merge)
            }
            QueryValueKind.UNKNOWN -> OPEN
            QueryValueKind.SCALAR, QueryValueKind.NULL -> null
        }

        /**
         * Fails where the union [schema], at [path], has two or more alternatives that are not null and one removes a
         * name at or below it; the events model's variants are no such union (see the class).
         */
        private fun requireNoRemovalBelow(schema: QueryValueSchema, path: String) {
            val values = schema.alternatives.filter { it.kind != QueryValueKind.NULL }
            if (values.size < 2 || values.all { it.variant != null }) return
            values.firstNotNullOfOrNull(::removalIn)?.let { found ->
                throw QuerySchemaConflictException(
                    "Masked query schema holds a write-only property no read can leave out: " +
                        "${SensitiveSchemas.belowUnion(path, found)}.",
                )
            }
        }

        /** The first name [schema] removes, at or below it, by its path within it (`card.number`); null for none. */
        private fun removalIn(schema: QueryValueSchema): String? = schema.removedNames.firstOrNull()
            ?: schema.properties.entries.firstNotNullOfOrNull { (name, value) -> removalIn(value)?.let { "$name.$it" } }
            ?: listOfNotNull(schema.items, schema.additionalProperties).firstNotNullOfOrNull(::removalIn)
            ?: schema.alternatives.firstNotNullOfOrNull(::removalIn)

        private fun <T> merge(left: T?, right: T?, both: (T, T) -> T): T? =
            if (left == null || right == null) left ?: right else both(left, right)
    }
}
