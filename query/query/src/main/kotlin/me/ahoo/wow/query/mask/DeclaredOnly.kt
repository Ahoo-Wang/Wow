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
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeType
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * The walk of a masked value that answers only what its schema describes, a read's and a writer's alike (#7827): it
 * removes, in place, each property of a closed object ([QueryValueSchema.declaredNames]) that its schema does not
 * declare, such as one a newer node's state holds and this node's schema does not know, or one Wow's JSON writes where
 * the generated schema says otherwise; either could be sensitive. An open object, a typed map's or a free one, keeps
 * every property, its values walked by their schema. A value of a union is walked by its alternatives together: an
 * object keeps every name one of them declares, and every property when one of them is open.
 *
 * **A value of another JSON kind than its schema admits is not answered** ([Shape.kinds]), below the model's payload
 * ([of]'s `payload`: a snapshot's `state`, which a state, an event's body and a scheduled command are compiled as): a
 * string where an object is declared, an object where a string is. Its kinds are those of its `type` (a list of them;
 * `integer` and `number` are one kind, a JSON number), of its `enum` or `const` values, of whatever a `$ref` names, of
 * any alternative of `anyOf` or `oneOf`; an array's elements and an object's values are each held to their own schema.
 * A JSON `null` is admitted everywhere: it carries no value. A schema of no structure (no keywords, `x-wow-class` alone,
 * `additionalProperties: true`'s values, a recursive reference) admits any value, as JSON Schema reads it: the
 * generator writes one exactly where a type admits any value (`Any`, `JsonNode`), and a reader has nothing else to
 * hold it to. Such a value is left out where it stands: a property of an object (a map's entry too) is removed, as an
 * undeclared name is; an array's element is replaced by `null`, so that the array keeps its count and every other
 * element its position (a tuple's positions say what each holds); the payload's root is `null`
 * ([PayloadMasks] answers it so, as it answers what it knows no schema for). Where a mask the masker that follows
 * applies lies at or below the value, that masker checks its kind instead, against the same schema, and fails as it
 * always did ([SchemaMasker]): so a walk is compiled for the masker of a read that does or does not reveal `DISPLAY`
 * values (`revealsDisplay`), which applies the `CONFIDENTIAL` masks alone or every mask. A container the schema
 * removes a write-only name below, not empty and of another kind, fails as it always did too.
 *
 * Whether it prunes or not ([prunes]), it removes each property its schema marks write-only
 * ([QueryValueSchema.removedNames]) by its name, in a closed object or an open one, never an entry of a map beside it
 * (#7711): never answered nor published, whatever a stored payload holds. The events model's walk removes those alone:
 * each event's body in it is masked by its own event's schema ([PayloadMasks.event]).
 *
 * What it leaves out is told once per schema and path ([Told], [Drops]): a value of another kind, read or written,
 * and a writer's undeclared names. A read's undeclared names are what a rolling upgrade leaves, and are told of by no
 * line.
 *
 * **A removal below a union is undecided** ([requireDecided]): where the reader reads two or more alternatives that
 * are not null, a stored value does not say which it is, so no removal of a name below them is decided. The model of
 * such a schema is refused where it is compiled, before any value of it is answered: a node's own state or event at
 * its start, which asks the payload's compile of each ([PayloadSchemaCompiler], #7725), any other where the payload is
 * first read; a scheduled command of one is answered null. The
 * one union this walk takes with a removal below it is the events model's, whose variants are its aggregate's events
 * ([QueryValueSchema.variant]): each event's body is masked by its own event's schema
 * ([me.ahoo.wow.query.mask.PayloadMasks.event]), and this walk removes a name any variant removes, failing closed.
 *
 * Compiled once per schema ([of]): it descends only into what the schema describes, a value of no known structure left
 * alone, so a value with nothing to leave out is answered as the same nodes, nothing copied for it: one comparison of
 * its JSON kind for each value below the payload, and of the names of each closed object.
 */
internal class DeclaredOnly private constructor(
    private val root: Shape,
    private val prunes: Boolean,
    private val told: Told,
) {
    /** The walk of a masker, telling [drops] what it leaves out. */
    fun walk(drops: Drops): Walk = Walk(drops)

    /**
     * The paths of one schema a walk told of leaving something out at, each told once whichever walk of the schema
     * meets it first: a value of another kind ([kinds]), a writer's undeclared names ([names]).
     */
    internal class Told {
        val kinds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val names: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    /** [DeclaredOnly]'s walk, telling [drops] what it leaves out (see the class). */
    inner class Walk internal constructor(private val drops: Drops) {
        /**
         * [node] with every property its schema marks write-only removed and, when it [prunes], every one its schema
         * does not declare and every value of another kind than its schema admits left out: in place, the same node.
         */
        fun prune(node: JsonNode): JsonNode {
            visit(root, node)
            return node
        }

        /** Walks [node], a value of [shape]: false when its kind is one [shape] does not admit, for its holder to drop. */
        private fun visit(shape: Shape, node: JsonNode): Boolean {
            if (!shape.admits(node)) {
                if (shape.removes && node.isContainer && !node.isEmpty) undeclaredContainer()
                if (told.kinds.add(shape.path)) drops.kind(shape.path)
                return false
            }
            when (node) {
                is ObjectNode -> when {
                    shape.members != null -> members(shape.members, node)
                    !node.isEmpty -> undeclared(shape.items)
                }
                is ArrayNode -> when {
                    shape.items != null -> node.forEachIndexed { index, child ->
                        if (!visit(shape.items, child)) node.set(index, NullNode.instance)
                    }
                    !node.isEmpty -> undeclared(shape.members)
                }
                else -> Unit
            }
            return true
        }

        private fun members(members: Members, node: ObjectNode) {
            members.removed.forEach(node::remove)
            if (prunes) declaredOnly(members, node)
            val named = properties(members, node)
            val dropped = members.values?.let { values(members, it, node, named) } ?: named
            dropped?.forEach(node::remove)
        }

        /**
         * Walks [node]'s properties [members] name by their shapes: those of another kind removed, or, when it walks
         * [node]'s entries, their names returned for its caller to remove after the walk; null for none.
         */
        private fun properties(members: Members, node: ObjectNode): MutableList<String>? {
            if (members.properties.size <= node.size()) {
                members.properties.forEach { (name, shape) ->
                    node.get(name)?.let { if (!visit(shape, it)) node.remove(name) }
                }
                return null
            }
            var dropped: MutableList<String>? = null
            node.forEachEntry { name, child ->
                val shape = members.properties[name]
                if (shape != null && !visit(shape, child)) dropped = (dropped ?: mutableListOf()).apply { add(name) }
            }
            return dropped
        }

        /** Walks [node]'s properties [members] do not name by [shape], the values': [dropped] and those of another kind. */
        private fun values(
            members: Members,
            shape: Shape,
            node: ObjectNode,
            dropped: MutableList<String>?
        ): MutableList<String>? {
            var left = dropped
            node.forEachEntry { name, child ->
                if (name !in members.named && !visit(shape, child)) left = (left ?: mutableListOf()).apply { add(name) }
            }
            return left
        }

        /** [node] without the properties [members] do not declare when they close it, a writer's told once. */
        private fun declaredOnly(members: Members, node: ObjectNode) {
            val names = members.declared ?: return
            if (node.propertyNames().none { it !in names }) return
            node.retain(names)
            if (drops.writer && told.names.add(members.path)) drops.undeclared(members.path)
        }

        /**
         * A stored container, not empty, of another kind than an object or an array position's, where the schema
         * removes a name at or below [other]: the read fails, as a masked path's does ([SchemaMasker]), since a
         * write-only value may be in it (#7711). No removal lies below a union, so a position is one kind.
         */
        private fun undeclared(other: Any?) {
            val removes = (other as? Shape)?.removes ?: (other as? Members)?.removes
            if (removes == true) undeclaredContainer()
        }

        private fun undeclaredContainer(): Nothing =
            throw QueryExecutionException("Masked response has an undeclared container shape.")
    }

    /**
     * What a value's schema at [path] says: the JSON [kinds] it admits, checked here (null: any, or one the masker
     * checks, a mask it applies lying at or below: [masked]), and the closed objects and write-only names it may hold,
     * as an object ([members]) and as an array ([items]).
     */
    private class Shape(
        val path: String,
        kinds: Set<JsonNodeType>?,
        val masked: Boolean,
        val members: Members?,
        val items: Shape?,
    ) {
        /** The kinds checked here: none where the masker checks them. */
        val kinds: Set<JsonNodeType>? = kinds.takeUnless { masked }

        /** Whether a value of this shape is walked when the walk prunes: its kind checked, or a value below it. */
        val walks: Boolean = this.kinds != null || members?.walks == true || items != null

        /** Whether a value of this shape may hold a write-only property, so a walk that only removes descends. */
        val removes: Boolean = members?.removes == true || items?.removes == true

        /** Whether [node] is of a kind this shape admits: any kind, `null`, or one of [kinds]. */
        fun admits(node: JsonNode): Boolean = kinds == null || node.nodeType in kinds || node.isNull

        /** This shape and [other]'s together, the shape of a value of either: a union's. */
        fun merge(other: Shape): Shape = Shape(
            path = path,
            kinds = if (kinds == null || other.kinds == null) null else EnumSet.copyOf(kinds + other.kinds),
            masked = masked || other.masked,
            members = merge(members, other.members, Members::merge),
            items = merge(items, other.items, Shape::merge),
        )
    }

    /**
     * What an object at [path] holds: [declared], every name it may hold when it is closed (null when it is open); the
     * shapes of its named [properties] that walk; and of its other properties' values ([values]), named or not in
     * [named]; the write-only names it [removed].
     */
    private class Members(
        val path: String,
        val declared: Set<String>?,
        val properties: Map<String, Shape>,
        val named: Set<String>,
        val values: Shape?,
        val removed: Set<String>,
    ) {
        val walks: Boolean = declared != null || properties.isNotEmpty() || values != null || removed.isNotEmpty()

        val removes: Boolean =
            removed.isNotEmpty() || properties.values.any { it.removes } || values?.removes == true

        /**
         * This object's members and [other]'s together, an object of either: a property is walked by what each says
         * of it, its kind admitted when either admits it.
         */
        fun merge(other: Members): Members = Members(
            path = path,
            declared = if (declared != null && other.declared != null) declared + other.declared else null,
            properties = (properties.keys + other.properties.keys).associateWith { name ->
                checkNotNull(merge(shapeAt(name), other.shapeAt(name), Shape::merge))
            }.filterValues { it.walks || it.removes },
            named = named + other.named,
            values = merge(othersShape(), other.othersShape(), Shape::merge)?.takeIf { it.walks || it.removes },
            // Only the events model's variants meet with a removal ([shapeOf] refuses any other union above one): a name
            // any of them removes is removed, failing closed.
            removed = removed + other.removed,
        )

        /**
         * What this object says of its property [name]: its shape; any value when it names it and walks nothing there,
         * or when it is open and has no values' shape; null when it is closed and does not name it, admitting none.
         */
        private fun shapeAt(name: String): Shape? = properties[name] ?: when {
            name in named -> Shape("$path.$name", null, false, null, null)
            declared == null -> values ?: Shape("$path.$name", null, false, null, null)
            else -> null
        }

        /** What this object says of a property it does not name: its values' shape, any value when open, else null. */
        private fun othersShape(): Shape? = values ?: Shape("$path{}", null, false, null, null).takeIf { declared == null }
    }

    companion object {
        /**
         * The walk of values of [schema] that [prunes], or only removes their write-only properties, or `null` when no
         * value of it can hold what it leaves out: for the masker of a read that does or does not reveal `DISPLAY`
         * values ([revealsDisplay]), telling once of each path by [told], which every walk of the schema shares. When
         * it prunes, the kind of each value is checked at and below the root's property [payload] (a snapshot's
         * `state`): what a Manifest schema describes, not the record's own fields beside it, nor a dataset's columns,
         * which none of the generator's schemas describe.
         */
        fun of(
            schema: QueryValueSchema,
            prunes: Boolean,
            payload: String?,
            revealsDisplay: Boolean,
            told: Told,
        ): DeclaredOnly? = Compile(
            prunes,
            payload.takeIf { prunes },
            revealsDisplay
        ).shapeOf(schema, "", checks = false)
            .takeIf { if (prunes) it.walks else it.removes }
            ?.let { DeclaredOnly(it, prunes, told) }

        /** Fails, naming the path and the name, where a removal of [schema] lies below a union (see the class). */
        fun requireDecided(schema: QueryValueSchema) {
            Compile(prunes = false, payload = null, revealsDisplay = false).shapeOf(schema, "", checks = false)
        }

        private val OBJECT: Set<JsonNodeType> = EnumSet.of(JsonNodeType.OBJECT)
        private val ARRAY: Set<JsonNodeType> = EnumSet.of(JsonNodeType.ARRAY)
        private val NONE: Set<JsonNodeType> = EnumSet.noneOf(JsonNodeType::class.java)

        /**
         * The JSON kinds a scalar of [types] is written as; null, any, for a type the read side does not know. A string
         * read as bytes is one too.
         */
        private fun kindsOf(types: Set<QueryValueType>): Set<JsonNodeType>? {
            val kinds = EnumSet.noneOf(JsonNodeType::class.java)
            types.forEach { type ->
                when (type) {
                    QueryValueType.STRING -> kinds += listOf(JsonNodeType.STRING, JsonNodeType.BINARY)
                    QueryValueType.INTEGER, QueryValueType.DECIMAL -> kinds += JsonNodeType.NUMBER
                    QueryValueType.BOOLEAN -> kinds += JsonNodeType.BOOLEAN
                    else -> return null
                }
            }
            return kinds
        }

        private fun <T> merge(left: T?, right: T?, both: (T, T) -> T): T? =
            if (left == null || right == null) left ?: right else both(left, right)
    }

    /**
     * One compile of a schema's shapes: one that [prunes] keeps what walks, else what removes; the kind of each value
     * is checked at and below the root's property [payload], unless the masker of [revealsDisplay] checks it.
     */
    private class Compile(
        private val prunes: Boolean,
        private val payload: String?,
        private val revealsDisplay: Boolean
    ) {
        /** The shape of [schema], at [path] of its model (`state.card`), refusing a removal below a union there. */
        fun shapeOf(schema: QueryValueSchema, path: String, checks: Boolean): Shape = when (schema.kind) {
            QueryValueKind.OBJECT -> objectOf(schema, path, checks)
            QueryValueKind.ARRAY -> {
                val items = shapeOf(checkNotNull(schema.items), "$path[]", checks)
                Shape(path, ARRAY.takeIf { checks }, items.masked || applied(schema), null, items.takeIf(::kept))
            }
            QueryValueKind.UNION -> {
                requireNoRemovalBelow(schema, path)
                schema.alternatives.map { shapeOf(it, path, checks) }.reduce(Shape::merge)
            }
            QueryValueKind.UNKNOWN ->
                Shape(path, null, false, Members(path, null, emptyMap(), emptySet(), null, emptySet()), null)
            QueryValueKind.SCALAR -> Shape(
                path,
                kindsOf(schema.valueTypes).takeIf { checks },
                applied(schema),
                null,
                null
            )
            QueryValueKind.NULL -> Shape(path, NONE.takeIf { checks }, false, null, null)
        }

        /** Whether the masker applies a mask of [schema]'s own: every one, or with [revealsDisplay] a `CONFIDENTIAL` one. */
        private fun applied(schema: QueryValueSchema): Boolean = when (schema.maskRule?.level) {
            null -> false
            SensitivityLevel.DISPLAY -> !revealsDisplay
            else -> true
        }

        private fun objectOf(schema: QueryValueSchema, path: String, checks: Boolean): Shape {
            var masked = false
            val properties = schema.properties.mapNotNull { (name, value) ->
                val child = if (path.isEmpty()) name else "$path.$name"
                val shape = shapeOf(value, child, checks || path.isEmpty() && name == payload)
                masked = masked || shape.masked
                shape.takeIf(::kept)?.let { name to it }
            }.toMap()
            val values = schema.additionalProperties?.let { shapeOf(it, "$path{}", checks) }
            masked = masked || values?.masked == true
            val members = Members(
                path = path,
                declared = schema.declaredNames,
                properties = properties,
                named = schema.properties.keys,
                values = values?.takeIf(::kept),
                removed = schema.removedNames,
            )
            return Shape(path, OBJECT.takeIf { checks }, masked, members, null)
        }

        /** Whether a walk keeps [shape] below its holder: one that prunes when it walks, one that removes when it removes. */
        private fun kept(shape: Shape): Boolean = if (prunes) shape.walks else shape.removes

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
    }
}
